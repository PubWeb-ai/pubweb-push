import Foundation

/// An unregister waiting in `outbox` for an answer that removes it.
struct Unregister: Equatable, Sendable {
    var target: Target
    /// Processes in which it was sent.
    var tries = 0
    /// Processes in which it was answered 404.
    var notFound = 0
}

/// A counted tap of a PubWeb push waiting in `outbox` for an answer that removes it (`CONTRACT.md`, Wire, Answers). It
/// carries the install it was made under, with that install's key and endpoint, so it leaves in any later process.
struct Open: Equatable, Sendable {
    var target: Target
    /// `pw.c`, `pw.d` and `pw.t` of the push, unchanged.
    var campaign: String
    var delivery: String
    var signature: String
    /// The phone's clock at the tap, in seconds since 1970. An open older than a week is deleted unsent.
    var at: TimeInterval
}

/// The library's folder, next to analytics' own, which it never touches. The address is never written here.
struct Files: Sendable {
    static let optedOut = "push_opted_out"
    static let consent = "consent"
    static let outbox = "outbox"
    static let registered = "registered"
    static let previous = "previous_install"
    /// All it keeps there. Any other file is deleted when the folder opens: a new one must be added here.
    private static let names: Set = [optedOut, consent, outbox, registered, previous]

    let root: URL
    /// Writes one whole file. The tests stand a full disk in for it.
    var writeData: @Sendable (Data, URL, Data.WritingOptions) throws -> Void = { try $0.write(to: $1, options: $2) }

    static func production() -> Files {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        return Files(root: base.appendingPathComponent("\(Bundle.main.bundleIdentifier ?? "app").pubweb-push", isDirectory: true))
    }

    /// What the folder holds. A missing folder holds nothing. Throws while it cannot be read (the phone is still locked
    /// after a reboot).
    struct Found: Equatable {
        var optedOut = false
        var consent: Bool?
        var outbox: [Unregister] = []
        var opens: [Open] = []
        var registered: Target?
        var previous: [Target] = []
    }

    func read() throws -> Found {
        guard FileManager.default.fileExists(atPath: root.path) else { return Found() }
        // A process that died in the middle of an atomic write left its temporary file.
        for name in try FileManager.default.contentsOfDirectory(atPath: root.path) where !Self.names.contains(name) {
            remove(name)
        }
        let decoder = JSONDecoder()
        var found = Found()
        found.optedOut = FileManager.default.fileExists(atPath: url(Self.optedOut).path)
        if let text = try data(Self.consent).map({ String(decoding: $0, as: UTF8.self) }) {
            found.consent = text == "true" ? true : text == "false" ? false : nil
        }
        // A file that cannot be decoded is as good as none: the next write replaces it.
        let entries = try data(Self.outbox).flatMap { try? decoder.decode([Entry].self, from: $0) } ?? []
        found.outbox = entries.compactMap(\.unregister)
        found.opens = entries.compactMap(\.open)
        found.registered = try data(Self.registered).flatMap { try? decoder.decode(Target.self, from: $0) }
        found.previous = try data(Self.previous).flatMap { try? decoder.decode([Target].self, from: $0) } ?? []
        return found
    }

    /// Replaces the file whole. Readable from the first unlock on, whatever the app's own default is.
    func write(_ name: String, _ data: Data) throws {
        try makeFolder()
        try writeData(data, url(name), [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    func write<Value: Encodable>(_ name: String, json value: Value) throws {
        try write(name, JSONEncoder().encode(value))
    }

    /// The unregisters and the opens in one file, the unregisters first, each kind oldest first.
    func write(outbox: [Unregister], opens: [Open] = []) throws {
        try write(Self.outbox, json: outbox.map(Entry.init) + opens.map(Entry.init))
    }

    /// An empty file that says something by being there. With no protection, so that it can be made before the first
    /// unlock.
    func mark(_ name: String) throws {
        try makeFolder()
        try Data().write(to: url(name), options: .noFileProtection)
    }

    @discardableResult
    func remove(_ name: String) -> Bool {
        do {
            try FileManager.default.removeItem(at: url(name))
            return true
        } catch CocoaError.fileNoSuchFile {
            return true
        } catch {
            return false
        }
    }

    func exists(_ name: String) -> Bool { FileManager.default.fileExists(atPath: url(name).path) }

    private func url(_ name: String) -> URL { root.appendingPathComponent(name) }

    /// nil when there is no such file. Throws when there is one and it cannot be read.
    private func data(_ name: String) throws -> Data? {
        do {
            return try Data(contentsOf: url(name))
        } catch CocoaError.fileReadNoSuchFile {
            return nil
        }
    }

    /// Made at the first write, so a launch with nothing to keep writes nothing. Not in backups: a backup restored on
    /// another phone must not bring this phone's installs.
    private func makeFolder() throws {
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        var folder = root
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try folder.setResourceValues(values)
    }

    /// One line of `outbox`: an `unregister`, or an `open` with the push's `c`, `d` and `t` and the time of the tap. An
    /// open writes `tries` and `not_found` as 0, which it never uses.
    private struct Entry: Codable {
        var type: String
        var install: String
        var key: String
        var endpoint: URL
        var tries: Int
        var notFound: Int
        var campaign: String?
        var delivery: String?
        var signature: String?
        var at: Double?

        enum CodingKeys: String, CodingKey {
            case type
            case install = "install_id"
            case key = "k"
            case endpoint
            case tries
            case notFound = "not_found"
            case campaign = "c"
            case delivery = "d"
            case signature = "t"
            case at
        }

        init(_ entry: Unregister) {
            type = "unregister"
            install = entry.target.install
            key = entry.target.key
            endpoint = entry.target.endpoint
            tries = entry.tries
            notFound = entry.notFound
        }

        init(_ open: Open) {
            type = "open"
            install = open.target.install
            key = open.target.key
            endpoint = open.target.endpoint
            tries = 0
            notFound = 0
            campaign = open.campaign
            delivery = open.delivery
            signature = open.signature
            at = open.at
        }

        var open: Open? {
            guard type == "open", let campaign, let delivery, let signature, let at else { return nil }
            return Open(
                target: Target(install: install, key: key, endpoint: endpoint),
                campaign: campaign, delivery: delivery, signature: signature, at: at
            )
        }

        var unregister: Unregister? {
            guard type == "unregister" else { return nil }
            return Unregister(target: Target(install: install, key: key, endpoint: endpoint), tries: tries, notFound: notFound)
        }
    }
}
