import XCTest
@testable import PubWebPush

final class PrivacyManifestTests: XCTestCase {
    /// Each type has something in a request behind it, and the code calls no API that Apple asks to justify.
    func testThePrivacyManifestDeclaresWhatTheCodeDoes() throws {
        let bundle = try XCTUnwrap(Bundle(url: Bundle(for: PrivacyManifestTests.self).bundleURL.deletingLastPathComponent()
                .appendingPathComponent("PubWebPush_PubWebPush.bundle")))
        let file = try XCTUnwrap(bundle.url(forResource: "PrivacyInfo", withExtension: "xcprivacy"))
        let plist = try XCTUnwrap(PropertyListSerialization.propertyList(from: Data(contentsOf: file), format: nil) as? [String: Any])
        XCTAssertEqual(plist["NSPrivacyTracking"] as? Bool, false)
        XCTAssertEqual((plist["NSPrivacyTrackingDomains"] as? [Any])?.count, 0)
        XCTAssertEqual((plist["NSPrivacyAccessedAPITypes"] as? [Any])?.count, 0)
        let types = (plist["NSPrivacyCollectedDataTypes"] as? [[String: Any]])?.compactMap { $0["NSPrivacyCollectedDataType"] as? String }
        XCTAssertEqual(types?.map { $0.replacingOccurrences(of: "NSPrivacyCollectedDataType", with: "") }, [
            "DeviceID", // push/register: address and install_id
            "ProductInteraction", // push/interaction: a tap
            "CoarseLocation", // the address the register comes from
        ])

        let sources = URL(fileURLWithPath: #filePath).deletingLastPathComponent().appendingPathComponent("../../Sources/PubWebPush")
        let files = try FileManager.default.contentsOfDirectory(at: sources, includingPropertiesForKeys: nil)
            .filter { $0.pathExtension == "swift" }
        XCTAssertFalse(files.isEmpty)
        for file in files {
            let code = try String(contentsOf: file, encoding: .utf8)
            for name in ["UserDefaults", "systemUptime", "mach_absolute_time", "attributesOf", "creationDate", "modificationDate",
                         "ModificationDate", "volumeAvailable", "volumeTotal", "stat(", "getattrlist", "activeInputModes",
                         "ASIdentifierManager", "identifierForVendor", "ATTrackingManager", "CLLocation"] {
                XCTAssertFalse(code.contains(name), "\(name) in \(file.lastPathComponent)")
            }
        }
    }
}
