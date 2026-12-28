package ai.pubweb.push

import android.app.Activity
import java.util.concurrent.Executor

/**
 * Everything the library knows and does, on one serial [work] worker: a public call takes its arguments and returns. The
 * network call, which blocks, runs on [net], and its answer comes back to [work]. The few fields under [gate] are what the
 * last check before a register reads, and what cuts the register under way.
 */
internal class PushEngine(
    private val analytics: Analytics,
    private val system: PushSystem,
    private val provider: Provider,
    private val files: Files,
    private val work: Worker,
    private val net: Worker,
) {
    // Under gate.

    private val gate = Any()
    private var isConfigured = false
    /** The last pushOptOut() (true) or pushOptIn() (false) of this process: it counts above the file. */
    private var choice: Boolean? = null
    /** What `push_opted_out` said when the folder was read. */
    private var fileOptedOut = false
    private var registerUnderWay = false
    /** An opt-out cut the register under way, or kept it from starting. */
    private var cut = false
    /** The part of [status] that [work] decides. */
    @Volatile private var shown = PubWebPush.Status.WAITING_FOR_ANALYTICS

    // On work.

    private var configured = false
    private var options = PubWebPush.Options()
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
    }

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

    fun configure(given: PubWebPush.Options) = onWork {
        if (configured) return@onWork
        configured = true
        options = given
        synchronized(gate) { isConfigured = true }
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
        if (optedOut) synchronized(gate) { if (registerUnderWay) cut = true }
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

    /** One request at a time: the unregisters, oldest first, then the register. */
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
        files.writeOutbox(outbox)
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
        const val INCOMPATIBLE = "PubWebPush $SDK_VERSION needs PubWeb Analytics 0.2.0 or later"
        const val PROVIDER_MISSING = "PubWebPush $SDK_VERSION needs firebase-messaging 25.1.0 or later"
    }
}
