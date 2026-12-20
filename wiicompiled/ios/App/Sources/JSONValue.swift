import Foundation

/// A small JSON wrapper standing in for `org.json.JSONObject`'s get/opt methods (Android's bridge classes), so the
/// Swift ports of LauncherFiles/LauncherSettings/LauncherHttp read the same way. Payloads cross the bridge as JSON
/// text (launcher/src/mobile/electron_shim.ts's `encode`/`decode`; `undefined` survives as the string "__undefined").
enum JSONValue {
    case null
    case bool(Bool)
    case number(Double)
    case string(String)
    case array([JSONValue])
    case object([String: JSONValue])

    static func parse(_ text: String) throws -> JSONValue {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty || trimmed == "null" { return .object([:]) }
        let data = Data(trimmed.utf8)
        let any = try JSONSerialization.jsonObject(with: data, options: [.fragmentsAllowed])
        return JSONValue(any: any)
    }

    init(any: Any) {
        switch any {
        case let v as String: self = .string(v)
        // `as Bool` also matches the numbers 0 and 1 (an NSNumber bridges to Bool), so a handle 1 or a position 0
        // became a bool. Only a real JSON true/false is a CFBoolean.
        case let v as NSNumber:
            self = CFGetTypeID(v) == CFBooleanGetTypeID() ? .bool(v.boolValue) : .number(v.doubleValue)
        case let v as [Any]: self = .array(v.map(JSONValue.init(any:)))
        case let v as [String: Any]: self = .object(v.mapValues(JSONValue.init(any:)))
        default: self = .null
        }
    }

    var jsonObject: Any {
        switch self {
        case .null: return NSNull()
        case .bool(let v): return v
        case .number(let v): return v
        case .string(let v): return v
        case .array(let v): return v.map { $0.jsonObject }
        case .object(let v): return v.mapValues { $0.jsonObject }
        }
    }

    func toJSON() -> String {
        // .fragmentsAllowed: a bare scalar at the top level (android:pathExists's plain "true"/"false" string,
        // android:gameRunning's plain bool) is otherwise not just an error JSONSerialization returns - it's an
        // uncaught NSException ("Invalid top-level type in JSON write"), which crashes the app outright even
        // through a `try?`, since it's raised before the throwing boundary Swift can catch.
        guard let data = try? JSONSerialization.data(withJSONObject: jsonObject, options: [.fragmentsAllowed]) else {
            return "null"
        }
        return String(data: data, encoding: .utf8) ?? "null"
    }

    subscript(key: String) -> JSONValue? {
        if case .object(let dict) = self { return dict[key] }
        return nil
    }

    var stringValue: String? {
        if case .string(let v) = self { return v }
        return nil
    }
    var intValue: Int? {
        if case .number(let v) = self { return Int(v) }
        return nil
    }
    var boolValue: Bool? {
        if case .bool(let v) = self { return v }
        return nil
    }
    var arrayValue: [JSONValue]? {
        if case .array(let v) = self { return v }
        return nil
    }
    var objectValue: [String: JSONValue]? {
        if case .object(let v) = self { return v }
        return nil
    }
    var isNull: Bool {
        if case .null = self { return true }
        return false
    }

    func getString(_ key: String) throws -> String {
        guard let v = self[key]?.stringValue else { throw LauncherBridgeError.failed("EINVAL", "missing \(key)") }
        return v
    }
    func getInt(_ key: String) throws -> Int {
        guard let v = self[key]?.intValue else { throw LauncherBridgeError.failed("EINVAL", "missing \(key)") }
        return v
    }
    func getLong(_ key: String) throws -> Int64 {
        guard case .number(let v)? = self[key] else { throw LauncherBridgeError.failed("EINVAL", "missing \(key)") }
        return Int64(v)
    }
    func optString(_ key: String, _ fallback: String = "") -> String { self[key]?.stringValue ?? fallback }
    func optInt(_ key: String, _ fallback: Int = 0) -> Int { self[key]?.intValue ?? fallback }
    func optBool(_ key: String, _ fallback: Bool = false) -> Bool { self[key]?.boolValue ?? fallback }
    func optLong(_ key: String, _ fallback: Int64 = -1) -> Int64 {
        if case .number(let v)? = self[key] { return Int64(v) }
        return fallback
    }

    static func int(_ n: Int) -> JSONValue { .number(Double(n)) }
    static func double(_ n: Double) -> JSONValue { .number(n) }
}
