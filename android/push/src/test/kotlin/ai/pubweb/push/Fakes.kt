package ai.pubweb.push

import android.app.Activity
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor

/** Shaped like a real tracking key, as in the analytics tests. */
internal const val KEY = "Test1234Test1234Test1234Test1234"
internal const val BATCH = "https://collect.pubweb.app/api/sdk/batch"
internal const val REGISTER_URL = "https://collect.pubweb.app/api/sdk/push/register"
internal const val UNREGISTER_URL = "https://collect.pubweb.app/api/sdk/push/unregister"
internal const val INTERACTION_URL = "https://collect.pubweb.app/api/sdk/push/interaction"
internal const val FID = "fid-0001-test"

/** The same made-up values as the iOS tests. */
internal const val CAMPAIGN = "7c1f3a52-0b9e-4d6a-8f21-3e5b9a7d4c10"
internal const val DELIVERY = "e41a09b7-5d3c-4f82-9a16-0c7d2b8e6f35"
internal const val OTHER_DELIVERY = "0b6d8e21-9c4a-4a73-b5e8-1f2a3c4d5e60"

/** Shaped like the `t` PubWeb signs, 43 characters of base64url, and obviously fake. The library never reads it. */
internal const val SIGNATURE = "FakeSignatureFakeSignatureFakeSignatureFake"

/** 2025-12-13 16:00 UTC, as in analytics' own story. */
internal const val WALL_START = 1_765_641_600_000L

/** As in analytics' own story (its PIXEL). */
internal val PIXEL = Envelope("3.4.1", "14", "pt-BR", "America/Sao_Paulo", "phone")

internal val AUTHORIZED = Platform(enabled = true, channelBlocked = false, granted = true, asksAtRuntime = true)
internal val NOT_ASKED = Platform(enabled = false, channelBlocked = false, granted = false, asksAtRuntime = true)

internal fun newInstall(): String = UUID.randomUUID().toString()

/** A serial worker without threads: a task given while another runs waits for it. Timers wait for [Lab.advance]. */
internal class TestWorker(private val lab: Lab) : Worker {
    class Timer(val at: Long, val delayMs: Long, val task: () -> Unit) {
        var live = true
    }

    /** Held, tasks pile up until [release], like a network call still on its way. */
    var held = false
    private val tasks = ArrayDeque<() -> Unit>()
    private var running = false
    val timers = mutableListOf<Timer>()

    override fun execute(task: () -> Unit) {
        tasks.addLast(task)
        if (!held) drain()
    }

    fun release() {
        held = false
        drain()
    }

    private fun drain() {
        if (running) return
        running = true
        try {
            while (tasks.isNotEmpty() && !held) tasks.removeFirst()()
        } finally {
            running = false
        }
    }

    override fun schedule(delayMs: Long, task: () -> Unit): Cancellable {
        val timer = Timer(lab.now + delayMs, delayMs, task)
        timers.add(timer)
        return Cancellable { timer.live = false }
    }
}

/** One request as it reached the fake network. */
internal data class Call(val url: String, val body: String) {
    val path: String get() = url.substringAfter("/api/sdk/")
    val install: String get() = Regex("\"install_id\":\"([^\"]*)\"").find(body)!!.groupValues[1]
}

/** PubWeb Analytics as the bridge shows it, with a network behind its post(). */
internal class FakeAnalytics(install: String? = newInstall()) : Analytics {
    var levelOrThrow: () -> Int = { 1 }
    override val level: Int get() = levelOrThrow()
    override var installId: String? = install
    override var isOptedOut = false
    override var key: String? = KEY
    override var endpoint: String = BATCH
    override val isConfigured: Boolean get() = key != null
    override var isStarted = true
    override var cameToScreen = true
    override var envelope: Envelope? = PIXEL
    var mainProcess = true
    var flushes = 0
    var watched = false

    /** The `notification_open` events recorded, as (c, d). */
    val opened = mutableListOf<Pair<String, String>>()

    /** What the network answers: a code, or null for no network. */
    var answer: (Call) -> Answer? = { Answer(202, null) }
    val calls = mutableListOf<Call>()

    /** Runs before the step that starts the request is asked for: the moment a request is under way. */
    var connecting: () -> Unit = {}

    private var optOutHook: ((Boolean) -> Unit)? = null
    private var installHook: ((String?, String?) -> Unit)? = null
    private var stateHook: (() -> Unit)? = null

    override fun flush() {
        flushes += 1
    }

    /** Also hands each recorded open on, as the bridge does to analytics' engine (WireRecordingTest). */
    var onOpened: (String, String) -> Unit = { _, _ -> }

    override fun notificationOpened(campaign: String, delivery: String) {
        opened += campaign to delivery
        onOpened(campaign, delivery)
    }

    override fun watch(optOut: (Boolean) -> Unit, install: (String?, String?) -> Unit, state: () -> Unit) {
        watched = true
        optOutHook = optOut
        installHook = install
        stateHook = state
    }

    override fun isMainProcess(): Boolean = mainProcess

    override fun post(url: String, body: String, begin: (() -> Unit) -> Boolean): Answer? {
        connecting()
        val call = Call(url, body)
        return if (begin { calls += call }) answer(call) else null
    }

    /** PubWeb.optOut(): the hook runs on the caller's thread before it returns, as the bridge does. */
    fun optOut() {
        isOptedOut = true
        isStarted = false
        optOutHook?.invoke(true)
    }

    fun optIn() {
        isOptedOut = false
        optOutHook?.invoke(false)
    }

    /** Analytics started (again) and described the app. */
    fun start() {
        isStarted = true
        stateHook?.invoke()
    }

    fun comeToScreen() {
        cameToScreen = true
        stateHook?.invoke()
    }

    /** PubWeb.reset(): a new install id. */
    fun reset(new: String? = newInstall()): String? {
        val old = installId
        installId = new
        tellInstall(old, new)
        return new
    }

    /** The hook of a change of install, which reaches the library a moment after the new id shows in [installId]. */
    fun tellInstall(old: String?, new: String?) = installHook?.invoke(old, new)

    fun told() = stateHook?.invoke()

    val registers: List<Call> get() = calls.filter { it.path == Wire.REGISTER }
    val unregisters: List<Call> get() = calls.filter { it.path == Wire.UNREGISTER }
    val interactions: List<Call> get() = calls.filter { it.path == Wire.INTERACTION }
}

internal class FakeSystem : PushSystem {
    var platform = AUTHORIZED
    val logs = mutableListOf<String>()
    var foreground: (() -> Unit)? = null
    var asked: (() -> Unit)? = null
    var askedCount = 0
    override var unlocked = true
    override var onMainThread = false

    /** The channels the app made. */
    val channels = mutableSetOf<String>()
    var ownChannelMade = 0
    val notices = mutableListOf<Notice>()

    /** The link schemes an Activity of the app views. */
    val viewed = mutableSetOf<String>()

    override fun platform(channelId: String?): Platform = platform

    override fun channelExists(id: String): Boolean = id in channels

    override fun makeOwnChannel() {
        ownChannelMade += 1
        channels += OWN_CHANNEL_ID
    }

    override fun notify(notice: Notice) {
        notices += notice
    }

    override fun viewsLink(link: String): Boolean = link.substringBefore(':').lowercase() in viewed

    /** The reads made on the caller's thread. */
    var callerReads = 0

    override fun <T> readingDisk(task: () -> T): T {
        callerReads += 1
        return task()
    }

    override fun follow(foreground: () -> Unit) {
        this.foreground = foreground
    }

    override fun askPermission(activity: Activity, done: () -> Unit) {
        askedCount += 1
        asked = done
    }

    override fun onMain(task: () -> Unit) = task()

    override fun log(line: String) {
        logs += line
    }

    /** The person comes back to the app. */
    fun comeBack() = foreground?.invoke()
}

internal class FakeProvider : Provider {
    override var available = true
    var asks = 0
    var token: String? = null
    private var give: ((String) -> Unit)? = null

    override fun ask(executor: Executor, token: (String) -> Unit) {
        asks += 1
        give = token
        this.token?.let { value -> executor.execute { token(value) } }
    }
}

/** One phone: a folder, a clock and the engines of its successive processes. */
internal class Lab(val directory: File = newDirectory()) {
    var now = 0L
    /** The phone's clock: it moves with [now], and a test may also set it. */
    var wall = WALL_START
    var work = TestWorker(this)
    var net = TestWorker(this)
    var analytics = FakeAnalytics()
    var system = FakeSystem()
    var provider = FakeProvider()
    val folder: File get() = File(directory, "pubweb-push")

    /** A new process of the same app: memory, timers and hooks are gone; the folder and the install id stay. */
    fun process(): PushEngine {
        work = TestWorker(this)
        net = TestWorker(this)
        val before = analytics
        analytics = FakeAnalytics(before.installId).also {
            it.answer = before.answer
            it.key = before.key
            it.endpoint = before.endpoint
            // Analytics' own opt-out is a file of its own: it outlives the process too.
            it.isOptedOut = before.isOptedOut
            it.isStarted = !before.isOptedOut
        }
        val old = system
        system = FakeSystem().also {
            it.platform = old.platform
            it.channels += old.channels
            it.viewed += old.viewed
        }
        provider = FakeProvider()
        return PushEngine(analytics, system, provider, Files({ folder }, { system.unlocked }), work, net, { wall + now })
    }

    /** A launch with everything in place: configured, analytics started on the screen, the FID given. */
    fun launched(address: String = FID): PushEngine = process().apply {
        configure(PubWebPush.Options())
        setAddress(address, fid = true)
    }

    fun file(name: String): File = File(folder, name)

    /** The proof the library puts in the tap of [push] on this phone, from its `tap_key` (made here when there is none). */
    fun proof(push: Push): String = TapProof.sign(Files({ folder }).tapKey(create = true)!!, push)

    /** A PubWeb data message as Firebase gives it: `pw` as JSON text, `title` and `body`. */
    fun message(
        c: String? = CAMPAIGN,
        d: String? = DELIVERY,
        t: String? = SIGNATURE,
        l: String? = null,
        title: String? = "Sale",
        body: String? = "Today only",
    ): Map<String, String> {
        val pw = listOfNotNull(c?.let { "c" to it }, d?.let { "d" to it }, t?.let { "t" to it }, l?.let { "l" to it })
            .joinToString(",", "{", "}") { (key, value) -> "\"$key\":\"$value\"" }
        return listOfNotNull("pw" to pw, title?.let { "title" to it }, body?.let { "body" to it }).toMap()
    }

    fun advance(ms: Long) {
        val end = now + ms
        while (true) {
            val next = work.timers.filter { it.live && it.at <= end }.minByOrNull { it.at } ?: break
            next.live = false
            now = next.at
            work.execute(next.task)
        }
        now = end
    }

    /** The waits asked since the process began. */
    val waits: List<Long> get() = work.timers.map { it.delayMs }

    companion object {
        fun newDirectory(): File = File("build/tmp-tests/case-" + System.nanoTime()).apply { mkdirs() }
    }
}

internal fun field(body: String, name: String): String? =
    Regex("\"$name\":(\"([^\"]*)\"|[^,}]*)").find(body)?.let { it.groupValues[2].ifEmpty { it.groupValues[1] } }
