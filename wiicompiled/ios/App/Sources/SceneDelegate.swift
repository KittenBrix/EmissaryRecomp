import UIKit

final class SceneDelegate: UIResponder, UIWindowSceneDelegate {
    var window: UIWindow?

    func scene(_ scene: UIScene, willConnectTo session: UISceneSession, options connectionOptions: UIScene.ConnectionOptions) {
        guard let windowScene = scene as? UIWindowScene else { return }
        let window = UIWindow(windowScene: windowScene)
        window.rootViewController = LauncherViewController()
        window.makeKeyAndVisible()
        self.window = window
        LauncherGame.autoCycleIfRequested()
    }

    func sceneDidBecomeActive(_ scene: UIScene) {
        AppUpdate.shared.launcherShown()
    }
}
