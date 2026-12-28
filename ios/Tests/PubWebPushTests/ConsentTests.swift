import XCTest
@testable import PubWebPush

/// The marketing consent on disk: a withdrawal that cannot be written never comes back as a grant.
final class ConsentTests: XCTestCase {
    func testAWithdrawalThatCannotBeWrittenDeletesTheOldGrant() throws {
        let phone = Phone()
        let engine = phone.launch()
        engine.setConsent(true)
        phone.settle()
        XCTAssertEqual(phone.text(Files.consent), "true")

        phone.fullDisk.value = [Files.consent]
        engine.setConsent(false)
        phone.settle()
        XCTAssertFalse(phone.has(Files.consent), "the old true is deleted: the fallback is not asked")
        XCTAssertTrue(phone.timers.waiting.contains(1), "and the write is tried again")

        // Killed before the disk had room: the next launch reads no consent, never the old true.
        let before = phone.transport.registers.count
        phone.launch()
        XCTAssertEqual(phone.transport.registers.count, before + 1)
        let last = try XCTUnwrap(phone.transport.registers.last)
        XCTAssertTrue(last.json["marketing_consent"] is NSNull, "not asked, never granted")
    }

    func testAFailedWriteIsTriedAgainUntilTheLatestValueIsStored() throws {
        let phone = Phone()
        let engine = phone.launch()
        phone.fullDisk.value = [Files.consent]
        engine.setConsent(true)
        engine.setConsent(false)
        phone.settle()
        XCTAssertFalse(phone.has(Files.consent))
        XCTAssertEqual(phone.timers.waiting.filter { $0 == 1 }.count, 1, "one chain of tries")

        phone.timers.fire(1)
        phone.settle()
        XCTAssertEqual(phone.timers.waiting.filter { $0 == 1 }.count, 1, "still full: tried again")

        phone.fullDisk.value = []
        phone.timers.fire(1)
        phone.settle()
        XCTAssertEqual(phone.text(Files.consent), "false", "the latest value, never the true before it")
        XCTAssertFalse(phone.timers.waiting.contains(1), "stored: no more tries")

        phone.launch()
        let last = try XCTUnwrap(phone.transport.registers.last)
        XCTAssertEqual(last.json["marketing_consent"] as? Bool, false)
    }

    func testAResetThatCannotDeleteTheConsentTriesAgain() throws {
        let phone = Phone()
        let engine = phone.launch()
        engine.setConsent(true)
        phone.settle()

        // Nothing in the folder can be written or deleted while the reset comes.
        phone.hide(true)
        phone.install = phone.analytics.reset()
        phone.settle()
        XCTAssertTrue(phone.timers.waiting.contains(1))

        phone.hide(false)
        phone.timers.fire(1)
        phone.settle()
        XCTAssertFalse(phone.has(Files.consent), "reset() deleted it once the folder could be written")

        phone.launch()
        let last = try XCTUnwrap(phone.transport.registers.last)
        XCTAssertEqual(last.install, phone.install)
        XCTAssertTrue(last.json["marketing_consent"] is NSNull, "the new install has no consent")
    }
}
