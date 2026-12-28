import XCTest
@testable import PubWebPush

/// For how long a test waits for what must happen. Only to end one that hangs: a busy Mac takes many seconds.
let limit: TimeInterval = 20

let appKey = "0123456789abcdef0123456789abcdef"
let batch = URL(string: "https://example.test/api/sdk/batch")!
/// An APNs token: 32 bytes, 64 lowercase hex characters.
let deviceToken = Data((0..<32).map { UInt8(($0 * 37 + 11) % 256) })
let deviceTokenHex = Wire.hex(deviceToken)

/// A value the tests and the engine's queue both touch.
final class Shared<Value>: @unchecked Sendable {
    private let lock = NSLock()
    private var stored: Value
    init(_ value: Value) { stored = value }
    var value: Value {
        get { lock.withLock { stored } }
        set { lock.withLock { stored = newValue } }
    }
    @discardableResult
    func change<Result>(_ body: (inout Value) -> Result) -> Result { lock.withLock { body(&stored) } }
}

extension Reply {
    static func code(_ status: Int?, retryAfter: TimeInterval? = nil) -> Reply { Reply(status: status, retryAfter: retryAfter) }
}

/// PubWeb Analytics as the push library sees it through `PushBridge`. The helpers do what the real library does to the
/// values and the hooks.
final class FakeAnalytics: Analytics, @unchecked Sendable {
    struct State {
        var level = 1
        var installId: String?
        var optedOut = false
        var key: String?
        var endpoint = batch
        var started = false
        var cameToScreen = false
        var envelope: Envelope?
    }

    struct Opened: Equatable {
        var campaign: String
        var delivery: String
    }

    let state = Shared(State())
    let flushes = Shared(0)
    /// The `notification_open` events the library asked analytics to record, with the push's campaign and delivery.
    let opened = Shared<[Opened]>([])
    private let hooks = Shared<(
        optOut: (@Sendable (Bool) -> Void)?, install: (@Sendable (String?, String?) -> Void)?, state: (@Sendable () -> Void)?
    )>((nil, nil, nil))

    init(level: Int = 1) { state.change { $0.level = level } }

    var level: Int { state.value.level }
    var installId: String? { state.value.installId }
    var isOptedOut: Bool { state.value.optedOut }
    var key: String? { state.value.key }
    var endpoint: URL { state.value.endpoint }
    var isConfigured: Bool { state.value.key != nil }
    var isStarted: Bool { state.value.started }
    var cameToScreen: Bool { state.value.cameToScreen }
    var envelope: Envelope? { state.value.envelope }
    var isWatched: Bool { hooks.value.state != nil }

    func flush() { flushes.change { $0 += 1 } }

    func notificationOpened(campaign: String, delivery: String) {
        opened.change { $0.append(Opened(campaign: campaign, delivery: delivery)) }
        onOpened.value?(campaign, delivery)
    }

    /// Also told of each `notification_open`, as the bridge would be (the wire recording hands it to analytics' engine).
    let onOpened = Shared<(@Sendable (String, String) -> Void)?>(nil)

    func watch(
        optOut: @escaping @Sendable (Bool) -> Void,
        install: @escaping @Sendable (String?, String?) -> Void,
        state: @escaping @Sendable () -> Void
    ) {
        hooks.value = (optOut, install, state)
    }

    func configure(endpoint: URL = batch, optedOut: Bool = false) {
        state.change {
            $0.key = appKey
            $0.endpoint = endpoint
            $0.optedOut = optedOut
        }
        if optedOut { hooks.value.optOut?(true) }
        hooks.value.state?()
    }

    /// `start()`: the install id read from its file (or minted), and the app on screen unless iOS started the process.
    func start(install: String, onScreen: Bool = true) {
        let first = state.change { state -> Bool in
            defer {
                state.installId = install
                state.started = true
                state.cameToScreen = state.cameToScreen || onScreen
                state.envelope = .phone
            }
            return state.installId == nil
        }
        if first { hooks.value.install?(nil, install) }
        hooks.value.state?()
    }

    func comeToScreen() {
        state.change { $0.cameToScreen = true }
        hooks.value.state?()
    }

    /// The hook runs on the caller's thread before the call returns, as analytics does.
    func optOut() {
        state.change {
            $0.optedOut = true
            $0.started = false
        }
        hooks.value.optOut?(true)
        hooks.value.state?()
    }

    func optIn() {
        state.change { $0.optedOut = false }
        hooks.value.optOut?(false)
    }

    @discardableResult
    func reset() -> String {
        let new = UUID().uuidString.lowercased()
        tell(renew(new), new)
        return new
    }

    /// The first half of a `reset()`: the new id is readable before the hook has run, as in analytics' own step. Returns
    /// the id before.
    func renew(_ new: String) -> String? {
        state.change { state -> String? in
            defer { state.installId = new }
            return state.installId
        }
    }

    /// The second half: the hooks.
    func tell(_ old: String?, _ new: String) {
        hooks.value.install?(old, new)
        hooks.value.state?()
    }
}

extension Envelope {
    static let phone = Envelope(
        appVersion: "3.4.1", osVersion: "18.2", locale: "pt-BR", timezone: "America/Sao_Paulo", deviceType: "phone"
    )
}

/// Answers with `script`, then with 202. Keeps what it was given.
final class FakeTransport: Transport, @unchecked Sendable {
    struct Call {
        var url: URL
        var body: Data
        /// When the test had already closed the gate (an opt-out had returned).
        var afterGate: Bool
        var path: String { url.pathComponents.suffix(2).joined(separator: "/") }
        var json: [String: Any] { (try? JSONSerialization.jsonObject(with: body)) as? [String: Any] ?? [:] }
        var install: String? { json["install_id"] as? String }
    }

    let calls = Shared<[Call]>([])
    let script: Shared<[Reply]>
    /// While true, requests wait for `release()`.
    let held = Shared(false)
    let gate = Shared(false)
    let cancels = Shared(0)
    /// Answers on their way to the engine.
    let outstanding = Count()
    private let parked = Shared<[@Sendable () -> Void]>([])

    init(_ replies: Reply...) { script = Shared(replies) }
    init(_ replies: [Reply]) { script = Shared(replies) }

    func send(_ body: Data, to endpoint: URL, done: @escaping @Sendable (Reply) -> Void) -> @Sendable () -> Void {
        calls.change { $0.append(Call(url: endpoint, body: body, afterGate: gate.value)) }
        let reply = script.change { $0.isEmpty ? Reply(status: 202) : $0.removeFirst() }
        let open = Shared(true)
        let answer: @Sendable (Reply) -> Void = { if open.change({ was in defer { was = false }; return was }) { done($0) } }
        if held.value {
            parked.change { $0.append { answer(reply) } }
        } else {
            outstanding.add(1)
            DispatchQueue.global().async {
                answer(reply)
                self.outstanding.add(-1)
            }
        }
        // A cut request is answered at once with no answer.
        return {
            self.cancels.change { $0 += 1 }
            answer(Reply())
        }
    }

    func release() {
        held.value = false
        parked.change { waiting in defer { waiting = [] }; return waiting }.forEach { $0() }
    }

    func then(_ replies: Reply...) { script.change { $0 += replies } }

    var paths: [String] { calls.value.map(\.path) }
    var registers: [Call] { calls.value.filter { $0.path == Wire.register } }
    var unregisters: [Call] { calls.value.filter { $0.path == Wire.unregister } }
}

/// The phone, without UIKit: what the permission is, what the profile says, and the app coming and going.
final class FakeSystem: System, @unchecked Sendable {
    let permission = Shared(Permission.authorized)
    /// What the person answers to the system question.
    let answer = Shared(Permission.authorized)
    /// One entry per question shown: whether it asked for provisional authorization.
    let questions = Shared<[Bool]>([])
    let aps = Shared<String?>(nil)
    /// The URL schemes the app declares.
    let schemes = Shared<Set<String>>([])
    let lines = Shared<[String]>([])
    let foreground = Shared<(@Sendable () -> Void)?>(nil)
    let background = Shared<(@Sendable (@escaping @Sendable () -> Void) -> Void)?>(nil)

    func readPermission(_ done: @escaping @Sendable (Permission) -> Void) { done(permission.value) }

    func requestPermission(provisional: Bool, _ done: @escaping @Sendable (Permission) -> Void) {
        questions.change { $0.append(provisional) }
        permission.value = answer.value
        done(permission.value)
    }

    func apsEnvironment() -> String? { aps.value }

    func declaredSchemes() -> Set<String> { schemes.value }

    func follow(
        foreground: @escaping @Sendable () -> Void,
        background: @escaping @Sendable (_ finished: @escaping @Sendable () -> Void) -> Void
    ) {
        self.foreground.value = foreground
        self.background.value = background
    }

    func log(_ line: String) { lines.change { $0.append(line) } }

    func comeBack() { foreground.value?() }
}

/// Timers that only run when the test says so.
final class FakeTimers: Sendable {
    private let pending = Shared<[(TimeInterval, @Sendable () -> Void)]>([])
    let asked = Shared<[TimeInterval]>([])

    var delay: Delay {
        { seconds, body in
            self.asked.change { $0.append(seconds) }
            self.pending.change { $0.append((seconds, body)) }
        }
    }

    var waiting: [TimeInterval] { pending.value.map(\.0) }

    func fire(_ seconds: TimeInterval) {
        let due = pending.change { all -> [@Sendable () -> Void] in
            defer { all.removeAll { $0.0 == seconds } }
            return all.filter { $0.0 == seconds }.map(\.1)
        }
        XCTAssertFalse(due.isEmpty, "no timer of \(seconds) s")
        due.forEach { $0() }
    }

    /// Fires whatever waits, as the time passing would.
    func fireAll() {
        let due = pending.change { all in defer { all = [] }; return all.map(\.1) }
        due.forEach { $0() }
    }
}

/// One phone: the folder, the analytics install, the network, the timers and the system stay while launches come and go.
final class Phone {
    let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    let transport: FakeTransport
    let timers = FakeTimers()
    let system = FakeSystem()
    /// The install id in analytics' own file.
    var install = UUID().uuidString.lowercased()
    /// The phone's clock, in seconds since 1970. A test moves it.
    let now = Shared(Date().timeIntervalSince1970)
    private(set) var engine: Engine?
    private(set) var analytics = FakeAnalytics()

    init(_ transport: FakeTransport = FakeTransport()) { self.transport = transport }

    deinit {
        hide(false)
        try? FileManager.default.removeItem(at: folder)
    }

    /// The files that cannot be written, as on a full disk: deleting one still works.
    let fullDisk = Shared<Set<String>>([])

    var files: Files {
        let full = fullDisk
        return Files(root: folder) { data, url, options in
            if full.value.contains(url.lastPathComponent) { throw CocoaError(.fileWriteOutOfSpace) }
            try data.write(to: url, options: options)
        }
    }

    /// A new process: the engine before it is simply forgotten, as in a kill. By default the app comes to the screen
    /// with analytics configured and started, and passes its token.
    @discardableResult
    func launch(
        configure analyticsConfigured: Bool = true, start: Bool = true, onScreen: Bool = true, token: Data? = deviceToken,
        options: PubWebPush.Options = .init(), level: Int = 1, endpoint: URL = batch, analyticsOptedOut: Bool = false,
        before: (Engine) -> Void = { _ in }
    ) -> Engine {
        let analytics = FakeAnalytics(level: level)
        let now = now
        let engine = Engine(
            analytics: analytics, transport: transport, system: system, files: files, delay: timers.delay, clock: { now.value }
        )
        self.analytics = analytics
        self.engine = engine
        before(engine)
        engine.configure(options)
        settle()
        if analyticsConfigured { analytics.configure(endpoint: endpoint, optedOut: analyticsOptedOut) }
        if analyticsConfigured, start, !analyticsOptedOut { analytics.start(install: install, onScreen: onScreen) }
        if let token { engine.setPushToken(token) }
        settle()
        return engine
    }

    /// Waits until the engine has nothing left to do and no answer is on its way (the timers aside).
    func settle(file: StaticString = #filePath, line: UInt = #line) {
        guard let engine else { return }
        eventually(file: file, line: line) { engine.isQuiet && transport.outstanding.value == 0 }
    }

    func foreground() {
        system.comeBack()
        settle()
    }

    /// Nothing in the folder can be seen, read, written or deleted.
    func hide(_ hidden: Bool) {
        try? FileManager.default.setAttributes([.posixPermissions: hidden ? 0 : 0o755], ofItemAtPath: folder.path)
    }

    func has(_ name: String) -> Bool { FileManager.default.fileExists(atPath: folder.appendingPathComponent(name).path) }

    func text(_ name: String) -> String? { try? String(contentsOf: folder.appendingPathComponent(name), encoding: .utf8) }

    /// Every file the library wrote, as text.
    var everything: String {
        let names = (try? FileManager.default.contentsOfDirectory(atPath: folder.path)) ?? []
        return names.sorted().compactMap(text).joined(separator: "\n")
    }
}

func eventually(file: StaticString = #filePath, line: UInt = #line, _ condition: () -> Bool) {
    let end = Date().addingTimeInterval(limit)
    while !condition() {
        guard Date() < end else { return XCTFail("never happened", file: file, line: line) }
        Thread.sleep(forTimeInterval: 0.002)
    }
}

func json(_ data: Data) -> [String: Any] { (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] ?? [:] }
