import XCTest
import PubWebAnalytics
@testable import PubWebPush

/// The register: its body, when it goes, and what each answer does (`CONTRACT.md`, Wire, When the library registers,
/// Answers).
final class RegisterTests: XCTestCase {
    static let registerKeys: Set = [
        "k", "v", "install_id", "platform", "provider", "address_type", "address", "env", "permission", "marketing_consent",
        "app_version", "sdk_version", "os_version", "locale", "timezone", "device_type",
    ]

    func testTheBodyIsTheContracts() throws {
        let phone = Phone()
        phone.launch()
        XCTAssertEqual(phone.transport.paths, ["push/register"])
        let call = try XCTUnwrap(phone.transport.registers.first)
        XCTAssertEqual(call.url.absoluteString, "https://example.test/api/sdk/push/register")
        let body = call.json
        XCTAssertEqual(Set(body.keys), Self.registerKeys, "every key, and no other")
        XCTAssertEqual(body.filter { $0.key != "marketing_consent" } as? [String: AnyHashable], [
            "k": appKey, "v": 1, "install_id": phone.install, "platform": "ios", "provider": "apns", "address_type": "apns",
            "address": deviceTokenHex, "env": "production", "permission": "authorized", "app_version": "3.4.1",
            "sdk_version": "0.2.1", "os_version": "18.2", "locale": "pt-BR", "timezone": "America/Sao_Paulo",
            "device_type": "phone",
        ])
        XCTAssertTrue(body["marketing_consent"] is NSNull, "always present: null = not asked")
        let text = String(decoding: call.body, as: UTF8.self)
        XCTAssertTrue(text.hasPrefix(#"{"k":"\#(appKey)","v":1,"install_id":"\#(phone.install)","platform":"ios","#), text)
        XCTAssertTrue(text.hasSuffix(#","device_type":"phone"}"#), "the contract's order")
        XCTAssertTrue(text.contains(#""timezone":"America/Sao_Paulo""#), text)
        XCTAssertEqual(deviceTokenHex.count, 64)
        XCTAssertEqual(deviceTokenHex, deviceTokenHex.lowercased())
        XCTAssertEqual(PubWebPush.version, "0.2.1")
    }

    func testTheEnvironmentComesFromTheProfileUnlessTheAppSetsIt() {
        let cases: [(String?, PubWebPush.Options.Environment, String)] = [
            (nil, .automatic, "production"), ("development", .automatic, "sandbox"), ("production", .automatic, "production"),
            ("development", .production, "production"), (nil, .sandbox, "sandbox"),
        ]
        for (aps, environment, env) in cases {
            let phone = Phone()
            phone.system.aps.value = aps
            phone.launch(options: .init(environment: environment))
            XCTAssertEqual(phone.transport.registers.first?.json["env"] as? String, env, "\(aps ?? "none") \(environment)")
            XCTAssertEqual(phone.transport.registers.first?.json["provider"] as? String, "apns", "env only with apns")
        }
    }

    func testTheProvisioningProfileIsRead() {
        func profile(_ entitlements: String) -> Data {
            Data([0x30, 0x82, 0x1F, 0x00, 0x06, 0x09]) + Data("""
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            <plist version="1.0"><dict><key>Name</key><string>Shop</string>\
            <key>Entitlements</key><dict>\(entitlements)</dict></dict></plist>
            """.utf8) + Data([0xA0, 0x82, 0x0B, 0x00])
        }
        XCTAssertEqual(ProvisioningProfile.apsEnvironment(in: profile(
            "<key>aps-environment</key><string>development</string>"
        )), "development")
        XCTAssertEqual(ProvisioningProfile.apsEnvironment(in: profile(
            "<key>get-task-allow</key><false/><key>aps-environment</key><string>production</string>"
        )), "production")
        XCTAssertNil(ProvisioningProfile.apsEnvironment(in: profile("<key>get-task-allow</key><true/>")))
        XCTAssertNil(ProvisioningProfile.apsEnvironment(in: Data("not a profile".utf8)))
        XCTAssertEqual(ProvisioningProfile.env("development"), "sandbox")
        XCTAssertEqual(ProvisioningProfile.env("production"), "production")
        XCTAssertEqual(ProvisioningProfile.env(nil), "production", "a build with no profile is the App Store's")
    }

    // MARK: - When

    func testOnceAtEveryLaunch() {
        let phone = Phone()
        phone.launch()
        phone.foreground()
        phone.foreground()
        XCTAssertEqual(phone.transport.registers.count, 1, "once per launch")
        XCTAssertEqual(phone.engine?.status, .registered)
        phone.launch()
        XCTAssertEqual(phone.transport.registers.count, 2, "a launch registers again")
    }

    func testAgainWhenThePermissionTheConsentOrTheTokenChanged() throws {
        let phone = Phone()
        let engine = phone.launch()
        func sent() -> [[String: Any]] { phone.transport.registers.map(\.json) }
        phone.system.permission.value = .denied
        phone.foreground()
        phone.foreground()
        XCTAssertEqual(sent().map { $0["permission"] as? String }, ["authorized", "denied"])
        engine.setConsent(true)
        phone.settle()
        engine.setConsent(true)
        phone.settle()
        engine.setConsent(false)
        phone.settle()
        engine.setConsent(nil)
        phone.settle()
        XCTAssertEqual(sent().count, 5)
        XCTAssertEqual(sent()[2]["marketing_consent"] as? Bool, true)
        XCTAssertEqual(sent()[3]["marketing_consent"] as? Bool, false)
        XCTAssertTrue(sent()[4]["marketing_consent"] is NSNull)
        let other = Data(repeating: 0xAB, count: 32)
        engine.setPushToken(other)
        phone.settle()
        engine.setPushToken(other)
        phone.foreground()
        XCTAssertEqual(sent().count, 6)
        XCTAssertEqual(sent().last?["address"] as? String, String(repeating: "ab", count: 32))
        XCTAssertEqual(engine.status, .registered)
    }

    func testTheConsentIsKeptOnTheDevice() {
        let phone = Phone()
        phone.launch().setConsent(true)
        phone.settle()
        XCTAssertEqual(phone.text(Files.consent), "true")
        phone.launch()
        XCTAssertEqual(phone.transport.registers.last?.json["marketing_consent"] as? Bool, true)
    }

    func testOnlyRequestPushPermissionAsksAndItRegistersTheAnswer() {
        let phone = Phone()
        phone.system.permission.value = .notDetermined
        let engine = phone.launch()
        phone.foreground()
        XCTAssertEqual(phone.system.questions.value, [], "configure and the foreground only read it")
        let answered = Shared<Bool?>(nil)
        phone.system.answer.value = .provisional
        engine.requestPermission(provisional: true) { answered.value = $0 }
        phone.settle()
        XCTAssertEqual(answered.value, true)
        phone.system.answer.value = .denied
        engine.requestPermission(provisional: false) { answered.value = $0 }
        phone.settle()
        XCTAssertEqual(answered.value, false)
        XCTAssertEqual(phone.system.questions.value, [true, false])
        XCTAssertEqual(phone.transport.registers.map { $0.json["permission"] as? String }, [
            "not_determined", "provisional", "denied",
        ], "sent whatever the permission")
        XCTAssertTrue(Permission.ephemeral.allows)
        XCTAssertFalse(Permission.notDetermined.allows)
    }

    func testResetRegistersTheSameAddressForTheNewInstallWithoutConsent() throws {
        let phone = Phone()
        let engine = phone.launch()
        engine.setConsent(true)
        phone.settle()
        let new = phone.analytics.reset()
        phone.settle()
        let last = try XCTUnwrap(phone.transport.registers.last)
        XCTAssertEqual(phone.transport.registers.count, 3)
        XCTAssertEqual(last.install, new)
        XCTAssertEqual(last.json["address"] as? String, deviceTokenHex)
        XCTAssertTrue(last.json["marketing_consent"] is NSNull, "reset() deletes the consent")
        XCTAssertFalse(phone.has(Files.consent))
        XCTAssertEqual(phone.system.questions.value, [], "no new question")
        XCTAssertFalse(phone.has(Files.previous), "accepted: the address belongs to the new install")
        XCTAssertTrue(phone.text(Files.registered)?.contains(new) ?? false)
    }

    /// Analytics shows the new id a moment before its hook reaches the queue. A register built in between would carry the
    /// consent of the install before: none goes for the new install until its change is heard.
    func testNoRegisterForANewInstallBeforeItsChangeIsHeard() throws {
        let phone = Phone()
        let engine = phone.launch()
        engine.setConsent(true)
        phone.settle()
        let new = UUID().uuidString.lowercased()
        let old = phone.analytics.renew(new)
        engine.setPushToken(Data(repeating: 0xCD, count: 32))
        phone.settle()
        XCTAssertEqual(phone.transport.registers.count, 2, "none before the hook")
        phone.analytics.tell(old, new)
        phone.settle()
        XCTAssertEqual(phone.transport.registers.count, 3)
        let last = try XCTUnwrap(phone.transport.registers.last)
        XCTAssertEqual(last.install, new)
        XCTAssertTrue(last.json["marketing_consent"] is NSNull, "reset() deleted the consent first")
        XCTAssertEqual(engine.status, .registered)
    }

    func testPushOptInRegistersAtOnce() {
        let phone = Phone()
        let engine = phone.launch()
        engine.pushOptOut()
        phone.settle()
        XCTAssertEqual(engine.status, .pushOptedOut)
        phone.foreground()
        XCTAssertEqual(phone.transport.paths, ["push/register", "push/unregister"])
        engine.pushOptIn()
        phone.settle()
        XCTAssertEqual(phone.transport.paths, ["push/register", "push/unregister", "push/register"])
        XCTAssertEqual(engine.status, .registered)
        XCTAssertFalse(phone.has(Files.optedOut))
    }

    func testAProcessIOSStartedInTheBackgroundDoesNotRegister() {
        let phone = Phone()
        let engine = phone.launch(onScreen: false)
        XCTAssertEqual(phone.transport.paths, [])
        XCTAssertEqual(engine.status, .waitingForAnalytics)
        XCTAssertFalse(FileManager.default.fileExists(atPath: phone.folder.path), "nothing to keep: nothing written")
        phone.analytics.comeToScreen()
        phone.settle()
        XCTAssertEqual(phone.transport.paths, ["push/register"])
    }

    func testNothingBeforeAnalyticsHasStarted() {
        let phone = Phone()
        let engine = phone.launch(start: false)
        XCTAssertEqual(engine.status, .waitingForAnalytics)
        XCTAssertNil(engine.installId)
        phone.analytics.start(install: phone.install)
        phone.settle()
        XCTAssertEqual(phone.transport.paths, ["push/register"])
        XCTAssertEqual(engine.installId, phone.install)
    }

    func testNoAddressUntilTheToken() {
        let phone = Phone()
        let engine = phone.launch(token: nil)
        XCTAssertEqual(engine.status, .noAddress)
        engine.setPushToken(Data())
        phone.settle()
        XCTAssertEqual(engine.status, .noAddress)
        engine.setPushToken(deviceToken)
        phone.settle()
        XCTAssertEqual(phone.transport.paths, ["push/register"])
    }

    func testARegisterIsNeverStored() {
        let phone = Phone()
        phone.transport.held.value = true
        phone.launch()
        XCTAssertTrue(phone.text(Files.registered)?.contains(phone.install) ?? false, "written before it left")
        XCTAssertFalse(phone.everything.contains(deviceTokenHex), "never the address")
        // Killed while it was under way. The next launch builds it again, with the values of its own moment.
        phone.transport.held.value = false
        phone.system.permission.value = .denied
        phone.launch()
        XCTAssertEqual(phone.transport.registers.map { $0.json["permission"] as? String }, ["authorized", "denied"])
        XCTAssertFalse(phone.has(Files.outbox))
    }

    // MARK: - Answers

    func testAnAcceptedRegister() {
        for code in [200, 202, 204] {
            let phone = Phone(FakeTransport(.code(code)))
            let engine = phone.launch()
            XCTAssertEqual(engine.status, .registered, "\(code)")
            XCTAssertEqual(phone.timers.asked.value, [])
            let registered = phone.text(Files.registered) ?? ""
            for part in [phone.install, appKey, "example.test"] { XCTAssertTrue(registered.contains(part), part) }
        }
    }

    func testAnInstallPubWebDoesNotKnowYetWaitsAndFlushesAnalyticsOnce() {
        let phone = Phone(FakeTransport(.code(409), .code(409), .code(202)))
        let engine = phone.launch()
        XCTAssertEqual(phone.analytics.flushes.value, 1)
        XCTAssertEqual(engine.status, .registering)
        XCTAssertEqual(phone.timers.waiting, [1])
        phone.timers.fire(1)
        phone.settle()
        XCTAssertEqual(phone.analytics.flushes.value, 1, "the first 409 of this install only")
        phone.timers.fire(2)
        phone.settle()
        XCTAssertEqual(phone.transport.registers.count, 3)
        XCTAssertEqual(engine.status, .registered)
        // A new install: its own first 409 flushes again.
        phone.transport.then(.code(409))
        let new = phone.analytics.reset()
        phone.settle()
        XCTAssertEqual(phone.analytics.flushes.value, 2)
        XCTAssertTrue(phone.has(Files.previous), "the old install waits there until the new one is accepted")
        phone.timers.fire(1)
        phone.settle()
        XCTAssertEqual(phone.transport.registers.last?.install, new)
        XCTAssertFalse(phone.has(Files.previous))
    }

    func testAnUnknownKeyStopsUntilTheNextLaunch() {
        let phone = Phone(FakeTransport(.code(404)))
        let engine = phone.launch()
        XCTAssertEqual(engine.status, .refused)
        engine.setConsent(true)
        phone.system.permission.value = .denied
        phone.foreground()
        XCTAssertEqual(phone.transport.registers.count, 1, "no register until the next launch")
        XCTAssertEqual(phone.timers.asked.value, [])
        XCTAssertEqual(engine.status, .refused)
        let next = phone.launch()
        XCTAssertEqual(phone.transport.registers.count, 2)
        XCTAssertEqual(next.status, .registered)
    }

    func testRetryAfterOrTheBackoff() {
        for code in [429, 503] {
            let phone = Phone(FakeTransport(.code(code, retryAfter: 7), .code(code), .code(202)))
            let engine = phone.launch()
            XCTAssertEqual(phone.timers.waiting, [7], "\(code)")
            XCTAssertEqual(engine.status, .registering)
            phone.timers.fire(7)
            phone.settle()
            XCTAssertEqual(phone.timers.waiting, [1], "no Retry-After: the backoff")
            phone.timers.fire(1)
            phone.settle()
            XCTAssertEqual(phone.transport.registers.count, 3)
            XCTAssertEqual(engine.status, .registered)
        }
    }

    func testARefusedBodyIsNotSentAgain() {
        for code in [400, 413, 422, 418] {
            let phone = Phone(FakeTransport(.code(code)))
            let engine = phone.launch()
            phone.foreground()
            XCTAssertEqual(phone.transport.registers.count, 1, "\(code)")
            XCTAssertEqual(engine.status, .refused)
            XCTAssertEqual(phone.timers.asked.value, [])
            engine.setConsent(true)
            phone.settle()
            XCTAssertEqual(phone.transport.registers.count, 2, "a trigger changed it")
            XCTAssertEqual(engine.status, .registered)
            phone.transport.then(.code(code))
            XCTAssertEqual(phone.launch().status, .refused)
            XCTAssertEqual(phone.launch().status, .registered, "and at the next launch")
            XCTAssertEqual(phone.transport.registers.count, 4)
        }
    }

    func testAnythingElseBacksOffFromOneSecondToFiveMinutes() {
        let failures: [Reply] = [.code(nil), .code(500), .code(302), .code(301), .code(502), .code(504), .code(nil), .code(500),
                                 .code(307), .code(nil), .code(500)]
        let phone = Phone(FakeTransport(failures + [.code(202)]))
        let engine = phone.launch()
        for wait: TimeInterval in [1, 2, 4, 8, 16, 32, 64, 128, 256, 300, 300] {
            XCTAssertEqual(phone.timers.waiting, [wait])
            XCTAssertEqual(engine.status, .registering)
            phone.timers.fire(wait)
            phone.settle()
        }
        XCTAssertEqual(phone.transport.registers.count, 12)
        XCTAssertEqual(engine.status, .registered)
        // Back to the start after a 2xx, and in every process.
        phone.transport.then(.code(500))
        engine.setConsent(true)
        phone.settle()
        XCTAssertEqual(phone.timers.waiting, [1])
        phone.transport.then(.code(500))
        phone.launch()
        XCTAssertEqual(phone.timers.asked.value.suffix(2), [1, 1])
    }

    // MARK: - Status and versions

    func testTheStatusValuesAreTheContracts() {
        let all: [PubWebPush.Status] = [
            .incompatible, .notConfigured, .analyticsOptedOut, .pushOptedOut, .waitingForAnalytics, .noAddress, .refused,
            .registering, .registered,
        ]
        XCTAssertEqual(all.map(\.rawValue), [
            "incompatible", "not_configured", "analytics_opted_out", "push_opted_out", "waiting_for_analytics", "no_address",
            "refused", "registering", "registered",
        ])
        let phone = Phone()
        let engine = Engine(analytics: FakeAnalytics(), transport: phone.transport, system: phone.system, files: phone.files,
                            delay: phone.timers.delay)
        XCTAssertEqual(engine.status, .notConfigured)
    }

    func testBelowAnalyticsLevel1NothingIsSent() {
        let phone = Phone()
        let engine = phone.launch(level: 0)
        engine.configure(.init())
        engine.setConsent(true)
        engine.pushOptOut()
        engine.pushOptIn()
        phone.settle()
        XCTAssertEqual(engine.status, .incompatible)
        XCTAssertEqual(phone.system.lines.value, ["PubWebPush 0.2.1 needs PubWeb Analytics 0.2.0 or later"], "one line")
        XCTAssertEqual(phone.transport.paths, [])
        XCTAssertFalse(phone.analytics.isWatched)
    }

    /// The real analytics of this package, read while the tests run, and the public calls before `configure`.
    func testTheAnalyticsInTheAppIsAtLevel1() async {
        XCTAssertEqual(LiveAnalytics().level, 1)
        // Package.swift asks for 0.4.0 or later.
        XCTAssertNotEqual(PubWeb.version.compare("0.4.0", options: .numeric), .orderedAscending, PubWeb.version)
        XCTAssertEqual(PubWebPush.status, .notConfigured)
        XCTAssertNil(PubWebPush.installId)
        let allowed = await PubWebPush.requestPushPermission()
        XCTAssertFalse(allowed, "no phone here: not determined")
    }
}
