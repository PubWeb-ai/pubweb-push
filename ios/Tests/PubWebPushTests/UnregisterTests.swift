import XCTest
import PubWebAnalytics
@testable import PubWebPush

/// The opt-outs, the unregister and what each answer does to it, the files, and the order of the requests
/// (`CONTRACT.md`, Opt-out, reset(), Answers, Delivery, Files).
final class UnregisterTests: XCTestCase {
    /// A launch whose register was accepted, then `pushOptOut()` with `reply` for its unregister.
    private func optedOut(_ reply: Reply) -> Phone {
        let phone = Phone(FakeTransport(.code(202), reply))
        phone.launch().pushOptOut()
        phone.settle()
        return phone
    }

    func testTheBodyAndTheEndpoints() throws {
        let local = URL(string: "http://127.0.0.1:8080/api/sdk/batch?debug=1#top")!
        let phone = Phone()
        phone.launch(endpoint: local).pushOptOut()
        phone.settle()
        XCTAssertEqual(phone.transport.calls.value.map(\.url.absoluteString), [
            "http://127.0.0.1:8080/api/sdk/push/register", "http://127.0.0.1:8080/api/sdk/push/unregister",
        ])
        let unregister = try XCTUnwrap(phone.transport.unregisters.first)
        XCTAssertEqual(unregister.body, Data(#"{"k":"\#(appKey)","v":1,"install_id":"\#(phone.install)"}"#.utf8))
        let standard = PubWeb.Options().endpoint
        XCTAssertEqual(standard.absoluteString, "https://collect.pubweb.app/api/sdk/batch")
        XCTAssertEqual(Wire.endpoint(standard, Wire.register)?.absoluteString, "https://collect.pubweb.app/api/sdk/push/register")
        XCTAssertEqual(
            Wire.endpoint(standard, Wire.unregister)?.absoluteString, "https://collect.pubweb.app/api/sdk/push/unregister"
        )
        XCTAssertEqual(
            Wire.endpoint(URL(string: "https://a.test:8443/x/y/batch")!, Wire.register)?.absoluteString,
            "https://a.test:8443/x/y/push/register"
        )
    }

    // MARK: - The opt-outs

    func testPubWebOptOutCutsTheRegisterUnderWayAndUnregisters() {
        let phone = Phone()
        phone.transport.held.value = true
        let engine = phone.launch()
        XCTAssertEqual(phone.transport.paths, ["push/register"])
        phone.analytics.optOut()
        XCTAssertEqual(phone.transport.cancels.value, 1, "cut before optOut() returned")
        phone.transport.gate.value = true
        phone.transport.release()
        phone.settle()
        XCTAssertEqual(phone.transport.paths, ["push/register", "push/unregister"])
        XCTAssertEqual(phone.transport.unregisters.first?.install, phone.install)
        XCTAssertEqual(phone.timers.asked.value, [Engine.cutRegisterDelay], "no backoff: only the wait of the second unregister")
        engine.setConsent(true)
        engine.setPushToken(Data(repeating: 1, count: 32))
        phone.system.permission.value = .denied
        phone.foreground()
        XCTAssertEqual(phone.transport.paths, ["push/register", "push/unregister"])
        XCTAssertEqual(engine.status, .analyticsOptedOut)
        phone.timers.fire(Engine.cutRegisterDelay)
        phone.settle()
        XCTAssertEqual(phone.transport.paths, ["push/register", "push/unregister", "push/unregister"])
        XCTAssertFalse(phone.has(Files.registered), "settled")
        XCTAssertFalse(phone.has(Files.outbox))
        phone.launch(analyticsOptedOut: true)
        XCTAssertEqual(phone.transport.paths.count, 3, "a settled opt-out sends nothing more")
    }

    func testPushOptOutCutsTheRegisterUnderWayAndUnregisters() {
        let phone = Phone()
        phone.transport.held.value = true
        let engine = phone.launch()
        XCTAssertEqual(phone.transport.paths, ["push/register"])
        engine.pushOptOut()
        XCTAssertEqual(phone.transport.cancels.value, 1, "cut before pushOptOut() returned")
        phone.transport.release()
        phone.settle()
        XCTAssertEqual(phone.transport.paths, ["push/register", "push/unregister"])
        XCTAssertEqual(phone.transport.unregisters.first?.install, phone.install)
        XCTAssertEqual(phone.timers.asked.value, [Engine.cutRegisterDelay], "no backoff: only the wait of the second unregister")
        XCTAssertEqual(engine.status, .pushOptedOut)
    }

    // MARK: - A cut register (`CONTRACT.md`, Opt-out)

    /// Its bytes may reach PubWeb after the first unregister: a second one goes, 60 s later, and nothing more.
    func testARegisterCutByAnOptOutLeadsToExactlyTwoUnregisters() {
        let phone = Phone()
        phone.transport.held.value = true
        let engine = phone.launch()
        engine.pushOptOut()
        phone.transport.release()
        phone.settle()
        XCTAssertEqual(phone.transport.paths, ["push/register", "push/unregister"])
        XCTAssertEqual(phone.timers.waiting, [Engine.cutRegisterDelay])
        XCTAssertTrue(phone.has(Files.registered), "kept until the second one leaves")
        XCTAssertTrue(phone.has(Files.outbox))
        phone.foreground()
        XCTAssertEqual(phone.transport.unregisters.count, 1, "not before the wait")
        phone.timers.fire(Engine.cutRegisterDelay)
        phone.settle()
        XCTAssertEqual(phone.transport.paths, ["push/register", "push/unregister", "push/unregister"])
        XCTAssertEqual(phone.transport.unregisters.map(\.install), [phone.install, phone.install])
        XCTAssertFalse(phone.has(Files.registered))
        XCTAssertFalse(phone.has(Files.outbox))
        phone.timers.fireAll()
        phone.foreground()
        phone.launch()
        XCTAssertEqual(phone.transport.unregisters.count, 2, "one more per cut, never a third")
        XCTAssertEqual(engine.status, .pushOptedOut)
    }

    func testAnOptOutWithNoRegisterUnderWayLeadsToExactlyOneUnregister() {
        for analytics in [true, false] {
            let phone = Phone()
            let engine = phone.launch()
            if analytics { phone.analytics.optOut() } else { engine.pushOptOut() }
            phone.settle()
            XCTAssertEqual(phone.timers.asked.value, [], "\(analytics)")
            phone.timers.fireAll()
            phone.foreground()
            phone.launch(analyticsOptedOut: analytics)
            XCTAssertEqual(phone.transport.paths, ["push/register", "push/unregister"], "\(analytics)")
            XCTAssertFalse(phone.has(Files.registered))
        }
    }

    /// Killed while it waits: the entry is still in `outbox`, and the next process sends it, once.
    func testTheSecondUnregisterOfACutRegisterSurvivesAKill() throws {
        let phone = Phone()
        phone.transport.held.value = true
        let engine = phone.launch()
        engine.pushOptOut()
        phone.transport.release()
        phone.settle()
        XCTAssertEqual(phone.transport.unregisters.count, 1)
        // The timer of the killed process never runs.
        let next = phone.launch(configure: false, token: nil)
        XCTAssertEqual(phone.transport.paths, ["push/register", "push/unregister", "push/unregister"])
        let last = try XCTUnwrap(phone.transport.calls.value.last)
        XCTAssertEqual(last.body, Data(#"{"k":"\#(appKey)","v":1,"install_id":"\#(phone.install)"}"#.utf8))
        XCTAssertFalse(phone.has(Files.outbox))
        XCTAssertFalse(phone.has(Files.registered))
        XCTAssertEqual(next.status, .pushOptedOut)
        phone.launch()
        XCTAssertEqual(phone.transport.unregisters.count, 2)
    }

    /// The second send is one of the entry's own: `pushOptIn()` drops it while it waits, and registers.
    func testPushOptInDropsTheSecondUnregisterWhileItWaits() {
        let phone = Phone()
        phone.transport.held.value = true
        let engine = phone.launch()
        engine.pushOptOut()
        phone.transport.release()
        phone.settle()
        engine.pushOptIn()
        phone.settle()
        phone.timers.fireAll()
        phone.settle()
        XCTAssertEqual(phone.transport.paths, ["push/register", "push/unregister", "push/register"])
        XCTAssertEqual(engine.status, .registered)
    }

    /// The last check and the start of a register are one step: whichever comes first, nothing starts after the call.
    func testNoRegisterStartsAfterAnOptOutReturns() {
        for analytics in [true, false] {
            for _ in 0..<10 {
                let phone = Phone()
                let engine = phone.launch()
                engine.setConsent(true)
                if analytics { phone.analytics.optOut() } else { engine.pushOptOut() }
                phone.transport.gate.value = true
                phone.settle()
                engine.setConsent(false)
                phone.foreground()
                XCTAssertEqual(phone.transport.registers.filter(\.afterGate).count, 0)
                XCTAssertEqual(phone.transport.unregisters.count, 1, "the unregister goes")
                XCTAssertEqual(phone.transport.paths.last, "push/unregister")
            }
        }
    }

    func testPubWebOptInDropsNothing() {
        let phone = Phone(FakeTransport(.code(202), .code(nil)))
        phone.launch()
        phone.analytics.optOut()
        phone.settle()
        phone.analytics.optIn()
        phone.analytics.start(install: phone.install)
        phone.settle()
        XCTAssertEqual(phone.transport.paths, ["push/register", "push/unregister"], "the register waits behind it")
        XCTAssertEqual(phone.engine?.status, .registering, "due, behind the unregister: not the register accepted before")
        phone.timers.fire(1)
        phone.settle()
        XCTAssertEqual(phone.transport.paths, ["push/register", "push/unregister", "push/unregister", "push/register"])
        XCTAssertEqual(phone.engine?.status, .registered)
    }

    func testPushOptInDropsTheWaitingUnregisterOfThisInstall() {
        let phone = Phone(FakeTransport(.code(202), .code(nil)))
        let engine = phone.launch()
        engine.pushOptOut()
        phone.settle()
        XCTAssertTrue(phone.has(Files.outbox))
        XCTAssertTrue(phone.has(Files.optedOut))
        engine.pushOptIn()
        phone.settle()
        XCTAssertFalse(phone.has(Files.outbox))
        XCTAssertFalse(phone.has(Files.optedOut))
        phone.timers.fire(1)
        phone.settle()
        XCTAssertEqual(phone.transport.paths, ["push/register", "push/unregister", "push/register"])
    }

    func testPushOptInKeepsTheUnregisterOfAnAnalyticsOptOut() {
        let phone = Phone(FakeTransport(.code(202), .code(nil)))
        let engine = phone.launch()
        engine.pushOptOut()
        phone.settle()
        phone.analytics.optOut()
        engine.pushOptIn()
        phone.settle()
        XCTAssertTrue(phone.has(Files.outbox))
        phone.timers.fire(1)
        phone.settle()
        XCTAssertEqual(phone.transport.paths, ["push/register", "push/unregister", "push/unregister"])
        XCTAssertEqual(engine.status, .analyticsOptedOut)
    }

    func testPushOptInLetsTheUnregisterUnderWayGoFirst() {
        let phone = Phone()
        let engine = phone.launch()
        phone.transport.held.value = true
        engine.pushOptOut()
        phone.settle()
        engine.pushOptIn()
        phone.settle()
        XCTAssertEqual(phone.transport.paths, ["push/register", "push/unregister"])
        phone.transport.release()
        phone.settle()
        XCTAssertEqual(phone.transport.paths, ["push/register", "push/unregister", "push/register"])
        XCTAssertEqual(engine.status, .registered)
    }

    func testTheCallsWorkBeforeConfigureAndReachTheDiskAtOnce() {
        let phone = Phone()
        let engine = Engine(analytics: FakeAnalytics(), transport: phone.transport, system: phone.system, files: phone.files,
                            delay: phone.timers.delay)
        engine.pushOptOut()
        engine.setConsent(false)
        eventually { engine.isQuiet }
        XCTAssertTrue(phone.has(Files.optedOut))
        XCTAssertEqual(phone.text(Files.consent), "false")
        XCTAssertEqual(engine.status, .notConfigured)
        engine.pushOptIn()
        engine.setConsent(nil)
        eventually { engine.isQuiet }
        XCTAssertFalse(phone.has(Files.optedOut))
        XCTAssertFalse(phone.has(Files.consent))
        XCTAssertEqual(phone.transport.paths, [])
    }

    /// `registered` is written before a register leaves, so an opt-out made where this library could not see it is still
    /// sent: here one of a launch in which push was not configured.
    func testAnOptOutTheLibraryDidNotSeeIsStillSent() {
        let phone = Phone()
        phone.launch()
        XCTAssertTrue(phone.has(Files.registered))
        let engine = phone.launch(analyticsOptedOut: true)
        XCTAssertEqual(phone.transport.paths, ["push/register", "push/unregister"])
        XCTAssertEqual(engine.status, .analyticsOptedOut)
        XCTAssertFalse(phone.has(Files.registered))
        phone.launch(analyticsOptedOut: true)
        XCTAssertEqual(phone.transport.paths.count, 2, "a settled opt-out sends nothing more")
    }

    func testAnOptOutDuringAResetUnregistersBothInstalls() {
        let phone = Phone()
        let engine = phone.launch()
        let old = phone.install
        phone.transport.then(.code(409))
        let new = phone.analytics.reset()
        phone.settle()
        XCTAssertTrue(phone.text(Files.previous)?.contains(old) ?? false)
        engine.pushOptOut()
        phone.settle()
        phone.timers.fireAll()
        phone.settle()
        XCTAssertEqual(phone.transport.paths, ["push/register", "push/register", "push/unregister", "push/unregister"])
        XCTAssertEqual(phone.transport.unregisters.map(\.install), [old, new], "the older install first")
        XCTAssertFalse(phone.has(Files.previous))
        XCTAssertFalse(phone.has(Files.registered))
        XCTAssertFalse(phone.has(Files.outbox))
    }

    /// Analytics lost its id file: the new install is found against `registered`, and the old one waits in
    /// `previous_install` with the same rules.
    func testAChangeOfInstallNobodyToldIsFound() {
        let phone = Phone()
        phone.launch()
        let old = phone.install
        phone.install = UUID().uuidString.lowercased()
        phone.transport.then(.code(409))
        phone.launch()
        XCTAssertTrue(phone.text(Files.previous)?.contains(old) ?? false)
        phone.analytics.optOut()
        phone.settle()
        phone.timers.fireAll()
        phone.settle()
        XCTAssertEqual(phone.transport.unregisters.map(\.install), [old, phone.install])
    }

    // MARK: - Answers

    func testAnAnsweredUnregisterIsDeleted() {
        for code in [200, 202, 204, 409, 400, 413, 422, 418] {
            let phone = optedOut(.code(code))
            XCTAssertFalse(phone.has(Files.outbox), "\(code)")
            XCTAssertFalse(phone.has(Files.registered), "\(code)")
            XCTAssertEqual(phone.timers.asked.value, [], "\(code)")
            let engine = phone.launch()
            XCTAssertEqual(phone.transport.paths, ["push/register", "push/unregister"], "\(code)")
            XCTAssertEqual(engine.status, .pushOptedOut)
        }
    }

    func testAnUnknownKeyWaitsForTheNextProcessAndEndsAfterN() {
        let phone = optedOut(.code(404))
        phone.foreground()
        XCTAssertEqual(phone.transport.unregisters.count, 1, "not again in this process")
        XCTAssertTrue(phone.has(Files.outbox))
        XCTAssertEqual(phone.timers.asked.value, [])
        for process in 2...Engine.notFoundProcesses {
            phone.transport.then(.code(404))
            phone.launch(configure: process.isMultiple(of: 2))
            XCTAssertEqual(phone.transport.unregisters.count, process)
        }
        XCTAssertFalse(phone.has(Files.outbox), "deleted after N processes answered 404")
        XCTAssertFalse(phone.has(Files.registered))
        phone.launch()
        XCTAssertEqual(phone.transport.unregisters.count, Engine.notFoundProcesses)
        XCTAssertEqual(Engine.notFoundProcesses, 30)
    }

    func testRetryAfterOrTheBackoffOnAnUnregister() {
        for code in [429, 503] {
            let phone = optedOut(.code(code, retryAfter: 7))
            XCTAssertEqual(phone.timers.waiting, [7], "\(code)")
            phone.transport.then(.code(code))
            phone.timers.fire(7)
            phone.settle()
            XCTAssertEqual(phone.timers.waiting, [1])
            phone.timers.fire(1)
            phone.settle()
            XCTAssertEqual(phone.transport.unregisters.count, 3)
            XCTAssertFalse(phone.has(Files.outbox))
        }
    }

    func testNoAnswerKeepsItAndTheNextProcessSendsItAgain() {
        let phone = optedOut(.code(nil))
        XCTAssertEqual(phone.timers.waiting, [1])
        XCTAssertTrue(phone.has(Files.outbox))
        phone.transport.then(.code(500))
        phone.timers.fire(1)
        phone.settle()
        XCTAssertEqual(phone.transport.unregisters.count, 2)
        XCTAssertEqual(phone.timers.waiting, [2])
        phone.launch(configure: false)
        XCTAssertEqual(phone.transport.unregisters.count, 3)
        XCTAssertFalse(phone.has(Files.outbox))
    }

    func testAnOfflineUnregisterSurvivesAKill() throws {
        let phone = optedOut(.code(nil))
        let stored = try XCTUnwrap(phone.text(Files.outbox))
        for part in [phone.install, appKey, "example.test"] { XCTAssertTrue(stored.contains(part), part) }
        XCTAssertFalse(stored.contains(deviceTokenHex))
        // A new process over the same folder, in which analytics is not even configured.
        let engine = phone.launch(configure: false, token: nil)
        let last = try XCTUnwrap(phone.transport.calls.value.last)
        XCTAssertEqual(last.url.absoluteString, "https://example.test/api/sdk/push/unregister")
        XCTAssertEqual(last.body, Data(#"{"k":"\#(appKey)","v":1,"install_id":"\#(phone.install)"}"#.utf8))
        XCTAssertEqual(phone.transport.unregisters.count, 2)
        XCTAssertFalse(phone.has(Files.outbox))
        XCTAssertEqual(engine.status, .pushOptedOut)
    }

    func testNoStoredEntryRetriesForever() {
        let phone = optedOut(.code(nil))
        for _ in 2...Engine.sentProcesses {
            phone.transport.then(.code(nil))
            phone.launch(configure: false, token: nil)
        }
        XCTAssertEqual(phone.transport.unregisters.count, Engine.sentProcesses)
        XCTAssertTrue(phone.has(Files.outbox))
        phone.launch(configure: false, token: nil)
        XCTAssertEqual(phone.transport.unregisters.count, Engine.sentProcesses, "dropped, unsent")
        XCTAssertFalse(phone.has(Files.outbox))
        XCTAssertFalse(phone.has(Files.registered))
    }

    // MARK: - Delivery

    /// An unregister of one install and the register of another in the same pass: the unregister first, alone.
    func testUnregistersGoFirstOneAtATime() {
        let phone = optedOut(.code(nil))
        let old = phone.install
        phone.install = UUID().uuidString.lowercased()
        phone.transport.held.value = true
        phone.launch { $0.pushOptIn() }
        XCTAssertEqual(phone.transport.paths, ["push/register", "push/unregister", "push/unregister"])
        XCTAssertEqual(phone.transport.unregisters.last?.install, old)
        phone.transport.release()
        phone.settle()
        XCTAssertEqual(phone.transport.paths.suffix(2), ["push/unregister", "push/register"])
        XCTAssertEqual(phone.transport.registers.last?.install, phone.install)
        phone.transport.release()
        phone.settle()
        XCTAssertEqual(phone.engine?.status, .registered)
        XCTAssertFalse(phone.has(Files.previous))
        XCTAssertFalse(phone.has(Files.outbox))
    }

    func testLeavingTheScreenWaitsForTheRequestUnderWay() {
        let phone = Phone()
        phone.transport.held.value = true
        phone.launch()
        let finished = Shared(false)
        phone.system.background.value?({ finished.value = true })
        phone.settle()
        XCTAssertFalse(finished.value)
        phone.transport.release()
        phone.settle()
        XCTAssertTrue(finished.value)
        let again = Shared(false)
        phone.system.background.value?({ again.value = true })
        phone.settle()
        XCTAssertTrue(again.value, "nothing under way: at once")
    }

    // MARK: - Files

    func testTheAddressIsNeverWritten() {
        let phone = Phone(FakeTransport(.code(409)))
        let engine = phone.launch()
        engine.setConsent(true)
        phone.analytics.reset()
        phone.settle()
        engine.pushOptOut()
        phone.settle()
        XCTAssertFalse(phone.everything.isEmpty)
        XCTAssertFalse(phone.everything.contains(deviceTokenHex))
    }

    func testALeftoverFileIsDeletedWhenTheFolderOpens() throws {
        let phone = Phone()
        try FileManager.default.createDirectory(at: phone.folder, withIntermediateDirectories: true)
        try Data("half".utf8).write(to: phone.folder.appendingPathComponent(".dat.nosync1234.outbox"))
        phone.launch()
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: phone.folder.path), [Files.registered])
    }

    func testALockedFolderSendsNothingUntilItCanBeRead() {
        let phone = Phone()
        phone.launch()
        phone.hide(true)
        let engine = phone.launch()
        XCTAssertEqual(phone.transport.registers.count, 1)
        XCTAssertEqual(engine.status, .waitingForAnalytics)
        phone.hide(false)
        phone.foreground()
        XCTAssertEqual(phone.transport.registers.count, 2)
        XCTAssertEqual(engine.status, .registered)
    }
}
