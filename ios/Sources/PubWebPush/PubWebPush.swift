import Foundation

/// The public calls (`CONTRACT.md`, API). Any thread may make them; each returns at once, never throws, and the work
/// happens on the library's own queue. It needs PubWeb Analytics 0.2.0 or later in the same app, configured and started.
public enum PubWebPush {
    /// This library's version, sent as `sdk_version`.
    public static let version = "0.2.0"

    public struct Options: Sendable {
        /// Which APNs environment the token belongs to.
        public enum Environment: Sendable {
            /// Read from the build's provisioning profile (`aps-environment`); a build with none is `production`.
            case automatic
            case sandbox
            case production
        }

        public var environment: Environment

        public init(environment: Environment = .automatic) {
            self.environment = environment
        }
    }

    /// What the library is doing: the first of these that holds (`CONTRACT.md`, Status).
    public enum Status: String, Sendable {
        /// The PubWeb Analytics in the app is older than this library needs. Nothing is sent.
        case incompatible
        /// `configure` has not been called in this process.
        case notConfigured = "not_configured"
        /// `PubWeb.optOut()` is in force.
        case analyticsOptedOut = "analytics_opted_out"
        /// `pushOptOut()` is in force.
        case pushOptedOut = "push_opted_out"
        /// Analytics is not configured or started, or has no install id yet; the app has not come to the screen yet; or
        /// the library's files cannot be read yet.
        case waitingForAnalytics = "waiting_for_analytics"
        /// No token in this process yet.
        case noAddress = "no_address"
        /// The last register was refused.
        case refused
        /// A register is under way, waits for its retry, or is due.
        case registering
        /// A register was accepted in this launch.
        case registered
    }

    static let shared = Engine()

    /// At every launch, in `application(_:didFinishLaunchingWithOptions:)`, before or after `PubWeb.configure`, also when
    /// the person has turned the statistics off: it sends an unregister still owed. It shows no question. A second call
    /// does nothing.
    public static func configure(options: Options = Options()) { shared.configure(options) }

    /// From `application(_:didRegisterForRemoteNotificationsWithDeviceToken:)`, at every launch. Kept in memory only.
    public static func setPushToken(_ token: Data) { shared.setPushToken(token) }

    /// The only call that can show the system question: alerts, sounds and badges, and provisional authorization when
    /// `provisional` is true. True when notifications are allowed after it (`authorized`, `provisional`, `ephemeral`).
    public static func requestPushPermission(provisional: Bool = false) async -> Bool {
        await withCheckedContinuation { continuation in
            shared.requestPermission(provisional: provisional) { continuation.resume(returning: $0) }
        }
    }

    /// True for a push PubWeb sent: its `userInfo["pw"]` has a string `d`. The app hands every other notification to its own
    /// code or SDK. Reads `pw` only, never the alert.
    public static func isPubWebNotification(_ userInfo: [AnyHashable: Any]) -> Bool { Payload.read(userInfo) != nil }

    /// From `userNotificationCenter(_:didReceive:withCompletionHandler:)`, for the default action. Counts the open of a PubWeb
    /// push once per process (a test push, which carries no `c`, counts nothing) and returns the push's link: `http`, `https`
    /// or a scheme the app declares, else nil. The app opens the link itself, with its own navigation. Returns at once; the
    /// open is posted later, once analytics has started in this launch, and is kept and retried when it cannot be delivered.
    @discardableResult
    public static func notificationOpened(_ userInfo: [AnyHashable: Any]) -> URL? { shared.notificationOpened(userInfo) }

    /// Stops PubWeb pushes to this device, for this launch and the next ones. Analytics and the consent stay as they are.
    public static func pushOptOut() { shared.pushOptOut() }

    /// Allows PubWeb pushes again and registers at once.
    public static func pushOptIn() { shared.pushOptIn() }

    /// true: the person agreed to promotional pushes in the app's own screen; false: no; nil: not asked. Only true lets
    /// promotions through. Kept on the device; `PubWeb.reset()` deletes it.
    public static func setPushMarketingConsent(_ granted: Bool?) { shared.setConsent(granted) }

    /// This install's id, for "Send test" in the PubWeb panel. nil until analytics has read its files in this launch.
    public static var installId: String? { shared.installId }

    public static var status: Status { shared.status }
}
