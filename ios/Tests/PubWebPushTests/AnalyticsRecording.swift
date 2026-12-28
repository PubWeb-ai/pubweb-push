import Foundation
import XCTest
// Only here: the push library's own types (`Engine`, `Transport`, `Reply`) share these names, so no file imports both.
@testable import PubWebAnalytics

/// PubWeb Analytics' own engine on a phone of the tests, so that the wire recording keeps the batch analytics really sends
/// for the tap's `notification_open` (`../CONTRACT.md`, Payload). The calls are the ones `PushBridge` makes. Nothing leaves
/// the machine: the transport keeps the bodies and answers 202.
final class AnalyticsRecording: @unchecked Sendable {
    private final class Keep: Transport, @unchecked Sendable {
        let bodies = Shared<[Data]>([])

        func send(
            _ body: Data, to endpoint: URL, userAgent: String, done: @escaping @Sendable (Reply) -> Void
        ) -> @Sendable () -> Void {
            bodies.change { $0.append(body) }
            DispatchQueue.global().async { done(Reply(status: 202, retryAfter: nil)) }
            return {}
        }
    }

    private let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    private let transport = Keep()
    private let engine: Engine

    /// Analytics configured with `key`, started and on screen, with `install` as its install id (the push library's).
    init(key: String, endpoint: URL, install: String) throws {
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        try Data(install.utf8).write(to: folder.appendingPathComponent("install_id"))
        let now: Int64 = 1_765_641_600_000
        let app = AppInfo(
            id: "com.acme.shop", version: "3.4.1", build: "341", os: "18.2", model: "iPhone15,2", type: "phone",
            lang: "pt-BR", tz: "America/Sao_Paulo"
        )
        engine = Engine(
            store: Store(root: folder), transport: transport, clock: { now }, uptime: { now }, app: { app },
            delay: { _, _ in }
        )
        engine.configure(key: key, endpoint: endpoint)
        engine.start()
        engine.noteForeground()
        _ = engine.queued
    }

    deinit { try? FileManager.default.removeItem(at: folder) }

    /// What `PushBridge.notificationOpened(campaign:delivery:)` does.
    func notificationOpened(campaign: String, delivery: String) {
        engine.notificationOpened(campaign: campaign, delivery: delivery)
    }

    var installId: String? { engine.installId }

    /// Sends what is queued and returns the one batch.
    func batch() -> Data? {
        _ = engine.queued
        engine.flush()
        eventually { transport.bodies.value.count == 1 }
        return transport.bodies.value.first
    }
}
