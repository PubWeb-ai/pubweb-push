import XCTest
@testable import PubWebPush

/// The fixed story whose requests PubWeb's server contract tests read. With
/// `PUBWEB_PUSH_WIRE_OUT=/path/ios.json` it writes them there, as sent: a JSON array of `{"path", "body"}`. The story:
/// a register, one tap on a PubWeb push, then `pushOptOut()`'s unregister, and last the analytics batch that carries the
/// tap's `notification_open` with `c` and `d` (PubWeb Analytics' own engine, through the calls `PushBridge` makes).
final class WireRecordingTests: XCTestCase {
    func testTheRecordedStory() throws {
        let phone = Phone()
        phone.system.permission.value = .authorized
        let analytics = try AnalyticsRecording(key: appKey, endpoint: batch, install: phone.install)
        // The person agreed in the app's own screen before the token came: one register.
        let engine = phone.launch { $0.setConsent(true) }
        phone.analytics.onOpened.value = { analytics.notificationOpened(campaign: $0, delivery: $1) }
        engine.notificationOpened(OpenTests.push())
        phone.settle()
        engine.pushOptOut()
        phone.settle()

        let batchBody = try XCTUnwrap(analytics.batch())
        let sentBatch = json(batchBody)
        XCTAssertEqual(sentBatch["k"] as? String, appKey)
        XCTAssertEqual((sentBatch["device"] as? [String: Any])?["install_id"] as? String, phone.install)
        let opens = (sentBatch["events"] as? [[String: Any]] ?? []).filter { $0["ev"] as? String == "notification_open" }
        XCTAssertEqual(opens.count, 1)
        XCTAssertEqual(opens.first?["props"] as? [String: String], ["c": OpenTests.campaign, "d": OpenTests.delivery])

        let calls = phone.transport.calls.value
        XCTAssertEqual(calls.map(\.path), ["push/register", "push/interaction", "push/unregister"])
        let register = calls[0].json
        XCTAssertEqual(Set(register.keys), RegisterTests.registerKeys)
        XCTAssertEqual(register.filter { $0.key != "install_id" } as? [String: AnyHashable], [
            "k": appKey, "v": 1, "platform": "ios", "provider": "apns", "address_type": "apns", "address": deviceTokenHex,
            "env": "production", "permission": "authorized", "marketing_consent": true, "app_version": "3.4.1",
            "sdk_version": "0.2.0", "os_version": "18.2", "locale": "pt-BR", "timezone": "America/Sao_Paulo",
            "device_type": "phone",
        ])
        XCTAssertEqual(deviceTokenHex.range(of: "^[0-9a-f]{64}$", options: .regularExpression)?.isEmpty, false)
        XCTAssertEqual(calls[1].json as? [String: AnyHashable], [
            "k": appKey, "v": 1, "install_id": phone.install, "c": OpenTests.campaign, "d": OpenTests.delivery,
            "t": OpenTests.signature, "type": "open",
        ])
        XCTAssertEqual(
            String(decoding: calls[1].body, as: UTF8.self).range(of: #"^\{"k":"[^"]+","v":1,"install_id":"[^"]+","c":"[^"]+","d":"[^"]+","t":"[^"]+","type":"open"\}$"#, options: .regularExpression)?.isEmpty,
            false, "the contract's order"
        )
        XCTAssertEqual(calls[2].json as? [String: AnyHashable], ["k": appKey, "v": 1, "install_id": phone.install])
        XCTAssertEqual(calls[0].install, phone.install)
        XCTAssertEqual(calls[1].install, phone.install)

        guard let path = ProcessInfo.processInfo.environment["PUBWEB_PUSH_WIRE_OUT"] else { return }
        let rows = calls.map { #"{"path":"\#($0.path)","body":\#(String(decoding: $0.body, as: UTF8.self))}"# }
            + [#"{"path":"sdk/batch","body":\#(String(decoding: batchBody, as: UTF8.self))}"#]
        try "[\(rows.joined(separator: ",\n"))]\n".write(toFile: path, atomically: true, encoding: .utf8)
    }
}
