import Foundation

/// Runs a block later, on any thread.
typealias Delay = @Sendable (TimeInterval, @escaping @Sendable () -> Void) -> Void

/// The phone's clock, in seconds since 1970.
typealias Now = @Sendable () -> TimeInterval

/// Everything the library knows and does, on one serial queue: a public call takes its arguments and returns. That
/// queue, not the compiler, keeps the variables to one thread, hence `@unchecked`. The few under `lock` are what the
/// last check before a register reads, and what cuts the register under way.
final class Engine: @unchecked Sendable {
    /// An unregister answered 404 is sent in at most this many processes (`N` in `CONTRACT.md`).
    static let notFoundProcesses = 30
    /// Any unregister is sent in at most this many processes, whatever the answers: no stored entry retries forever.
    static let sentProcesses = 100
    /// `previous_install` keeps at most this many installs, the oldest dropped first.
    static let previousCap = 10
    /// After the answer to its first unregister, the second one that a cut register owes waits this long, unless the
    /// process ends first (`CONTRACT.md`, Opt-out, A cut register).
    static let cutRegisterDelay: TimeInterval = 60
    /// An open the phone could not deliver is deleted unsent after this long (`CONTRACT.md`, Answers): a week.
    static let openLifetime: TimeInterval = 7 * 24 * 3600
    /// What the library remembers of the pushes it counted in this process, so that a second tap on one counts nothing.
    private static let countedCap = 1000
    /// Taps waiting in memory for analytics to start. A person taps one push at a time: more than this is a loop.
    private static let waitingCap = 20
    private static let firstBackoff: TimeInterval = 1
    private static let lastBackoff: TimeInterval = 300
    static let incompatible = "PubWebPush \(PubWebPush.version) needs PubWeb Analytics 0.2.0 or later"

    private let work = DispatchQueue(label: "ai.pubweb.push", qos: .utility)
    /// Blocks given to `work` and not finished yet. Only for the tests, which wait for the queue to be quiet.
    private let busy = Count()
    private let analytics: Analytics
    private let transport: Transport
    private let system: System
    private let files: Files
    private let delay: Delay
    private let clock: Now

    // MARK: Under `lock`

    private let lock = NSLock()
    private var isConfigured = false
    /// The last `pushOptOut()` (true) or `pushOptIn()` (false) of this process: it counts above the file.
    private var choice: Bool?
    /// What `push_opted_out` said when the folder was read.
    private var fileOptedOut = false
    private var cutRegister: (@Sendable () -> Void)?
    private var wasCut = false
    /// The same for the open under way: only `PubWeb.optOut()` cuts it, never `pushOptOut()`.
    private var cutOpen: (@Sendable () -> Void)?
    private var openWasCut = false
    /// The part of `status` that the queue decides.
    private var shown = PubWebPush.Status.waitingForAnalytics

    // MARK: On `work`

    private var configured = false
    private var env = "production"
    /// In memory only, asked for again at every launch.
    private var address: String?
    private var permission: Permission?
    private var consent: Bool?
    /// Set in this process: the file follows it, also when it could only be written later.
    private var consentSet = false
    /// A consent write failed and waits for its next try: one chain of tries, which writes the latest value.
    private var consentRetry = false
    private var loaded = false
    private var outbox: [Unregister] = []
    /// The counted taps waiting for an answer, oldest first. They share `outbox`'s file.
    private var opens: [Open] = []
    /// Taps of this launch that analytics has not started for yet: in memory only, never on disk.
    private var taps: [Tap] = []
    /// The deliveries counted in this process.
    private var counted: Set<String> = []
    private var registered: Target?
    private var previous: [Target] = []
    /// The unregisters already counted as sent in this process, and those answered 404 in it.
    private var tried: Set<Target> = []
    private var parked: Set<Target> = []
    /// Installs whose register an opt-out cut with its outcome unknown: the answer that would delete their unregister
    /// keeps it for one more send. In memory only: a kill leaves the entry in `outbox`, and the next process is late enough.
    private var again: Set<Target> = []
    /// Unregisters kept for that second send, waiting for `cutRegisterDelay`: each with the number of its wait, so that
    /// an older timer never ends a newer wait.
    private var held: [Target: Int] = [:]
    private var holds = 0
    /// The last register posted in this process. nil: the next one is due.
    private var posted: Values?
    private var accepted = false
    private var refused = false
    /// A register answered 404 with this key: none more with it until the next launch.
    private var unknownKey: String?
    /// The install whose first 409 of this process called `PubWeb.flush()`.
    private var flushedFor: String?
    /// The install whose change this queue has applied. Analytics shows a new id a moment before its hook reaches the
    /// queue: a register waits for it, so that the consent of the install before never goes out with the new one.
    private var heardInstall: String?
    private var sending: Sending?
    private var waiting = false
    private var backoff = firstBackoff
    /// Waiting for the request under way, to give the background time back.
    private var idle: [@Sendable () -> Void] = []

    private enum Sending: Equatable {
        case register(Values)
        case unregister(Target)
        case open(Open)
    }

    /// A counted tap, before analytics has said which install it belongs to.
    private struct Tap: Sendable {
        var campaign: String
        var delivery: String
        var signature: String
        var at: TimeInterval
    }

    init(
        analytics: Analytics = LiveAnalytics(),
        transport: Transport = AnalyticsTransport(),
        system: System = DefaultSystem(),
        files: Files = .production(),
        delay: @escaping Delay = { DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + $0, execute: $1) },
        clock: @escaping Now = { Date().timeIntervalSince1970 }
    ) {
        self.analytics = analytics
        self.transport = transport
        self.system = system
        self.files = files
        self.delay = delay
        self.clock = clock
    }

    // MARK: - Calls of the app

    func configure(_ options: PubWebPush.Options) {
        later {
            guard !self.configured else { return }
            self.configured = true
            guard self.compatible else { return self.system.log(Self.incompatible) }
            self.env = switch options.environment {
            case .sandbox: "sandbox"
            case .production: "production"
            case .automatic: ProvisioningProfile.env(self.system.apsEnvironment())
            }
            self.analytics.watch(
                optOut: { self.analyticsOptOut($0) },
                install: { old, new in self.later { self.installChanged(old, new) } },
                state: { self.later { self.moved() } }
            )
            // Read after the hooks are set: a later change comes through them.
            self.heardInstall = self.analytics.installId
            self.system.follow(foreground: { self.noteForeground() }, background: { self.noteBackground(finished: $0) })
            self.lock.withLock { self.isConfigured = true }
            self.readPermission()
            self.moved()
        }
    }

    func setPushToken(_ token: Data) {
        let hex = Wire.hex(token)
        later {
            self.address = hex.isEmpty ? nil : hex
            self.next()
        }
    }

    func requestPermission(provisional: Bool, done: @escaping @Sendable (Bool) -> Void) {
        system.requestPermission(provisional: provisional) { value in
            self.later {
                self.permission = value
                self.next()
                done(value.allows)
            }
        }
    }

    /// No register starts after it returns: the last check before a register and its start are one step under `lock`,
    /// and a register under way is cut here.
    func pushOptOut() {
        lock.withLock {
            choice = true
            cut()
        }
        later {
            self.writeOptOut()
            self.moved()
        }
    }

    func pushOptIn() {
        lock.withLock { choice = false }
        later {
            self.files.remove(Files.optedOut)
            // Only the current install's, not under way, and never one that an analytics opt-out still owes.
            if self.load(), !self.analytics.isOptedOut, let current = self.current(), self.sending != .unregister(current),
               self.outbox.contains(where: { $0.target == current }) {
                self.outbox.removeAll { $0.target == current }
                self.again.remove(current)
                self.held[current] = nil
                self.saveOutbox()
            }
            self.posted = nil
            self.moved()
        }
    }

    func setConsent(_ granted: Bool?) {
        later {
            self.consent = granted
            self.consentSet = true
            self.writeConsent()
            self.next()
        }
    }

    /// From the tap on a notification, on the caller's thread: it reads `pw`, nothing else, and returns the link at once.
    /// Counting the open, posting it and recording it happen later, on the queue.
    @discardableResult
    func notificationOpened(_ userInfo: [AnyHashable: Any]) -> URL? {
        guard let push = Payload.read(userInfo) else { return nil }
        let link = push.url(declaring: system.declaredSchemes())
        if let open = push.counted {
            let tap = Tap(campaign: open.campaign, delivery: open.delivery, signature: open.signature, at: clock())
            later { self.tapped(tap) }
        }
        return link
    }

    var installId: String? { analytics.installId }

    var status: PubWebPush.Status {
        guard compatible else { return .incompatible }
        let (configured, pushOut, shown) = lock.withLock { (isConfigured, choice ?? fileOptedOut, self.shown) }
        guard configured else { return .notConfigured }
        if analytics.isOptedOut { return .analyticsOptedOut }
        return pushOut ? .pushOptedOut : shown
    }

    // MARK: - The app moves

    func noteForeground() {
        later {
            self.readPermission()
            self.moved()
        }
    }

    /// `finished` runs when no request is under way, so the app may be suspended.
    func noteBackground(finished: @escaping @Sendable () -> Void) {
        later {
            if self.sending == nil { finished() } else { self.idle.append(finished) }
        }
    }

    // MARK: - Analytics moves

    /// On the thread of `PubWeb.optOut()` / `optIn()`, before it returns: a register under way is cut at once. Only a
    /// sign that something moved: the queue reads analytics again.
    private func analyticsOptOut(_ optedOut: Bool) {
        if optedOut {
            lock.withLock {
                cut()
                cutOpenRequest()
            }
        }
        later { self.moved() }
    }

    private func installChanged(_ old: String?, _ new: String?) {
        heardInstall = new
        // A `reset()`: the consent was the person's of the install before. The first read of a process has no old one.
        if old != nil {
            consent = nil
            consentSet = true
            writeConsent()
        }
        moved()
    }

    /// Something analytics or the app said may let a request go, or owe an unregister.
    private func moved() {
        _ = load()
        admit()
        heal()
        next()
    }

    // MARK: - On the queue

    private var compatible: Bool { analytics.level >= 1 }

    private var pushOut: Bool { lock.withLock { choice ?? fileOptedOut } }

    /// Under `lock`.
    private func cut() {
        guard let cutRegister else { return }
        wasCut = true
        cutRegister()
    }

    /// Under `lock`.
    private func cutOpenRequest() {
        guard let cutOpen else { return }
        openWasCut = true
        cutOpen()
    }

    private func current() -> Target? {
        guard let install = analytics.installId, let key = analytics.key else { return nil }
        return Target(install: install, key: key, endpoint: analytics.endpoint)
    }

    private func readPermission() {
        system.readPermission { value in
            self.later {
                self.permission = value
                self.next()
            }
        }
    }

    /// While either opt-out is in force, every install a register may have reached gets its unregister, once: the one in
    /// `registered`, written before a register leaves, and those in `previous_install`. So an opt-out this library did not
    /// see (made before `configure`, or while its files were hidden) is still sent.
    private func heal() {
        guard loaded, compatible, analytics.isOptedOut || pushOut else { return }
        // The older installs first.
        let owed = (previous + [registered].compactMap { $0 }).filter { target in !outbox.contains { $0.target == target } }
        guard !owed.isEmpty else { return }
        outbox += owed.map { Unregister(target: $0) }
        saveOutbox()
    }

    /// One request at a time: the unregisters, oldest first, then the register.
    private func next() {
        defer { publish() }
        guard sending == nil else { return }
        guard configured, compatible, loaded, !waiting else { return settled() }
        while let index = outbox.firstIndex(where: { !parked.contains($0.target) && held[$0.target] == nil }) {
            let target = outbox[index].target
            if !tried.contains(target) {
                // No stored entry retries forever.
                if outbox[index].tries >= Self.sentProcesses {
                    drop(target)
                    continue
                }
                outbox[index].tries += 1
                tried.insert(target)
                saveOutbox()
            }
            return sendUnregister(target)
        }
        forgetOldOpens()
        // An open needs analytics not opted out: the opt-out of a person who never agreed to be measured.
        if let open = opens.first, analytics.isConfigured, !analytics.isOptedOut { return sendOpen(open) }
        if let values = wanted() { return sendRegister(values) }
        settled()
    }

    /// What a register would carry now, when every condition of `CONTRACT.md` holds.
    private func due() -> Values? {
        guard configured, compatible, loaded, let address, let permission,
              analytics.isConfigured, analytics.isStarted, analytics.cameToScreen, !analytics.isOptedOut, !pushOut,
              let target = current(), target.install == heardInstall, target.key != unknownKey else { return nil }
        return Values(target: target, address: address, permission: permission, consent: consent, env: env)
    }

    /// Due and not posted yet, and never ahead of an unregister of the same install.
    private func wanted() -> Values? {
        guard let values = due(), values != posted, !outbox.contains(where: { $0.target == values.target }) else { return nil }
        return values
    }

    // MARK: - Opens

    /// A counted tap, once per delivery in this process. It waits in memory for analytics to start in this launch.
    private func tapped(_ tap: Tap) {
        guard !counted.contains(tap.delivery) else { return }
        if counted.count >= Self.countedCap { counted.removeAll() }
        counted.insert(tap.delivery)
        if taps.count >= Self.waitingCap { taps.removeFirst() }
        taps.append(tap)
        // Before `configure` it only waits: `configure` ends in `moved()`.
        if configured { moved() }
    }

    /// What analytics says decides what a waiting tap becomes: dropped when it is opted out, an entry of `outbox` (and an
    /// event of analytics) once it has started with an install, and still waiting otherwise.
    private func admit() {
        guard configured, compatible else { return }
        if analytics.isOptedOut {
            // Measured before the opt-out: the person did not agree to keep it.
            taps = []
            if loaded, !opens.isEmpty {
                opens = []
                saveOutbox()
            }
            return
        }
        guard loaded, !taps.isEmpty, analytics.isStarted, let target = current(), target.install == heardInstall else { return }
        let ready = taps
        taps = []
        for tap in ready {
            analytics.notificationOpened(campaign: tap.campaign, delivery: tap.delivery)
            // The same push tapped again in a later process, while the first is still waiting: one entry.
            guard !opens.contains(where: { $0.delivery == tap.delivery }) else { continue }
            opens.append(Open(target: target, campaign: tap.campaign, delivery: tap.delivery, signature: tap.signature, at: tap.at))
        }
        saveOutbox()
    }

    /// An open the phone could not deliver for a week is not sent any more.
    private func forgetOldOpens() {
        let now = clock()
        let kept = opens.filter { now - $0.at <= Self.openLifetime }
        guard kept.count != opens.count else { return }
        opens = kept
        saveOutbox()
    }

    private func sendOpen(_ open: Open) {
        guard let url = Wire.endpoint(open.target.endpoint, Wire.interaction), let body = Wire.interaction(open) else {
            removeOpen(open)
            return next()
        }
        // The last check and the start of the request are one step, as for a register: after `PubWeb.optOut()` returns, no
        // open starts, and one under way is cut.
        let started = lock.withLock { () -> Bool in
            guard !analytics.isOptedOut else { return false }
            openWasCut = false
            cutOpen = transport.send(body, to: url) { reply in
                self.later { self.settleOpen(open, reply) }
            }
            return true
        }
        guard started else { return next() }
        sending = .open(open)
    }

    private func settleOpen(_ open: Open, _ reply: Reply) {
        sending = nil
        let cut = lock.withLock { () -> Bool in
            cutOpen = nil
            defer { openWasCut = false }
            return openWasCut
        }
        switch reply.status {
        case .some(200..<300):
            backoff = Self.firstBackoff
            removeOpen(open)
        case 429, 503:
            retry(after: reply.retryAfter)
        case .some(400..<500):
            // The same body would be refused again.
            removeOpen(open)
        default:
            // An opt-out cut it: the opens are deleted with it, and nothing waits for them.
            if !cut { backOff() }
        }
        next()
    }

    private func removeOpen(_ open: Open) {
        opens.removeAll { $0.delivery == open.delivery && $0.target == open.target }
        saveOutbox()
    }

    // MARK: - Registers

    private func sendRegister(_ values: Values) {
        // Analytics describes the app when it comes to the screen, and says so.
        guard let envelope = analytics.envelope else { return settled() }
        guard let url = Wire.endpoint(values.target.endpoint, Wire.register), let body = Wire.register(values, envelope) else {
            posted = values
            refused = true
            return next()
        }
        // Before it leaves: a register whose answer a kill or an opt-out cut off still gets its unregister.
        guard remember(values.target) else {
            backOff()
            return next()
        }
        let started = lock.withLock { () -> Bool in
            guard !(choice ?? fileOptedOut), !analytics.isOptedOut else { return false }
            wasCut = false
            cutRegister = transport.send(body, to: url) { reply in
                self.later { self.settleRegister(values, reply) }
            }
            return true
        }
        guard started else { return next() }
        sending = .register(values)
        posted = values
    }

    private func settleRegister(_ values: Values, _ reply: Reply) {
        sending = nil
        let cut = lock.withLock { () -> Bool in
            cutRegister = nil
            defer { wasCut = false }
            return wasCut
        }
        switch reply.status {
        case .some(200..<300):
            accepted = true
            refused = false
            backoff = Self.firstBackoff
            // The address belongs to this install now.
            if previous.contains(where: { $0.install != values.target.install }) {
                previous.removeAll { $0.install != values.target.install }
                savePrevious()
            }
        case 409:
            // PubWeb does not know this install yet: its first batch tells it.
            posted = nil
            if flushedFor != values.target.install {
                flushedFor = values.target.install
                analytics.flush()
            }
            backOff()
        case 404:
            unknownKey = values.target.key
            refused = true
            accepted = false
        case 429, 503:
            posted = nil
            retry(after: reply.retryAfter)
        case .some(400..<500):
            // This body is not sent again: `posted` keeps it.
            refused = true
            accepted = false
        default:
            posted = nil
            // An opt-out cut it: the unregister goes at once.
            if !(cut && reply.status == nil) { backOff() }
        }
        // Cut, and neither taken (2xx) nor refused (4xx): its bytes may still reach PubWeb after the unregister.
        if cut, !(reply.status.map { (200..<500).contains($0) } ?? false) { oweAgain(values.target) }
        next()
    }

    /// The register of `target` that an opt-out cut may be applied after the unregister that follows it: that
    /// unregister goes once more, later. Only while the opt-out that owes it is still in force.
    private func oweAgain(_ target: Target) {
        // The opt-out's own step may not have reached the queue yet.
        heal()
        guard outbox.contains(where: { $0.target == target }) else { return }
        again.insert(target)
    }

    private func sendUnregister(_ target: Target) {
        guard let url = Wire.endpoint(target.endpoint, Wire.unregister), let body = Wire.unregister(target) else {
            drop(target)
            return next()
        }
        sending = .unregister(target)
        _ = transport.send(body, to: url) { reply in
            self.later { self.settleUnregister(target, reply) }
        }
    }

    private func settleUnregister(_ target: Target, _ reply: Reply) {
        sending = nil
        switch reply.status {
        case .some(200..<300):
            backoff = Self.firstBackoff
            answered(target)
        case 409:
            // PubWeb holds nothing for that install.
            answered(target)
        case 404:
            // Not again in this process.
            parked.insert(target)
            if let index = outbox.firstIndex(where: { $0.target == target }) {
                outbox[index].notFound += 1
                if outbox[index].notFound >= Self.notFoundProcesses { drop(target) } else { saveOutbox() }
            }
        case 429, 503:
            retry(after: reply.retryAfter)
        case .some(400..<500):
            // The same body would be refused again.
            drop(target)
        default:
            backOff()
        }
        next()
    }

    /// A 2xx or 409 for the unregister of `target`: it leaves `outbox`, unless a cut register still owes it once more.
    /// Then it stays, and goes again `cutRegisterDelay` later or in the next process, as one more of its sends.
    private func answered(_ target: Target) {
        guard again.remove(target) != nil else { return drop(target) }
        tried.remove(target)
        holds += 1
        let wait = holds
        held[target] = wait
        delay(Self.cutRegisterDelay) {
            self.later {
                guard self.held[target] == wait else { return }
                self.held[target] = nil
                self.next()
            }
        }
    }

    /// The unregister of `target` leaves `outbox`, and with it what says that a register went for that install.
    private func drop(_ target: Target) {
        outbox.removeAll { $0.target == target }
        again.remove(target)
        held[target] = nil
        saveOutbox()
        // What this launch registered for it is undone: the next register for it goes again once it is due.
        if posted?.target == target {
            posted = nil
            accepted = false
        }
        if registered == target {
            registered = nil
            files.remove(Files.registered)
        }
        if previous.contains(target) {
            previous.removeAll { $0 == target }
            savePrevious()
        }
    }

    /// Writes `registered` for `target`. The install it named before, when another, goes to `previous_install` first.
    private func remember(_ target: Target) -> Bool {
        guard registered != target else { return true }
        if let old = registered {
            if !previous.contains(old) { previous = Array((previous + [old]).suffix(Self.previousCap)) }
            guard (try? files.write(Files.previous, json: previous)) != nil else { return false }
        }
        guard (try? files.write(Files.registered, json: target)) != nil else { return false }
        registered = target
        return true
    }

    private func retry(after seconds: TimeInterval?) {
        if let seconds { wait(seconds) } else { backOff() }
    }

    private func backOff() {
        wait(backoff)
        backoff = min(backoff * 2, Self.lastBackoff)
    }

    private func wait(_ seconds: TimeInterval) {
        waiting = true
        delay(seconds) {
            self.later {
                self.waiting = false
                self.next()
            }
        }
    }

    private func settled() {
        let callbacks = idle
        idle = []
        callbacks.forEach { $0() }
    }

    private func publish() {
        let status = decide()
        lock.withLock { shown = status }
    }

    private func decide() -> PubWebPush.Status {
        guard loaded, analytics.isConfigured, analytics.isStarted, analytics.cameToScreen, analytics.installId != nil else {
            return .waitingForAnalytics
        }
        guard address != nil else { return .noAddress }
        if case .register = sending { return .registering }
        // Due: not posted yet, or posted before and waiting behind an unregister of its install.
        if let values = due(), values != posted || outbox.contains(where: { $0.target == values.target }) {
            return .registering
        }
        if refused { return .refused }
        return accepted ? .registered : .registering
    }

    // MARK: - Disk

    /// Stays unread while the folder cannot be read (the phone is still locked after a reboot): nothing is sent, and the
    /// next foreground tries again.
    private func load() -> Bool {
        if loaded { return true }
        guard let found = try? files.read() else { return false }
        outbox = found.outbox
        opens = found.opens
        registered = found.registered
        previous = found.previous
        if consentSet { writeConsent() } else { consent = found.consent }
        let choice = lock.withLock { () -> Bool? in
            fileOptedOut = found.optedOut
            return self.choice
        }
        // `pushOptIn()` could not delete it then.
        if choice == false, found.optedOut { files.remove(Files.optedOut) }
        loaded = true
        return true
    }

    /// Tried again every second while it fails. Only `pushOptIn()` removes it.
    private func writeOptOut() {
        guard lock.withLock({ choice }) == true else { return }
        if (try? files.mark(Files.optedOut)) == nil {
            delay(1) { self.later { self.writeOptOut() } }
        }
    }

    /// The latest consent, tried again every second while it fails. A withdrawal (`false`, or not asked) that cannot be
    /// written deletes the old file, so that a later launch reads "not asked", never a stale `true`.
    private func writeConsent() {
        let stored: Bool
        if let consent {
            stored = (try? files.write(Files.consent, Data((consent ? "true" : "false").utf8))) != nil
            if !stored, !consent { files.remove(Files.consent) }
        } else {
            stored = files.remove(Files.consent)
        }
        guard !stored, !consentRetry else { return }
        consentRetry = true
        delay(1) {
            self.later {
                self.consentRetry = false
                self.writeConsent()
            }
        }
    }

    private func saveOutbox() {
        if outbox.isEmpty, opens.isEmpty { files.remove(Files.outbox) } else { try? files.write(outbox: outbox, opens: opens) }
    }

    private func savePrevious() {
        if previous.isEmpty { files.remove(Files.previous) } else { try? files.write(Files.previous, json: previous) }
    }

    // MARK: - The queue

    private func later(_ body: @escaping @Sendable () -> Void) {
        busy.add(1)
        work.async {
            body()
            self.busy.add(-1)
        }
    }

    /// For the tests: nothing is left to do on the queue (a timer that has not fired aside).
    var isQuiet: Bool { busy.value == 0 }
}

/// A number any thread may change.
final class Count: @unchecked Sendable {
    private let lock = NSLock()
    private var number = 0

    var value: Int { lock.withLock { number } }

    func add(_ amount: Int) { lock.withLock { number += amount } }
}
