import Foundation
@_spi(PubWebPush) import PubWebAnalytics

/// The envelope values a register repeats (`CONTRACT.md`, Wire).
struct Envelope: Equatable, Sendable {
    var appVersion: String
    var osVersion: String
    var locale: String
    var timezone: String
    var deviceType: String
}

/// What this library reads from PubWeb Analytics while the app runs. Every read answers at once, from any thread.
protocol Analytics: Sendable {
    /// Push support level of the analytics library in the app.
    var level: Int { get }
    var installId: String? { get }
    /// Counts a `PubWeb.optOut()` from the moment it is called.
    var isOptedOut: Bool { get }
    var key: String? { get }
    var endpoint: URL { get }
    var isConfigured: Bool { get }
    var isStarted: Bool { get }
    var cameToScreen: Bool { get }
    var envelope: Envelope? { get }
    func flush()
    /// Records `notification_open` for a counted tap, with the push's campaign and delivery (`CONTRACT.md`, Payload).
    func notificationOpened(campaign: String, delivery: String)
    /// `optOut` runs on the thread of `PubWeb.optOut()` / `optIn()`, before it returns; the others on analytics' queue.
    func watch(
        optOut: @escaping @Sendable (Bool) -> Void,
        install: @escaping @Sendable (String?, String?) -> Void,
        state: @escaping @Sendable () -> Void
    )
}

/// The PubWeb Analytics of the app, through its `PushBridge`.
struct LiveAnalytics: Analytics {
    var level: Int { PushBridge.level }
    var installId: String? { PushBridge.installId }
    var isOptedOut: Bool { PushBridge.isOptedOut }
    var key: String? { PushBridge.key }
    var endpoint: URL { PushBridge.endpoint }
    var isConfigured: Bool { PushBridge.isConfigured }
    var isStarted: Bool { PushBridge.isStarted }
    var cameToScreen: Bool { PushBridge.cameToScreen }

    var envelope: Envelope? {
        PushBridge.envelope.map {
            Envelope(appVersion: $0.appVersion, osVersion: $0.osVersion, locale: $0.lang, timezone: $0.tz, deviceType: $0.deviceType)
        }
    }

    func flush() { PushBridge.flush() }

    /// Analytics' own `notification_open`, with the push's `c` and `d` as props (`pubweb-analytics` CONTRACT.md, Push
    /// support). Never `PubWeb.notificationOpened()`: that one is the app's, for notifications PubWeb did not send.
    func notificationOpened(campaign: String, delivery: String) {
        PushBridge.notificationOpened(campaign: campaign, delivery: delivery)
    }

    func watch(
        optOut: @escaping @Sendable (Bool) -> Void,
        install: @escaping @Sendable (String?, String?) -> Void,
        state: @escaping @Sendable () -> Void
    ) {
        PushBridge.onOptOutChanged = optOut
        PushBridge.onInstallChanged = install
        PushBridge.onStateChanged = state
    }
}

/// What came back. nil status: no network, a cut request, or no answer.
struct Reply: Sendable {
    var status: Int?
    var retryAfter: TimeInterval?
}

protocol Transport: Sendable {
    /// Returns at once, when the request has started, and calls `done` once, on any thread. What it returns cuts the
    /// request, also at once.
    func send(_ body: Data, to endpoint: URL, done: @escaping @Sendable (Reply) -> Void) -> @Sendable () -> Void
}

/// Analytics' own connection, with its user agent: no cookie, no cache, no redirect.
struct AnalyticsTransport: Transport {
    func send(_ body: Data, to endpoint: URL, done: @escaping @Sendable (Reply) -> Void) -> @Sendable () -> Void {
        PushBridge.post(body, to: endpoint) { answer in
            done(Reply(status: answer?.code, retryAfter: answer?.retryAfter))
        }
    }
}
