import Foundation

/// Where a call goes: one install of one app on one server. The address is never part of it.
struct Target: Codable, Hashable, Sendable {
    var install: String
    var key: String
    /// Analytics' batch endpoint, from which the push endpoints come.
    var endpoint: URL

    enum CodingKeys: String, CodingKey {
        case install = "install_id"
        case key = "k"
        case endpoint
    }
}

/// What a register carries that can change within a launch.
struct Values: Equatable, Sendable {
    var target: Target
    var address: String
    var permission: Permission
    var consent: Bool?
    var env: String
}

enum Permission: String, Sendable {
    case authorized, provisional, ephemeral, denied
    case notDetermined = "not_determined"

    /// What `requestPushPermission` answers.
    var allows: Bool { self == .authorized || self == .provisional || self == .ephemeral }
}

enum Wire {
    static let register = "push/register"
    static let unregister = "push/unregister"
    static let interaction = "push/interaction"

    /// The last path segment of analytics' endpoint replaced, with the scheme, host, port and the rest of the path kept,
    /// and no query or fragment: `…/api/sdk/batch` gives `…/api/sdk/push/register`.
    static func endpoint(_ batch: URL, _ call: String) -> URL? {
        guard var parts = URLComponents(url: batch, resolvingAgainstBaseURL: true) else { return nil }
        var segments = parts.percentEncodedPath.components(separatedBy: "/")
        segments[segments.count - 1] = call
        let path = segments.joined(separator: "/")
        parts.percentEncodedPath = path.hasPrefix("/") ? path : "/" + path
        parts.query = nil
        parts.fragment = nil
        return parts.url
    }

    static func register(_ values: Values, _ envelope: Envelope) -> Data? {
        encode([
            ("k", values.target.key),
            ("v", 1),
            ("install_id", values.target.install),
            ("platform", "ios"),
            ("provider", "apns"),
            ("address_type", "apns"),
            ("address", values.address),
            ("env", values.env),
            ("permission", values.permission.rawValue),
            ("marketing_consent", values.consent.map { $0 as Any } ?? NSNull()),
            ("app_version", envelope.appVersion),
            ("sdk_version", PubWebPush.version),
            ("os_version", envelope.osVersion),
            ("locale", envelope.locale),
            ("timezone", envelope.timezone),
            ("device_type", envelope.deviceType),
        ])
    }

    static func unregister(_ target: Target) -> Data? {
        encode([("k", target.key), ("v", 1), ("install_id", target.install)])
    }

    /// One counted tap: `c`, `d` and `t` as the push carried them, and `type`, the only value of v1.
    static func interaction(_ open: Open) -> Data? {
        encode([
            ("k", open.target.key),
            ("v", 1),
            ("install_id", open.target.install),
            ("c", open.campaign),
            ("d", open.delivery),
            ("t", open.signature),
            ("type", "open"),
        ])
    }

    /// The APNs device token as lowercase hex, two characters per byte.
    static func hex(_ token: Data) -> String { token.map { String(format: "%02x", $0) }.joined() }

    /// One JSON object with its keys in the order of `CONTRACT.md`, so that a body reads as the contract does. Each key
    /// and value is written by `JSONSerialization`; nil when one cannot be.
    private static func encode(_ fields: [(String, Any)]) -> Data? {
        var body = Data("{".utf8)
        for (index, (name, value)) in fields.enumerated() {
            guard let name = fragment(name), let value = fragment(value) else { return nil }
            if index > 0 { body.append(contentsOf: Array(",".utf8)) }
            body.append(name)
            body.append(contentsOf: Array(":".utf8))
            body.append(value)
        }
        body.append(contentsOf: Array("}".utf8))
        return body
    }

    private static func fragment(_ value: Any) -> Data? {
        guard JSONSerialization.isValidJSONObject([value]) else { return nil }
        return try? JSONSerialization.data(withJSONObject: value, options: [.fragmentsAllowed, .withoutEscapingSlashes])
    }
}
