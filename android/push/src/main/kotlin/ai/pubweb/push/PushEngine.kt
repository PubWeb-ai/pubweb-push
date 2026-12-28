package ai.pubweb.push

import android.app.Activity
import java.util.concurrent.Executor

/**
 * Everything the library knows and does, on one serial [work] worker: a public call takes its arguments and returns. The
 * network call, which blocks, runs on [net], and its answer comes back to [work]. The few fields under [gate] are what the
 * last check before a register or an open reads, and what cuts the one under way. [handle] alone draws on the caller's
 * thread, from what any process can read.
 */
internal class PushEngine(
    private val analytics: Analytics,
    private val system: PushSystem,
    private val provider: Provider,
    private val files: Files,
    private val work: Worker,
    private val net: Worker,
    /** The phone's clock, in ms since 1970: the time of a tap, and the week an open is kept. */
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    // Under gate.

    private val gate = Any()
    private var isConfigured = false
    /** The first configure() took its options. */
    private var optionsSet = false
    /** The last pushOptOut() (true) or pushOptIn() (false) of this process: it counts above the file. */
    private var choice: Boolean? = null
    /** What `push_opted_out` said when the folder was read. */
    private var fileOptedOut = false
    private var registerUnderWay = false
    /** An opt-out cut the register under way, or kept it from starting. */
    private var cut = false
    private var openUnderWay = false
    /** The same for the open under way: only `PubWeb.optOut()` cuts it, never `pushOptOut()`. */
    private var openCut = false
    /** The part of [status] that [work] decides. */
    @Volatile private var shown = PubWebPush.Status.WAITING_FOR_ANALYTICS

    /** Set on the thread of the first configure(), so that a push drawn right after `Application.onCreate` has them. */
    @Volatile private var options = PubWebPush.Options()

    /** `tap_key` once read or made in this process: it never changes after that. */
    @Volatile private var tapKey: ByteArray? = null

    // On work.

    private var configured = false
    /** In memory only, asked for again at every launch. */
    private var address: Address? = null
    /** Once a process has seen an FID, a later registration token is ignored. */
    private var sawFid = false
    private var providerAsked = false
    private var platform: Platform? = null
    /** `permission_asked`, or the app asked in this process. */
    private var asked = false
    private var consent: Boolean? = null
    /** Set in this process: the file follows memory, also when it could only be written later. */
    private var consentSet = false
    /** A consent write failed and waits for its next try: one chain of tries, which writes the latest value. */
    private var consentRetry = false
    private var loaded = false
    private val outbox = mutableListOf<Unregister>()
    /** The counted taps waiting for an answer, oldest first. They share `outbox`'s file. */
    private val opens = mutableListOf<Open>()
    /** Taps of this launch that analytics has not started for yet: in memory only, never on disk. */
    private val taps = mutableListOf<Tap>()
    /** The deliveries counted in this process: a second tap on one counts nothing. */
    private val counted = mutableSetOf<String>()
    private var registered: Target? = null
    private val previous = mutableListOf<Target>()
    /** The unregisters sent in this process, and those answered 404 in it. */
    private val tried = mutableSetOf<Target>()
    private val parked = mutableSetOf<Target>()
    /**
     * Installs whose register an opt-out cut with its outcome unknown: the answer that would delete their unregister keeps
     * it for one more send. In memory only: a kill leaves the entry in outbox, and the next process is late enough.
     */
    private val again = mutableSetOf<Target>()
    /** Unregisters kept for that second send, each with the number of its wait: an older timer never ends a newer wait. */
    private val held = mutableMapOf<Target, Int>()
    private var holds = 0
    /** The last register posted in this process. Null: the next one is due. */
    private var posted: Values? = null
    private var accepted = false
    private var refused = false
    /** The key of a register answered 404: no register with it until the next launch. */
    private var unknownKey: String? = null
    /** The install whose first 409 of this process called `PubWeb.flush()`. */
    private var flushedFor: String? = null
    /**
     * The install whose change this worker has applied. Analytics shows a new id a moment before its hook reaches [work]:
     * a register waits for it, so that the consent of the install before never goes out with the new one.
     */
    private var heardInstall: String? = null
    private var sending: Sending? = null
    private var waiting = false
    private var backoff = FIRST_BACKOFF_MS
    private var told = false

    private sealed interface Sending {
        data class Register(val values: Values) : Sending
        data class Unregister(val target: Target) : Sending
        data class Open(val open: ai.pubweb.push.Open) : Sending
    }

    /** A counted tap, before analytics has said which install it belongs to. */
    private data class Tap(val campaign: String, val delivery: String, val signature: String, val at: Long)

    /** Read on any thread. Below level 1 the analytics bridge does not exist, and nothing else of it may be touched. */
    private val compatible: Boolean by lazy {
        try {
            analytics.level >= 1
        } catch (_: LinkageError) {
            false
        } catch (_: Exception) {
            false
        }
    }

    private val providerOk: Boolean by lazy {
        try {
            provider.available
        } catch (_: Throwable) {
            false
        }
    }

    /** Only the main process registers and sends. Read on [work], after [compatible]. */
    private val mainProcess: Boolean by lazy { analytics.isMainProcess() }

    private val pushOut: Boolean get() = synchronized(gate) { choice ?: fileOptedOut }

    // Calls of the app.

    fun configure(given: PubWebPush.Options) {
        synchronized(gate) {
            if (!optionsSet) {
                optionsSet = true
                options = given
            }
        }
        onWork { setUp() }
    }

    private fun setUp() {
        if (configured) return
        configured = true
        synchronized(gate) { isConfigured = true }
        // Read now, off the main thread, for the tap that may open an Activity next. Made only at the first push drawn.
        key(create = false)
        when {
            !compatible -> logOnce(INCOMPATIBLE)
            !providerOk -> logOnce(PROVIDER_MISSING)
            mainProcess -> {
                analytics.watch(
                    optOut = { analyticsOptOut(it) },
                    install = { old, new -> onWork { installChanged(old, new) } },
                    state = { onWork { moved() } },
                )
                // Read after the hooks are set: a later change comes through them.
                heardInstall = analytics.installId
                system.follow { noteForeground() }
                readPermission()
                moved()
            }
        }
    }

    /**
     * A message from the app's messaging service. False: not PubWeb's. True: PubWeb's, drawn or left out (contract,
     * Payload). On Firebase's thread it draws before it returns, since the system may end the process once
     * `onMessageReceived` has returned; called on the main thread, it draws on [work].
     */
    fun handle(data: Map<String, String>): Boolean {
        val push = Payload.read(data[Payload.PW]) ?: return false
        val title = data[Payload.TITLE]
        val body = data[Payload.BODY]
        if (system.onMainThread) onWork { draw(push, title, body) } else guarded { draw(push, title, body) }
        return true
    }

    /**
     * The tap on a notification this library drew on this device: [proof] is the one it put in the tap. On the caller's
     * thread, usually the main one: `tap_key` is in memory from configure on, and read here only when it was not yet.
     */
    fun isTap(push: Push, proof: String?): Boolean {
        val key = tapKey ?: system.readingDisk { key(create = false) } ?: return false
        return TapProof.matches(key, push, proof)
    }

    /**
     * The tap's values, on the caller's thread: the link comes back at once, and the open is counted on [work], once per
     * delivery in this process. A tap whose [proof] does not match (an Intent another app made up) counts nothing and gives
     * no link.
     */
    fun notificationOpened(push: Push, proof: String?): String? {
        if (!isTap(push, proof)) return null
        val link = push.url { system.viewsLink(it) }
        val campaign = push.campaign
        val signature = push.signature
        if (push.counted && campaign != null && signature != null) {
            val tap = Tap(campaign, push.delivery, signature, clock())
            onWork { tapped(tap) }
        }
        return link
    }

    fun setAddress(value: String?, fid: Boolean) {
        if (value.isNullOrEmpty()) return
        onWork {
            if (fid) sawFid = true else if (sawFid) return@onWork
            address = Address(value, if (fid) FCM_FID else FCM_TOKEN)
            next()
        }
    }

    fun requestPermission(activity: Activity, done: (Boolean) -> Unit) = onWork {
        val now = system.platform(options.channelId)
        if (!now.asksAtRuntime || now.granted) {
            // Nothing to ask: the current state, at once.
            platform = now
            next()
            return@onWork answer(done)
        }
        asked = true
        files.mark(Files.PERMISSION_ASKED)
        system.askPermission(activity) {
            onWork {
                readPermission()
                next()
                answer(done)
            }
        }
    }

    /** No register starts after it returns: the last check and the start of a register are one step under [gate]. */
    fun pushOptOut() {
        synchronized(gate) {
            choice = true
            if (registerUnderWay) cut = true
        }
        onWork {
            writeOptOut()
            moved()
        }
    }

    fun pushOptIn() {
        synchronized(gate) { choice = false }
        onWork {
            files.remove(Files.OPTED_OUT)
            // Only the current install's unregister, never one under way, and never one an analytics opt-out still owes.
            if (compatible && mainProcess && load() && !analytics.isOptedOut) {
                val current = current()
                if (current != null && sending != Sending.Unregister(current) && outbox.any { it.target == current }) {
                    outbox.removeAll { it.target == current }
                    again -= current
                    held -= current
                    saveOutbox()
                }
            }
            posted = null
            moved()
        }
    }

    fun setConsent(granted: Boolean?) = onWork {
        consent = granted
        consentSet = true
        writeConsent()
        next()
    }

    val installId: String? get() = if (compatible) analytics.installId else null

    val status: PubWebPush.Status
        get() {
            if (!compatible) return PubWebPush.Status.INCOMPATIBLE
            if (!providerOk) return PubWebPush.Status.PROVIDER_MISSING
            val (configured, out) = synchronized(gate) { isConfigured to (choice ?: fileOptedOut) }
            if (!configured) return PubWebPush.Status.NOT_CONFIGURED
            if (analytics.isOptedOut) return PubWebPush.Status.ANALYTICS_OPTED_OUT
            if (out) return PubWebPush.Status.PUSH_OPTED_OUT
            return shown
        }

    // The app and analytics move.

    fun noteForeground() = onWork {
        readPermission()
        // No address yet: Firebase is asked again.
        if (address == null) providerAsked = false
        moved()
    }

    /** On the thread of `PubWeb.optOut()` / `optIn()`, before it returns. */
    private fun analyticsOptOut(optedOut: Boolean) {
        if (optedOut) {
            synchronized(gate) {
                if (registerUnderWay) cut = true
                if (openUnderWay) openCut = true
            }
        }
        onWork { moved() }
    }

    private fun installChanged(old: String?, new: String?) {
        heardInstall = new
        // A reset(). The first read of a process has no old install.
        if (old != null && old != new) {
            consent = null
            consentSet = true
            writeConsent()
        }
        moved()
    }

    /** Something analytics or the app said may let a request go, or owe an unregister. */
    private fun moved() {
        if (ready(load = true)) {
            admit()
            heal()
            askProvider()
        }
        next()
    }

    // On work.

    private fun ready(load: Boolean = false): Boolean =
        configured && compatible && providerOk && mainProcess && (if (load) load() else loaded)

    private fun current(): Target? {
        val install = analytics.installId ?: return null
        val key = analytics.key ?: return null
        return Target(install, key, analytics.endpoint)
    }

    private fun permission(): Permission? = platform?.let { Permission.of(it, asked) }

    private fun readPermission() {
        platform = system.platform(options.channelId)
    }

    private fun answer(done: (Boolean) -> Unit) {
        val allowed = permission() == Permission.AUTHORIZED
        system.onMain {
            try {
                done(allowed)
            } catch (_: Exception) {
                // The app's own failure is not the library's.
            }
        }
    }

    /**
     * While either opt-out is in force, every install a register was sent for gets its unregister, once. So an opt-out
     * this library did not see (made before configure, or while its files were hidden) is still sent.
     */
    private fun heal() {
        if (!analytics.isOptedOut && !pushOut) return
        val owed = (previous + listOfNotNull(registered)).distinct().filter { target -> outbox.none { it.target == target } }
        if (owed.isEmpty()) return
        outbox += owed.map { Unregister(it) }
        saveOutbox()
    }

    /** Firebase is asked once a launch, when the address is the only thing a register still waits for. */
    private fun askProvider() {
        if (address != null || providerAsked) return
        if (!analytics.isStarted || !analytics.cameToScreen || analytics.isOptedOut || pushOut) return
        providerAsked = true
        try {
            provider.ask(Executor { task -> onWork { task.run() } }) { token -> setAddress(token, fid = false) }
        } catch (_: Throwable) {
            // No address in this launch; the next foreground asks again.
        }
    }

    /** One request at a time: the unregisters, oldest first, then the opens, oldest first, then the register. */
    private fun next() {
        try {
            if (sending != null || waiting || !ready()) return
            while (true) {
                val index = outbox.indexOfFirst { it.target !in parked && it.target !in held }
                if (index < 0) break
                val entry = outbox[index]
                if (entry.target !in tried) {
                    // No stored entry retries forever.
                    if (entry.tries >= SENT_PROCESSES) {
                        drop(entry.target)
                        continue
                    }
                    outbox[index] = entry.copy(tries = entry.tries + 1)
                    tried += entry.target
                    saveOutbox()
                }
                return sendUnregister(entry.target)
            }
            forgetOldOpens()
            // An open needs analytics not opted out: the opt-out of a person who did not agree to be measured.
            val open = opens.firstOrNull()
            if (open != null && analytics.isConfigured && !analytics.isOptedOut) return sendOpen(open)
            wanted()?.let { sendRegister(it) }
        } finally {
            publish()
        }
    }

    /** What a register would carry now, when every condition of the contract holds. */
    private fun due(): Values? {
        if (!ready()) return null
        val address = address ?: return null
        val permission = permission() ?: return null
        if (!analytics.isConfigured || !analytics.isStarted || !analytics.cameToScreen) return null
        if (analytics.isOptedOut || pushOut) return null
        val target = current()?.takeIf { it.install == heardInstall && it.key != unknownKey } ?: return null
        return Values(target, address, permission, consent)
    }

    /** Due and not posted yet, and never ahead of an unregister of the same install. */
    private fun wanted(): Values? = due()?.takeIf { values -> values != posted && outbox.none { it.target == values.target } }

    // Drawing.

    /** Draws nothing while an opt-out is in force, the permission is not authorized, or a text is missing. */
    private fun draw(push: Push, title: String?, body: String?) {
        if (title.isNullOrBlank() || body.isNullOrBlank() || !mayDraw()) return
        val options = options
        if (Permission.of(system.platform(options.channelId), asked = true) != Permission.AUTHORIZED) return
        // Its own channel only now, with notifications allowed: made earlier, it could bring up the system question.
        val channel = options.channelId?.takeIf { system.channelExists(it) } ?: OWN_CHANNEL_ID.also { system.makeOwnChannel() }
        // Without a key (the folder cannot be written) the notification still shows; its tap opens the app and counts nothing.
        val proof = key(create = true)?.let { TapProof.sign(it, push) }
        system.notify(Notice(channel, title, body, options.smallIcon, options.color, options.openActivity, push, proof))
    }

    /** `tap_key`, kept in memory once read; [create] makes it when there is none. */
    private fun key(create: Boolean): ByteArray? = tapKey ?: files.tapKey(create)?.also { tapKey = it }

    /**
     * Neither opt-out is in force, as any process can tell (contract, Opt-out): this process's own pushOptOut() or
     * pushOptIn(), else `push_opted_out`; analytics' opt-out once analytics knows it; and the files, which hold what the main
     * process heard: the unregister of the install in `registered` waiting in `outbox` (an opt-out always owes that one), or
     * no `registered` since its unregister left. The unregister of an older install may wait longer, up to 30 processes on
     * a 404, and says nothing about the register that came after it. A folder that cannot be read tells nothing: nothing is
     * drawn.
     */
    private fun mayDraw(): Boolean {
        val choice = synchronized(gate) { choice }
        if (choice == true) return false
        if (compatible && analytics.isOptedOut) return false
        val seen = try {
            files.peek()
        } catch (_: Exception) {
            return false
        }
        if (choice == null && seen.optedOut) return false
        val registered = seen.registered ?: return false
        return registered !in seen.unregistering
    }

    // Opens.

    private fun tapped(tap: Tap) {
        if (tap.delivery in counted) return
        if (counted.size >= COUNTED_CAP) counted.clear()
        counted += tap.delivery
        if (taps.size >= WAITING_CAP) taps.removeAt(0)
        taps += tap
        // Before configure it only waits: configure ends in moved().
        if (configured) moved()
    }

    /**
     * What analytics says decides what a waiting tap becomes: dropped when it is opted out, an entry of `outbox` (and an
     * event of analytics) once it has started with an install, and still waiting otherwise.
     */
    private fun admit() {
        if (analytics.isOptedOut) {
            // Measured before the opt-out: the person did not agree to keep it.
            taps.clear()
            if (opens.isNotEmpty()) {
                opens.clear()
                saveOutbox()
            }
            return
        }
        if (taps.isEmpty() || !analytics.isStarted) return
        val target = current()?.takeIf { it.install == heardInstall } ?: return
        val ready = taps.toList()
        taps.clear()
        for (tap in ready) {
            analytics.notificationOpened(tap.campaign, tap.delivery)
            // The same push tapped again in a later process, while the first is still waiting: one entry.
            if (opens.any { it.delivery == tap.delivery }) continue
            opens += Open(target, tap.campaign, tap.delivery, tap.signature, tap.at)
        }
        saveOutbox()
    }

    /** An open the phone could not deliver for a week is not sent any more. */
    private fun forgetOldOpens() {
        val now = clock()
        if (opens.removeAll { now - it.at > OPEN_LIFETIME_MS }) saveOutbox()
    }

    private fun sendOpen(open: Open) {
        val url = Wire.endpoint(open.target.endpoint, Wire.INTERACTION)
        if (url == null) {
            removeOpen(open)
            return next()
        }
        val body = Wire.interaction(open)
        sending = Sending.Open(open)
        synchronized(gate) {
            openUnderWay = true
            openCut = false
        }
        net.execute {
            // As for a register: after PubWeb.optOut() returns no open starts, and one under way is cut.
            val answer = post(url, body) { start ->
                synchronized(gate) {
                    if (openCut || analytics.isOptedOut) {
                        openCut = true
                        false
                    } else {
                        start()
                        true
                    }
                }
            }
            onWork { settleOpen(open, answer) }
        }
    }

    private fun settleOpen(open: Open, answer: Answer?) {
        sending = null
        val wasCut = synchronized(gate) {
            openUnderWay = false
            openCut.also { openCut = false }
        }
        val code = answer?.code
        when {
            code != null && code in 200..299 -> {
                backoff = FIRST_BACKOFF_MS
                removeOpen(open)
            }
            code == 429 || code == 503 -> retry(answer?.retryAfterMs)
            // PubWeb answers 204 to every open it reads; any other 4xx would be refused again.
            code != null && code in 400..499 -> removeOpen(open)
            // An opt-out cut it: the opens are deleted with it, and nothing waits for them.
            else -> if (!wasCut) backOff()
        }
        next()
    }

    private fun removeOpen(open: Open) {
        if (opens.removeAll { it.delivery == open.delivery && it.target == open.target }) saveOutbox()
    }

    // Registers and unregisters.

    private fun sendRegister(values: Values) {
        // Analytics describes the app when it starts and at each foreground, and says so.
        val envelope = analytics.envelope ?: return
        val url = Wire.endpoint(values.target.endpoint, Wire.REGISTER)
        if (url == null) {
            posted = values
            refused = true
            accepted = false
            return
        }
        // Before it leaves: a register whose answer a kill cut off still gets its unregister.
        if (!remember(values.target)) return backOff()
        val body = Wire.register(values, envelope)
        sending = Sending.Register(values)
        posted = values
        synchronized(gate) {
            registerUnderWay = true
            cut = false
        }
        net.execute {
            // Some of its bytes may have left.
            var started = false
            val answer = post(url, body) { start ->
                synchronized(gate) {
                    if (cut || (choice ?: fileOptedOut) || analytics.isOptedOut) {
                        cut = true
                        false
                    } else {
                        started = true
                        start()
                        true
                    }
                }
            }
            val began = started
            onWork { settleRegister(values, answer, began) }
        }
    }

    private fun settleRegister(values: Values, answer: Answer?, started: Boolean) {
        sending = null
        val wasCut = synchronized(gate) {
            registerUnderWay = false
            cut.also { cut = false }
        }
        val code = answer?.code
        when {
            code != null && code in 200..299 -> {
                accepted = true
                refused = false
                backoff = FIRST_BACKOFF_MS
                // The address belongs to this install now.
                if (previous.removeAll { it.install != values.target.install }) files.writePrevious(previous)
            }
            code == 409 -> {
                // PubWeb does not know this install yet: its first batch tells it.
                posted = null
                if (flushedFor != values.target.install) {
                    flushedFor = values.target.install
                    analytics.flush()
                }
                backOff()
            }
            code == 404 -> {
                unknownKey = values.target.key
                refused = true
                accepted = false
            }
            code == 429 || code == 503 -> {
                posted = null
                retry(answer?.retryAfterMs)
            }
            code != null && code in 400..499 -> {
                // This body is not sent again: posted keeps it.
                refused = true
                accepted = false
            }
            else -> {
                posted = null
                // An opt-out cut it: the unregister goes at once.
                if (!(wasCut && answer == null)) backOff()
            }
        }
        // Under way at an opt-out, and neither taken (2xx) nor refused (4xx): it may still reach PubWeb after the unregister.
        if (wasCut && started && (code == null || code !in 200..499)) oweAgain(values.target)
        next()
    }

    /**
     * The register of [target] that an opt-out cut may be applied after the unregister that follows it: that unregister
     * goes once more, later. Only while the opt-out that owes it is still in force.
     */
    private fun oweAgain(target: Target) {
        heal()
        if (outbox.any { it.target == target }) again += target
    }

    private fun sendUnregister(target: Target) {
        val url = Wire.endpoint(target.endpoint, Wire.UNREGISTER)
        if (url == null) {
            drop(target)
            return next()
        }
        val body = Wire.unregister(target)
        sending = Sending.Unregister(target)
        net.execute {
            // What an opt-out sends is never cut by one.
            val answer = post(url, body) { start ->
                start()
                true
            }
            onWork { settleUnregister(target, answer) }
        }
    }

    private fun settleUnregister(target: Target, answer: Answer?) {
        sending = null
        val code = answer?.code
        when {
            code != null && code in 200..299 -> {
                backoff = FIRST_BACKOFF_MS
                answered(target)
            }
            // PubWeb holds nothing for that install.
            code == 409 -> answered(target)
            code == 404 -> {
                // The key is unknown, the statistics are off or the owner is paused: again only in the next process.
                parked += target
                val index = outbox.indexOfFirst { it.target == target }
                if (index >= 0) {
                    val entry = outbox[index].let { it.copy(notFound = it.notFound + 1) }
                    if (entry.notFound >= NOT_FOUND_PROCESSES) {
                        drop(target)
                    } else {
                        outbox[index] = entry
                        saveOutbox()
                    }
                }
            }
            code == 429 || code == 503 -> retry(answer?.retryAfterMs)
            // The same body would be refused again.
            code != null && code in 400..499 -> drop(target)
            else -> backOff()
        }
        next()
    }

    private fun post(url: String, body: String, begin: (() -> Unit) -> Boolean): Answer? = try {
        analytics.post(url, body, begin)
    } catch (_: Throwable) {
        null
    }

    /**
     * A 2xx or 409 for the unregister of [target]: it leaves outbox, unless a cut register still owes it once more. Then it
     * stays, and goes again [CUT_REGISTER_DELAY_MS] later or in the next process, as one more of its sends.
     */
    private fun answered(target: Target) {
        if (!again.remove(target)) return drop(target)
        tried -= target
        val wait = ++holds
        held[target] = wait
        work.schedule(CUT_REGISTER_DELAY_MS) {
            guarded {
                if (held[target] == wait) {
                    held -= target
                    next()
                }
            }
        }
    }

    /** The unregister of [target] leaves outbox, and with it what says that a register went for that install. */
    private fun drop(target: Target) {
        outbox.removeAll { it.target == target }
        again -= target
        held -= target
        saveOutbox()
        // PubWeb holds no register of that install any more: the next one is due again.
        if (posted?.target == target) posted = null
        if (registered == target) {
            registered = null
            files.writeRegistered(null)
        }
        if (previous.remove(target)) files.writePrevious(previous)
    }

    /** Writes `registered` for [target]. The install it named before, when another, goes to `previous_install` first. */
    private fun remember(target: Target): Boolean {
        if (registered == target) return true
        registered?.let { old ->
            if (old !in previous) {
                previous += old
                while (previous.size > PREVIOUS_CAP) previous.removeAt(0)
            }
            if (!files.writePrevious(previous)) return false
        }
        if (!files.writeRegistered(target)) return false
        registered = target
        return true
    }

    private fun retry(afterMs: Long?) = if (afterMs != null) pause(afterMs) else backOff()

    private fun backOff() {
        pause(backoff)
        backoff = (backoff * 2).coerceAtMost(LAST_BACKOFF_MS)
    }

    private fun pause(ms: Long) {
        waiting = true
        work.schedule(ms) {
            guarded {
                waiting = false
                next()
            }
        }
    }

    private fun publish() {
        shown = decide()
    }

    private fun decide(): PubWebPush.Status {
        if (!loaded || !analytics.isConfigured || !analytics.isStarted || !analytics.cameToScreen || analytics.installId == null) {
            return PubWebPush.Status.WAITING_FOR_ANALYTICS
        }
        if (address == null) return PubWebPush.Status.NO_ADDRESS
        if (sending is Sending.Register) return PubWebPush.Status.REGISTERING
        // Due: not posted yet, or posted before and waiting behind an unregister of its install.
        val values = due()
        if (values != null && (values != posted || outbox.any { it.target == values.target })) {
            return PubWebPush.Status.REGISTERING
        }
        if (refused) return PubWebPush.Status.REFUSED
        return if (accepted) PubWebPush.Status.REGISTERED else PubWebPush.Status.REGISTERING
    }

    // Disk.

    /** Stays unread while the folder cannot be read: nothing is sent, and the next foreground tries again. */
    private fun load(): Boolean {
        if (loaded) return true
        val found = try {
            files.read()
        } catch (_: Exception) {
            return false
        }
        outbox.clear()
        outbox += found.outbox
        opens.clear()
        opens += found.opens
        registered = found.registered
        previous.clear()
        previous += found.previous
        asked = asked || found.asked
        if (consentSet) writeConsent() else consent = found.consent
        val choice = synchronized(gate) {
            fileOptedOut = found.optedOut
            choice
        }
        // pushOptIn() could not delete it then.
        if (choice == false && found.optedOut) files.remove(Files.OPTED_OUT)
        loaded = true
        return true
    }

    /** Tried again every second while it fails. Only pushOptIn() removes it. */
    private fun writeOptOut() {
        if (synchronized(gate) { choice } != true) return
        if (!files.mark(Files.OPTED_OUT)) work.schedule(RETRY_WRITE_MS) { guarded { writeOptOut() } }
    }

    /**
     * The latest consent, tried again every second while it fails. A withdrawal (false, or not asked) that cannot be
     * written deletes the old file, so that a later launch reads "not asked", never a stale true.
     */
    private fun writeConsent() {
        val value = consent
        if (files.writeConsent(value)) return
        if (value != true) files.remove(Files.CONSENT)
        if (consentRetry) return
        consentRetry = true
        work.schedule(RETRY_WRITE_MS) {
            guarded {
                consentRetry = false
                writeConsent()
            }
        }
    }

    private fun saveOutbox() {
        files.writeOutbox(outbox, opens)
    }

    private fun logOnce(line: String) {
        if (told) return
        told = true
        system.log(line)
    }

    private fun onWork(task: () -> Unit) = work.execute { guarded(task) }

    /** A failure of one step never reaches the app, nor stops the next one. */
    private inline fun guarded(task: () -> Unit) {
        try {
            task()
        } catch (_: Exception) {
        } catch (_: LinkageError) {
        }
    }

    companion object {
        /** An unregister answered 404 is sent in at most this many processes (`N` in the contract). */
        const val NOT_FOUND_PROCESSES = 30

        /** Any unregister is sent in at most this many processes, whatever the answers. */
        const val SENT_PROCESSES = 100

        /** `previous_install` keeps at most this many installs, the oldest dropped first. */
        const val PREVIOUS_CAP = 10

        /**
         * After the answer to its first unregister, the second one that a cut register owes waits this long, unless the
         * process ends first (contract, Opt-out, A cut register).
         */
        const val CUT_REGISTER_DELAY_MS = 60_000L
        const val FIRST_BACKOFF_MS = 1_000L
        const val LAST_BACKOFF_MS = 300_000L
        const val RETRY_WRITE_MS = 1_000L

        /** An open the phone could not deliver is deleted unsent after this long (contract, Answers): a week. */
        const val OPEN_LIFETIME_MS = 7 * 24 * 3_600_000L

        /** What the library remembers of the pushes it counted in this process. */
        private const val COUNTED_CAP = 1000

        /** Taps waiting in memory for analytics to start. A person taps one push at a time: more than this is a loop. */
        private const val WAITING_CAP = 20
        const val INCOMPATIBLE = "PubWebPush $SDK_VERSION needs PubWeb Analytics 0.2.0 or later"
        const val PROVIDER_MISSING = "PubWebPush $SDK_VERSION needs firebase-messaging 25.1.0 or later"
    }
}
