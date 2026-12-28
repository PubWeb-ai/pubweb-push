import Foundation

/// What the library reads of a push: `userInfo["pw"]` and nothing else (`CONTRACT.md`, Payload). The alert (`aps`), the
/// title and the body are never read.
struct Push: Sendable {
    /// The delivery: this push to this device. Its presence is what makes a push PubWeb's.
    var delivery: String
    var campaign: String?
    var signature: String?
    var link: String?

    /// The three values that make an open count, each in its form: `c` and `d` lowercase UUIDs, `t` a non-empty string.
    /// nil for a test push (`d` only) and for anything that is not in those forms.
    var counted: (campaign: String, delivery: String, signature: String)? {
        guard let campaign, let signature, !signature.isEmpty, Payload.isLowerUuid(campaign), Payload.isLowerUuid(delivery) else {
            return nil
        }
        return (campaign, delivery, signature)
    }

    /// The push's link when its scheme is `http` or `https`, or one the app declares itself; nil for anything else, for a
    /// relative link and for none.
    func url(declaring schemes: Set<String>) -> URL? {
        guard let link, let url = URL(string: link), let scheme = url.scheme?.lowercased() else { return nil }
        return scheme == "http" || scheme == "https" || schemes.contains(scheme) ? url : nil
    }
}

enum Payload {
    /// nil when `pw` is missing, is not a dictionary, or has no string `d`: the push is not PubWeb's.
    static func read(_ userInfo: [AnyHashable: Any]) -> Push? {
        guard let pw = userInfo["pw"] as? [AnyHashable: Any], let delivery = pw["d"] as? String else { return nil }
        return Push(delivery: delivery, campaign: pw["c"] as? String, signature: pw["t"] as? String, link: pw["l"] as? String)
    }

    /// The whole text, not a piece of it: `$` would also accept a line break at the end.
    static func isLowerUuid(_ text: String) -> Bool {
        text.range(of: "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\z", options: .regularExpression) != nil
    }
}
