import UIKit

/// An on-screen GameCube controller for an iPad/iPhone with no physical controller: A, B, X, Y, Z, L, R, Start,
/// the D-pad and the control and C stick regions. The state goes to the engine through EmissaryBridge's plain
/// C++ calls (EmissaryBridge_SetTouchEnabled/_SetTouchPad), which the Android twin (TouchControls.java) reaches
/// the same runtime/src/hle/input/touch_pad.cpp through over JNI instead - the engine side is shared, only the
/// plumbing differs.
///
/// - A floating window above the game's own (SDL-created) window in the same `UIWindowScene`, not a subview of
///   the launcher's view hierarchy: once the engine starts, SDL owns its own full-screen `UIWindow` in that
///   scene (see `Aurora_SetIOSHostWindowScene`), so this has to sit in a window of its own to be visible over
///   it. `TouchControlsWindow.point(inside:with:)` returns false outside every control's bounds, which makes
///   `UIWindow.hitTest` return nil there too - UIKit then tries the window below in the same scene (SDL's),
///   so an untouched touch reaches the game exactly as if this overlay didn't exist, no manual touch-forwarding
///   needed the way Android's `SDLActivity.onNativeTouch` plumbing requires.
/// - Every finger is followed on its own: a thumb holds the stick while others press buttons, and a finger
///   that slides from one face button to another presses the new one.
/// - The control stick and the C stick are fixed circles: each reads the direction from its center. The
///   control stick tilts in proportion out to its rim (and stays at the rim past it); the C stick reaches the
///   edge a quarter of the way out, as it is flicked. A finger that starts on a stick keeps it wherever it goes.
/// - They show only while Emissary's settings (Controls, Control device) say Touch, the default; set to
///   Controller, there are none and every touch goes to the game.
/// - In a portrait (or tall) window, as on Android (GameActivity.fitSurface), the game takes the top third and the
///   controls the rest: SDL's own window is resized to that band (SDL sizes its view from its UIWindow's bounds and
///   reports the change as a resize, which aurora follows). Unlike Android, only while the controls show: set to
///   Controller, the game keeps the whole window. Since the app is resizable (no UIRequiresFullScreen), a tall
///   window is ordinary on an iPad with windowed apps, not only portrait iPhone play.
enum TouchControls {
    // dolphin/pad.h - kept in sync by hand, same as TouchControls.java's own copy.
    static let padButtonLeft: Int32 = 0x0001
    static let padButtonRight: Int32 = 0x0002
    static let padButtonDown: Int32 = 0x0004
    static let padButtonUp: Int32 = 0x0008
    static let padTriggerZ: Int32 = 0x0010
    static let padTriggerR: Int32 = 0x0020
    static let padTriggerL: Int32 = 0x0040
    static let padButtonA: Int32 = 0x0100
    static let padButtonB: Int32 = 0x0200
    static let padButtonX: Int32 = 0x0400
    static let padButtonY: Int32 = 0x0800
    static let padButtonStart: Int32 = 0x1000

    /// The stick's reach: a real controller's gate is about 100 from the center.
    static let stickMax: CGFloat = 100

    /// Strong: a `UIWindowScene` does not retain its windows, so without this the overlay is freed as soon as
    /// `attach` returns (it never shows and never receives a touch). `detach` lets it go.
    private static var window: TouchControlsOverlayWindow?

    /// Shows the overlay in `scene` - call once the engine's window exists (or is about to) in that scene.
    static func attach(to scene: UIWindowScene) {
        guard window == nil else { return }
        let w = TouchControlsOverlayWindow(windowScene: scene)
        w.windowLevel = .normal + 1
        w.isHidden = false
        window = w
    }

    /// The engine session ended: tear the overlay down and stop driving the pad.
    static func detach() {
        window?.view.stop()
        window?.isHidden = true
        window = nil
    }
}

/// The overlay's own window (see TouchControls' doc comment for why a window, not a subview).
private final class TouchControlsOverlayWindow: UIWindow {
    let view = TouchControlsView(frame: .zero)

    override init(windowScene: UIWindowScene) {
        super.init(frame: windowScene.coordinateSpace.bounds)
        self.windowScene = windowScene
        backgroundColor = .clear
        isOpaque = false
        let controller = UIViewController()
        controller.view = view
        rootViewController = controller
        view.beginPolling()
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    /// Only claims a touch that lands on a control; everywhere else, nil here makes UIKit fall through to the
    /// window below (the engine's own), exactly as if this overlay weren't there.
    override func hitTest(_ point: CGPoint, with event: UIEvent?) -> UIView? {
        guard let hit = super.hitTest(point, with: event), hit !== self else { return nil }
        return hit
    }
}

private enum Kind {
    case button, dpad, stick, cstick
}

/// One control: where it is drawn and what a touch on it sets.
private final class Control {
    let kind: Kind
    let label: String
    let bit: Int32
    let color: UIColor
    var bounds: CGRect = .zero
    var round = false

    init(_ kind: Kind, _ label: String, _ bit: Int32, _ color: UIColor) {
        self.kind = kind
        self.label = label
        self.bit = bit
        self.color = color
    }
}

/// What one finger holds: a control, or nil (the touch never reached this view at all - see hitTest above).
private final class Finger {
    var control: Control?
    var x: CGFloat = 0
    var y: CGFloat = 0
    /// A hold on Start that has opened the menu: the finger is spent (Start lets go) until it lifts.
    var menuTimer: Timer?
    /// Landed on no control: it is the game's own touch (its menus take taps), sent as a mouse press.
    var forwarded = false
}

private final class TouchControlsView: UIView {
    /// How often the settings' control device is checked (the in-game menu changes it).
    private static let selectedPollInterval: TimeInterval = 0.25
    /// How long Start is held to open the menu.
    private static let menuHold: TimeInterval = 0.8

    /// Escape into SDL's own queue (SDL is linked into the engine). SDL_KeyboardEvent: type at 0, scancode at 24,
    /// key at 28, down at 36.
    private static func pushEscape() {
        for down in [true, false] {
            var event = [UInt8](repeating: 0, count: 128)
            event.withUnsafeMutableBytes { raw in
                raw.storeBytes(of: UInt32(down ? 0x300 : 0x301), toByteOffset: 0, as: UInt32.self)
                raw.storeBytes(of: UInt32(41), toByteOffset: 24, as: UInt32.self)    // SDL_SCANCODE_ESCAPE
                raw.storeBytes(of: UInt32(0x1B), toByteOffset: 28, as: UInt32.self)  // SDLK_ESCAPE
                raw.storeBytes(of: down, toByteOffset: 36, as: Bool.self)
                _ = SDL_PushEvent(raw.baseAddress!)
            }
        }
    }

    private let a = Control(.button, "A", TouchControls.padButtonA, UIColor(argb: 0xFF35D07F))
    private let b = Control(.button, "B", TouchControls.padButtonB, UIColor(argb: 0xFFFF5A4E))
    private let x = Control(.button, "X", TouchControls.padButtonX, UIColor(argb: 0xFFEEEEEE))
    private let y = Control(.button, "Y", TouchControls.padButtonY, UIColor(argb: 0xFFEEEEEE))
    private let z = Control(.button, "Z", TouchControls.padTriggerZ, UIColor(argb: 0xFFA48BFF))
    private let l = Control(.button, "L", TouchControls.padTriggerL, UIColor(argb: 0xFFEEEEEE))
    private let r = Control(.button, "R", TouchControls.padTriggerR, UIColor(argb: 0xFFEEEEEE))
    private let start = Control(.button, "START", TouchControls.padButtonStart, UIColor(argb: 0xFFEEEEEE))
    private let dpad = Control(.dpad, "", 0, UIColor(argb: 0xFFEEEEEE))
    private let stick = Control(.stick, "", 0, UIColor(argb: 0xFFEEEEEE))
    private let cstick = Control(.cstick, "C", 0, UIColor(argb: 0xFFFFD23F))
    private lazy var controls: [Control] = [a, b, x, y, z, l, r, start, dpad, cstick, stick]
    private lazy var faceButtons: [Control] = [a, b, x, y]

    private var fingers: [ObjectIdentifier: Finger] = [:]
    private var selected = false
    private var pollTimer: Timer?
    private var lastSize: CGSize = .zero
    private var lastButtons: Int32 = -1
    private var lastSx: Int32 = 0, lastSy: Int32 = 0, lastCx: Int32 = 0, lastCy: Int32 = 0
    /// The control stick's gate: full tilt at this distance from its center.
    private var stickRadius: CGFloat = 0
    private var dpadOutline = UIBezierPath()
    /// Where the game is when it has been fitted into part of the window (portrait), in this view's coordinates;
    /// nil while it fills the window. Outside it the launcher's window would otherwise show and take touches.
    private var gameRect: CGRect?

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .clear
        isOpaque = false
        isMultipleTouchEnabled = true
        a.round = true; b.round = true; x.round = true; y.round = true; cstick.round = true; stick.round = true
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    func beginPolling() {
        pollSelected()
    }

    func stop() {
        pollTimer?.invalidate()
        pollTimer = nil
        releaseAll()
        EmissaryBridge_SetTouchEnabled(false)
    }

    /// Follows the settings' control device: Touch shows the controls, Controller removes them.
    private func pollSelected() {
        let now = EmissaryBridge_TouchSelected()
        if now != selected {
            selected = now
            releaseAll()
            lastButtons = -1
            EmissaryBridge_SetTouchEnabled(selected)
            setNeedsDisplay()
        }
        // Also here, not only on layout: SDL's window appears after this overlay, and is not ours to observe.
        fitGameWindow()
        pollTimer = Timer.scheduledTimer(withTimeInterval: Self.selectedPollInterval, repeats: false) { [weak self] _ in
            self?.pollSelected()
        }
    }

    // --- layout --------------------------------------------------------------------------------------------

    /// Android's GameActivity.fitSurface: in a tall window with the controls showing, SDL's window (the game) is
    /// the top third, where `layoutPortrait` leaves room for it; otherwise the whole scene.
    private func fitGameWindow() {
        guard let overlay = window, let scene = overlay.windowScene else { return }
        // The newest: an earlier session's window may still be in the scene (hidden).
        let game = scene.windows.last { w in
            w !== overlay && !w.isHidden && w.rootViewController.map { NSStringFromClass(type(of: $0)) } == "SDL_uikitviewcontroller"
        }
        guard let game else { return }
        gameWindow = game
        // Between the launcher's window and this overlay, not left to which became visible last (both are .normal).
        if game.windowLevel != .normal + 0.5 { game.windowLevel = .normal + 0.5 }
        let full = scene.coordinateSpace.bounds
        let fitted = selected && full.height > full.width
        let target = fitted ? CGRect(x: 0, y: 0, width: full.width, height: (full.height / 3).rounded(.down)) : full
        if game.frame != target { game.frame = target }
        // SDL sizes its view itself (UIKit_ComputeViewFrame, from the window's bounds when it last looked), so a
        // full-screen game's view stayed the whole scene inside the smaller window: the picture, centered in it,
        // ended up behind the controls and the letterbox above it let the launcher show through. Its view
        // controller's viewDidLayoutSubviews then tells SDL (and aurora) the new size.
        if let view = game.rootViewController?.view, view.frame != game.bounds { view.frame = game.bounds }
        let rect: CGRect? = fitted ? convert(target, from: scene.coordinateSpace) : nil
        if rect != gameRect {
            gameRect = rect
            setNeedsDisplay()
        }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        guard bounds.size != lastSize, bounds.width > 1, bounds.height > 1 else { return }
        lastSize = bounds.size
        fitGameWindow()
        // A turn of the device moves every control: what the fingers held no longer means anything.
        releaseAll()
        let portrait = bounds.height > bounds.width
        let u = portrait ? layoutPortrait(bounds.width, bounds.height) : layoutLandscape(bounds.width, bounds.height)
        let cx = dpad.bounds.midX, cy = dpad.bounds.midY, s = dpad.bounds.width / 6
        dpadOutline = UIBezierPath()
        dpadOutline.move(to: CGPoint(x: cx - s, y: cy - 3 * s))
        dpadOutline.addLine(to: CGPoint(x: cx + s, y: cy - 3 * s))
        dpadOutline.addLine(to: CGPoint(x: cx + s, y: cy - s))
        dpadOutline.addLine(to: CGPoint(x: cx + 3 * s, y: cy - s))
        dpadOutline.addLine(to: CGPoint(x: cx + 3 * s, y: cy + s))
        dpadOutline.addLine(to: CGPoint(x: cx + s, y: cy + s))
        dpadOutline.addLine(to: CGPoint(x: cx + s, y: cy + 3 * s))
        dpadOutline.addLine(to: CGPoint(x: cx - s, y: cy + 3 * s))
        dpadOutline.addLine(to: CGPoint(x: cx - s, y: cy + s))
        dpadOutline.addLine(to: CGPoint(x: cx - 3 * s, y: cy + s))
        dpadOutline.addLine(to: CGPoint(x: cx - 3 * s, y: cy - s))
        dpadOutline.addLine(to: CGPoint(x: cx - s, y: cy - s))
        dpadOutline.close()
        dpadOutline.lineWidth = max(2, 0.45 * u)
    }

    /// Over the game: the left hand's stick and D-pad, the right hand's buttons. Returns the unit (1%).
    private func layoutLandscape(_ w: CGFloat, _ h: CGFloat) -> CGFloat {
        let u = min(w, h) / 100  // 1% of the short side
        let pad = 4 * u

        // Right hand: A big, B to its lower left, X right, Y above, C stick under; Z and R above.
        let aR: CGFloat = 9 * u, small: CGFloat = 6 * u
        let ax = w - pad - 2 * small - 14 * u, ay = h - pad - 2 * small - 18 * u
        circle(a, ax, ay, aR)
        circle(b, ax - 17 * u, ay + 10 * u, small)
        circle(x, ax + 17 * u, ay - 3 * u, small)
        circle(y, ax - 3 * u, ay - 17 * u, small)
        circle(cstick, ax - 30 * u, ay + 18 * u, 8 * u)

        let shoulderW: CGFloat = 22 * u, shoulderH: CGFloat = 9 * u
        r.bounds = CGRect(x: w - pad - shoulderW, y: pad, width: shoulderW, height: shoulderH)
        z.bounds = CGRect(x: w - pad - shoulderW, y: pad + shoulderH + 2 * u, width: shoulderW, height: shoulderH)
        l.bounds = CGRect(x: pad, y: pad, width: shoulderW, height: shoulderH)

        // Left hand: the control stick in the lower left; the D-pad under it, toward the middle.
        stickRadius = 14 * u
        let sx = pad + stickRadius + 6 * u, sy = h - pad - stickRadius - 18 * u
        circle(stick, sx, sy, stickRadius)
        let d: CGFloat = 16 * u
        let dx = sx + stickRadius + 10 * u, dy = h - pad - d / 2
        dpad.bounds = CGRect(x: dx - d / 2, y: dy - d / 2, width: d, height: d)

        let startW: CGFloat = 16 * u, startH: CGFloat = 6 * u
        start.bounds = CGRect(x: w / 2 - startW / 2, y: h - pad - startH, width: startW, height: startH)
        return u
    }

    /// Under the game (the screen's lower two thirds, geometrically - see the type's doc comment on why the
    /// engine's own surface isn't actually resized to match on iOS yet): the shoulders and Start along its
    /// top; the stick's region and the D-pad on the left, the buttons and the C stick on the right.
    private func layoutPortrait(_ w: CGFloat, _ h: CGFloat) -> CGFloat {
        let top = h / 3, height = h - top
        let u = min(w / 100, height / 150)
        let pad = 4 * u

        let shoulderW: CGFloat = 26 * u, shoulderH: CGFloat = 10 * u
        l.bounds = CGRect(x: pad, y: top + pad, width: shoulderW, height: shoulderH)
        r.bounds = CGRect(x: w - pad - shoulderW, y: top + pad, width: shoulderW, height: shoulderH)
        z.bounds = CGRect(x: w - pad - shoulderW, y: r.bounds.maxY + 2 * u, width: shoulderW, height: shoulderH)
        let startW: CGFloat = 18 * u, startH: CGFloat = 7 * u
        start.bounds = CGRect(x: w / 2 - startW / 2, y: top + pad + 2 * u, width: startW, height: startH)

        let aR: CGFloat = 11 * u, small: CGFloat = 7.5 * u
        // A ring of buttons around A with a gap between each (a thumb on one never brushes the next).
        let ax = w - pad - 29 * u
        let ay = top + max(height * 0.42, z.bounds.maxY - top + 33 * u)
        circle(a, ax, ay, aR)
        circle(b, ax - 20 * u, ay + 13 * u, small)
        circle(x, ax + 21 * u, ay - 4 * u, small)
        circle(y, ax - 5 * u, ay - 21 * u, small)
        circle(cstick, ax - 2 * u, min(ay + 37 * u, h - pad - 10 * u), 10 * u)

        let d: CGFloat = 22 * u
        let dx = pad + d / 2 + 6 * u, dy = h - pad - d / 2
        dpad.bounds = CGRect(x: dx - d / 2, y: dy - d / 2, width: d, height: d)
        // The control stick: centered in the left column, level with A.
        let left: CGFloat = 0, right = b.bounds.minX - 2 * u
        stickRadius = min(17 * u, (right - left) / 2 - 3 * u)
        circle(stick, (left + right) / 2, min(ay, dpad.bounds.minY - 3 * u - stickRadius), stickRadius)
        return u
    }

    private func circle(_ c: Control, _ cx: CGFloat, _ cy: CGFloat, _ radius: CGFloat) {
        c.bounds = CGRect(x: cx - radius, y: cy - radius, width: radius * 2, height: radius * 2)
    }

    // --- touches ---------------------------------------------------------------------------------------------

    /// Only true over a control (inflated a little, same as Android's `hit`): false elsewhere lets the touch
    /// fall through to the game's own window (see TouchControlsOverlayWindow.hitTest).
    override func point(inside point: CGPoint, with event: UIEvent?) -> Bool {
        guard selected else { return false }
        // Every touch is this view's while the controls show: those off the controls go to the game from here
        // (forwardMouse), not through the game's window, which the menus' taps never reached.
        if gameWindow != nil { return true }
        // Off the fitted game (the controls' own area), every touch is this view's, as on Android: the launcher's
        // window lies under it there, and must not get the touch.
        if let gameRect, !gameRect.contains(point) { return true }
        return hit(point) != nil
    }

    private func hit(_ p: CGPoint) -> Control? {
        guard selected else { return nil }
        for c in controls {
            let scale: CGFloat = (c.kind == .stick || c.kind == .cstick) ? 1.3 : 1.15
            if inflated(c.bounds, scale).contains(p) { return c }
        }
        return nil
    }

    private func inflated(_ r: CGRect, _ scale: CGFloat) -> CGRect {
        let dx = r.width * (scale - 1) / 2, dy = r.height * (scale - 1) / 2
        return r.insetBy(dx: -dx, dy: -dy)
    }

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {
        for t in touches {
            let p = t.location(in: self)
            let f = Finger()
            f.control = hit(p)
            f.x = p.x
            f.y = p.y
            let key = ObjectIdentifier(t)
            fingers[key] = f
            if f.control == nil, forwardMouse(.down, p, t) { f.forwarded = true }
            // Holding Start opens the game's options menu, as it does on a real controller (settings_overlay.cpp
            // takes Escape for it; Android sends the same from its Back gesture).
            if f.control === start {
                f.menuTimer = Timer.scheduledTimer(withTimeInterval: Self.menuHold, repeats: false) { [weak self, weak f] _ in
                    guard let self, let f, f.control === self.start else { return }
                    f.control = nil
                    Self.pushEscape()
                    self.afterTouch()
                }
            }
        }
        afterTouch()
    }

    override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent?) {
        for t in touches {
            guard let f = fingers[ObjectIdentifier(t)] else { continue }
            let p = t.location(in: self)
            f.x = p.x
            f.y = p.y
            if f.forwarded { _ = forwardMouse(.move, p, t) }
            if f.control !== start { f.menuTimer?.invalidate() }
            // Sliding from one face button onto another presses that one instead (A to B, B to Y...).
            if let c = f.control, faceButtons.contains(where: { $0 === c }) {
                for alt in faceButtons where alt !== c && alt.bounds.contains(p) {
                    f.control = alt
                    break
                }
            }
        }
        afterTouch()
    }

    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) {
        for t in touches {
            guard let f = fingers.removeValue(forKey: ObjectIdentifier(t)) else { continue }
            f.menuTimer?.invalidate()
            if f.forwarded { _ = forwardMouse(.up, t.location(in: self), t) }
        }
        afterTouch()
    }

    override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent?) {
        touchesEnded(touches, with: event)
    }

    private func afterTouch() {
        if selected { send() }
        setNeedsDisplay()
    }

    private enum MouseStep { case down, move, up }
    /// The game's window, once found (fitGameWindow).
    private weak var gameWindow: UIWindow?

    /// A touch off the controls as the mouse SDL makes of a finger (SDL_TOUCH_MOUSEID): the game window's own
    /// coordinates, into SDL's queue. SDL_MouseMotionEvent: windowID 16, which 20, state 24, x 28, y 32, xrel 36, yrel 40;
    /// SDL_MouseButtonEvent: windowID 16, which 20, button 24, down 25, clicks 26, x 28, y 32.
    private func forwardMouse(_ step: MouseStep, _ p: CGPoint, _ touch: UITouch) -> Bool {
        guard let game = gameWindow, let list = SDL_GetWindows(nil) else { return false }
        defer { SDL_free(list) }
        guard let sdl = list.pointee else { return false }
        let at = convert(p, to: game)
        var event = [UInt8](repeating: 0, count: 128)
        event.withUnsafeMutableBytes { raw in
            let windowID = SDL_GetWindowID(sdl)
            func common(_ type: UInt32) {
                raw.storeBytes(of: type, toByteOffset: 0, as: UInt32.self)
                raw.storeBytes(of: windowID, toByteOffset: 16, as: UInt32.self)
                raw.storeBytes(of: UInt32.max, toByteOffset: 20, as: UInt32.self)  // SDL_TOUCH_MOUSEID
                raw.storeBytes(of: Float(at.x), toByteOffset: 28, as: Float.self)
                raw.storeBytes(of: Float(at.y), toByteOffset: 32, as: Float.self)
            }
            if step == .move {
                common(0x400)
                raw.storeBytes(of: UInt32(1), toByteOffset: 24, as: UInt32.self)
                _ = SDL_PushEvent(raw.baseAddress!)
                return
            }
            if step == .down {  // the pointer goes there first, as a mouse's does
                common(0x400)
                _ = SDL_PushEvent(raw.baseAddress!)
            }
            common(step == .down ? 0x401 : 0x402)
            raw.storeBytes(of: UInt8(1), toByteOffset: 24, as: UInt8.self)
            raw.storeBytes(of: step == .down, toByteOffset: 25, as: Bool.self)
            raw.storeBytes(of: UInt8(1), toByteOffset: 26, as: UInt8.self)
            _ = SDL_PushEvent(raw.baseAddress!)
        }
        return true
    }

    private func releaseAll() {
        fingers.values.forEach { $0.menuTimer?.invalidate() }
        fingers.removeAll()
        if selected { send() }
    }

    // --- the pad -----------------------------------------------------------------------------------------

    /// The controls' state to the engine, when it changed.
    private func send() {
        var buttons: Int32 = 0, sx: Int32 = 0, sy: Int32 = 0, cx: Int32 = 0, cy: Int32 = 0
        for f in fingers.values {
            guard let c = f.control else { continue }
            switch c.kind {
            case .button:
                buttons |= c.bit
            case .dpad:
                buttons |= Self.dpadBits(f.x - c.bounds.midX, f.y - c.bounds.midY, c.bounds.width * 0.12)
            case .stick:
                let v = Self.stickValue(f.x - c.bounds.midX, f.y - c.bounds.midY, stickRadius, 0.12)
                sx = v.0; sy = v.1
            case .cstick:
                // The C stick reaches the edge of its gate halfway out from its center (flicked, not held).
                let v = Self.stickValue(f.x - c.bounds.midX, f.y - c.bounds.midY, c.bounds.width * 0.25, 0.4)
                cx = v.0; cy = v.1
            }
        }
        guard buttons != lastButtons || sx != lastSx || sy != lastSy || cx != lastCx || cy != lastCy else { return }
        lastButtons = buttons; lastSx = sx; lastSy = sy; lastCx = cx; lastCy = cy
        EmissaryBridge_SetTouchPad(buttons, sx, sy, cx, cy,
                                    (buttons & TouchControls.padTriggerL) != 0 ? 255 : 0,
                                    (buttons & TouchControls.padTriggerR) != 0 ? 255 : 0)
    }

    /// A drag (points, y down) to a GameCube stick: up and right positive, inside a round gate.
    private static func stickValue(_ dx: CGFloat, _ dy: CGFloat, _ reach: CGFloat, _ deadZone: CGFloat) -> (Int32, Int32) {
        guard reach > 0 else { return (0, 0) }
        var vx = dx / reach, vy = -dy / reach
        let length = (vx * vx + vy * vy).squareRoot()
        if length < deadZone { return (0, 0) }
        if length > 1 { vx /= length; vy /= length }
        return (Int32((vx * TouchControls.stickMax).rounded()), Int32((vy * TouchControls.stickMax).rounded()))
    }

    /// Eight ways: a direction counts once the touch is that far from the center on its axis.
    private static func dpadBits(_ dx: CGFloat, _ dy: CGFloat, _ deadZone: CGFloat) -> Int32 {
        var bits: Int32 = 0
        let ax = abs(dx), ay = abs(dy)
        // A diagonal only when the two are near each other (within about 22.5 degrees of it).
        let both = min(ax, ay) > max(ax, ay) * 0.41
        if ax > deadZone, both || ax >= ay { bits |= dx > 0 ? TouchControls.padButtonRight : TouchControls.padButtonLeft }
        if ay > deadZone, both || ay > ax { bits |= dy > 0 ? TouchControls.padButtonDown : TouchControls.padButtonUp }
        return bits
    }

    // --- drawing: outlines and labels; a control is filled only while it is held ----------------------------

    private static let outlineAlpha: CGFloat = 0xC8 / 255
    private static let heldAlpha: CGFloat = 0x58 / 255

    override func draw(_ rect: CGRect) {
        guard selected, let ctx = UIGraphicsGetCurrentContext() else { return }
        if let gameRect {
            // The controls' area, opaque: the launcher's window is under it.
            ctx.setFillColor(UIColor.black.cgColor)
            ctx.fill(bounds)
            ctx.clear(gameRect)
        }
        let held = max(lastButtons, 0)
        for c in controls {
            switch c.kind {
            case .button: drawButton(ctx, c, (held & c.bit) != 0)
            case .dpad: drawDpad(ctx, c, held)
            case .cstick: drawCStick(ctx, c)
            case .stick: drawStick(ctx)
            }
        }
    }

    private func drawButton(_ ctx: CGContext, _ c: Control, _ down: Bool) {
        let fill = c.color.withAlphaComponent(Self.heldAlpha)
        let stroke = c.color.withAlphaComponent(Self.outlineAlpha)
        let path: UIBezierPath
        if c.round {
            path = UIBezierPath(ovalIn: c.bounds)
        } else {
            path = UIBezierPath(roundedRect: c.bounds, cornerRadius: c.bounds.height / 2)
        }
        path.lineWidth = max(2, 0.45 * min(bounds.width, bounds.height) / 100)
        if down { fill.setFill(); path.fill() }
        stroke.setStroke()
        path.stroke()
        label(ctx, c.label, c.color, c.bounds.midX, c.bounds.midY, c === start ? 0.7 : 1)
    }

    private func drawDpad(_ ctx: CGContext, _ c: Control, _ held: Int32) {
        let cx = c.bounds.midX, cy = c.bounds.midY, s = c.bounds.width / 3
        let arms: [(CGFloat, CGFloat, Int32)] = [
            (0, -1, TouchControls.padButtonUp), (0, 1, TouchControls.padButtonDown),
            (-1, 0, TouchControls.padButtonLeft), (1, 0, TouchControls.padButtonRight),
        ]
        let fill = c.color.withAlphaComponent(Self.heldAlpha)
        fill.setFill()
        for arm in arms where (held & arm.2) != 0 {
            UIBezierPath(rect: CGRect(x: cx + arm.0 * s - s / 2, y: cy + arm.1 * s - s / 2, width: s, height: s)).fill()
        }
        c.color.withAlphaComponent(Self.outlineAlpha).setStroke()
        dpadOutline.stroke()
    }

    private func drawStick(_ ctx: CGContext) {
        let cx = stick.bounds.midX, cy = stick.bounds.midY
        var knobX = cx, knobY = cy
        var held = false
        for f in fingers.values {
            guard f.control === stick else { continue }
            held = true
            let dx = f.x - cx, dy = f.y - cy, len = (dx * dx + dy * dy).squareRoot()
            let k = len > stickRadius ? stickRadius / len : 1
            knobX = cx + dx * k
            knobY = cy + dy * k
        }
        let outline = stick.color.withAlphaComponent(Self.outlineAlpha)
        outline.setStroke()
        UIBezierPath(ovalIn: CGRect(x: cx - stickRadius, y: cy - stickRadius, width: stickRadius * 2, height: stickRadius * 2)).stroke()
        let knobR = stickRadius * 0.45
        let knobPath = UIBezierPath(ovalIn: CGRect(x: knobX - knobR, y: knobY - knobR, width: knobR * 2, height: knobR * 2))
        if held {
            stick.color.withAlphaComponent(Self.heldAlpha).setFill()
            knobPath.fill()
        }
        outline.setStroke()
        knobPath.stroke()
    }

    private func drawCStick(_ ctx: CGContext, _ c: Control) {
        let cx = c.bounds.midX, cy = c.bounds.midY, radius = c.bounds.width / 2
        let outline = c.color.withAlphaComponent(Self.outlineAlpha)
        outline.setStroke()
        UIBezierPath(ovalIn: c.bounds).stroke()
        var knobX = cx, knobY = cy
        let deflected = lastCx != 0 || lastCy != 0
        let knobR = radius * 0.4
        if deflected {
            knobX = cx + CGFloat(lastCx) / TouchControls.stickMax * radius * 0.6
            knobY = cy - CGFloat(lastCy) / TouchControls.stickMax * radius * 0.6
        }
        let knobPath = UIBezierPath(ovalIn: CGRect(x: knobX - knobR, y: knobY - knobR, width: knobR * 2, height: knobR * 2))
        if deflected {
            c.color.withAlphaComponent(Self.heldAlpha).setFill()
            knobPath.fill()
        }
        outline.setStroke()
        knobPath.stroke()
        label(ctx, c.label, c.color, knobX, knobY, 0.8)
    }

    private func label(_ ctx: CGContext, _ s: String, _ color: UIColor, _ cx: CGFloat, _ cy: CGFloat, _ scale: CGFloat) {
        guard !s.isEmpty else { return }
        let u = min(bounds.width, bounds.height) / 100
        let size = 5 * u * scale
        let shadow = NSShadow()
        shadow.shadowColor = UIColor(white: 0, alpha: 0.75)
        shadow.shadowBlurRadius = 0.8 * u
        shadow.shadowOffset = .zero
        let attrs: [NSAttributedString.Key: Any] = [
            .font: UIFont.boldSystemFont(ofSize: size),
            .foregroundColor: color.withAlphaComponent(0xF0 / 255),
            .shadow: shadow,
        ]
        let attributed = NSAttributedString(string: s, attributes: attrs)
        let textSize = attributed.size()
        attributed.draw(at: CGPoint(x: cx - textSize.width / 2, y: cy - textSize.height / 2))
    }
}

private extension UIColor {
    /// 0xAARRGGBB, same packing as Android's `TouchControls.java` color constants.
    convenience init(argb: UInt32) {
        let a = CGFloat((argb >> 24) & 0xFF) / 255
        let r = CGFloat((argb >> 16) & 0xFF) / 255
        let g = CGFloat((argb >> 8) & 0xFF) / 255
        let b = CGFloat(argb & 0xFF) / 255
        self.init(red: r, green: g, blue: b, alpha: a)
    }
}

@_silgen_name("SDL_PushEvent") private func SDL_PushEvent(_ event: UnsafeMutableRawPointer) -> Bool

@_silgen_name("SDL_GetWindows") private func SDL_GetWindows(_ count: UnsafeMutablePointer<Int32>?) -> UnsafeMutablePointer<OpaquePointer?>?
@_silgen_name("SDL_GetWindowID") private func SDL_GetWindowID(_ window: OpaquePointer?) -> UInt32
@_silgen_name("SDL_free") private func SDL_free(_ memory: UnsafeMutableRawPointer?)
