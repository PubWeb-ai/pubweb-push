import Foundation
import os

/// What the library asks of the phone. Never the notification delegate, never a replaced method.
protocol System: Sendable {
    /// The permission now, without asking. `done` runs once, on any thread.
    func readPermission(_ done: @escaping @Sendable (Permission) -> Void)
    /// The only call that can show the system question.
    func requestPermission(provisional: Bool, _ done: @escaping @Sendable (Permission) -> Void)
    /// `aps-environment` of the build's provisioning profile (`development` or `production`), nil without one.
    func apsEnvironment() -> String?
    /// The URL schemes the app itself declares (`CFBundleURLTypes`), lowercase: a push's link may use one of them.
    func declaredSchemes() -> Set<String>
    /// `foreground` at every foreground; `background` when the app leaves the screen, with the end of the time the
    /// system gave.
    func follow(
        foreground: @escaping @Sendable () -> Void,
        background: @escaping @Sendable (_ finished: @escaping @Sendable () -> Void) -> Void
    )
    func log(_ line: String)
}

enum ProvisioningProfile {
    /// The profile is a signed message whose content is a property list, written as XML inside it.
    static func apsEnvironment(in data: Data) -> String? {
        guard let start = data.range(of: Data("<?xml".utf8)) ?? data.range(of: Data("<plist".utf8)),
              let end = data.range(of: Data("</plist>".utf8), in: start.lowerBound..<data.endIndex),
              let plist = try? PropertyListSerialization.propertyList(
                  from: data.subdata(in: start.lowerBound..<end.upperBound), format: nil
              ) as? [String: Any],
              let entitlements = plist["Entitlements"] as? [String: Any]
        else { return nil }
        return entitlements["aps-environment"] as? String
    }

    /// `sandbox` or `production`, as the register sends it. A build with no profile (the App Store's) is `production`.
    static func env(_ apsEnvironment: String?) -> String { apsEnvironment == "development" ? "sandbox" : "production" }
}

#if os(iOS)
import UIKit
import UserNotifications

struct PhoneSystem: System {
    func readPermission(_ done: @escaping @Sendable (Permission) -> Void) {
        UNUserNotificationCenter.current().getNotificationSettings { done(Self.permission($0.authorizationStatus)) }
    }

    func requestPermission(provisional: Bool, _ done: @escaping @Sendable (Permission) -> Void) {
        var options: UNAuthorizationOptions = [.alert, .sound, .badge]
        if provisional { options.insert(.provisional) }
        UNUserNotificationCenter.current().requestAuthorization(options: options) { _, _ in readPermission(done) }
    }

    func apsEnvironment() -> String? {
        guard let path = Bundle.main.path(forResource: "embedded", ofType: "mobileprovision"),
              let data = FileManager.default.contents(atPath: path) else { return nil }
        return ProvisioningProfile.apsEnvironment(in: data)
    }

    func declaredSchemes() -> Set<String> {
        let types = Bundle.main.object(forInfoDictionaryKey: "CFBundleURLTypes") as? [[String: Any]] ?? []
        return Set(types.flatMap { ($0["CFBundleURLSchemes"] as? [String]) ?? [] }.map { $0.lowercased() })
    }

    func follow(
        foreground: @escaping @Sendable () -> Void,
        background: @escaping @Sendable (_ finished: @escaping @Sendable () -> Void) -> Void
    ) {
        let center = NotificationCenter.default
        for name in [UIApplication.willEnterForegroundNotification, UIApplication.didBecomeActiveNotification] {
            center.addObserver(forName: name, object: nil, queue: nil) { _ in foreground() }
        }
        center.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: nil) { _ in
            onMain {
                let task = BackgroundTask()
                background { onMain { task.end() } }
            }
        }
    }

    func log(_ line: String) { Logger(subsystem: "ai.pubweb.push", category: "PubWebPush").error("\(line, privacy: .public)") }

    static func permission(_ status: UNAuthorizationStatus) -> Permission {
        switch status {
        case .authorized: return .authorized
        case .provisional: return .provisional
        case .ephemeral: return .ephemeral
        case .denied: return .denied
        case .notDetermined: return .notDetermined
        @unknown default: return .notDetermined
        }
    }

    private func onMain(_ body: @escaping @MainActor @Sendable () -> Void) {
        if Thread.isMainThread { MainActor.assumeIsolated(body) } else { DispatchQueue.main.async { MainActor.assumeIsolated(body) } }
    }
}

/// The time iOS gives to finish a request after the app leaves the screen. It must be given back, also when it runs out.
@MainActor
private final class BackgroundTask {
    private var id = UIBackgroundTaskIdentifier.invalid

    init() {
        id = UIApplication.shared.beginBackgroundTask(withName: "ai.pubweb.push") { [weak self] in
            MainActor.assumeIsolated { self?.end() }
        }
    }

    func end() {
        guard id != .invalid else { return }
        UIApplication.shared.endBackgroundTask(id)
        id = .invalid
    }
}

typealias DefaultSystem = PhoneSystem
#else
/// Not a phone: the tests on the Mac give their own.
struct NoSystem: System {
    func readPermission(_ done: @escaping @Sendable (Permission) -> Void) { done(.notDetermined) }
    func requestPermission(provisional: Bool, _ done: @escaping @Sendable (Permission) -> Void) { done(.notDetermined) }
    func apsEnvironment() -> String? { nil }
    func declaredSchemes() -> Set<String> { [] }
    func follow(
        foreground: @escaping @Sendable () -> Void,
        background: @escaping @Sendable (_ finished: @escaping @Sendable () -> Void) -> Void
    ) {}
    func log(_ line: String) { Logger(subsystem: "ai.pubweb.push", category: "PubWebPush").error("\(line, privacy: .public)") }
}

typealias DefaultSystem = NoSystem
#endif
