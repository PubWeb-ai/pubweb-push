// The iOS tests reach analytics' engine with `@testable import`; Kotlin's way for a test of another module is this one.
@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package ai.pubweb.push

import ai.pubweb.analytics.AnalyticsEngine
import ai.pubweb.analytics.AppInfo
import ai.pubweb.analytics.BackgroundTime
import ai.pubweb.analytics.Disk
import ai.pubweb.analytics.PushView
import ai.pubweb.analytics.TransportResponse
import java.io.File
import ai.pubweb.analytics.Cancellable as AnalyticsCancellable
import ai.pubweb.analytics.Transport as AnalyticsTransport
import ai.pubweb.analytics.Worker as AnalyticsWorker

/**
 * PubWeb Analytics' own engine on a phone of the tests, so that the wire recording keeps the batch analytics really sends
 * for the tap's `notification_open` (CONTRACT.md, Payload), as the iOS tests do. The call is the one `PushBridge` makes.
 * Nothing leaves the machine: the transport keeps the bodies and answers 202, and no timer runs.
 */
internal class AnalyticsRecording(key: String, endpoint: String, install: String) {
    /** One thread, the caller's: a task given while another runs waits for it. */
    private class Inline : AnalyticsWorker {
        private val tasks = ArrayDeque<() -> Unit>()
        private var running = false

        override fun execute(task: () -> Unit) {
            tasks.addLast(task)
            if (running) return
            running = true
            try {
                while (tasks.isNotEmpty()) tasks.removeFirst()()
            } finally {
                running = false
            }
        }

        override fun schedule(delayMs: Long, task: () -> Unit): AnalyticsCancellable = AnalyticsCancellable {}
    }

    private val bodies = mutableListOf<String>()
    private val engine: AnalyticsEngine

    init {
        // Analytics' folder with the push library's install in it, as on a phone where both run.
        val folder = Lab.newDirectory()
        File(folder, "install_id").writeText(install)
        val app = AppInfo("com.acme.shop", "3.4.1", "341", "14", "Pixel", "phone", "pt-BR", "America/Sao_Paulo")
        engine = AnalyticsEngine(
            disk = Disk { folder },
            transport = object : AnalyticsTransport {
                override fun post(url: String, body: String, userAgent: String, begin: (() -> Unit) -> Boolean): TransportResponse? =
                    if (begin { bodies += body }) TransportResponse(202, null) else null
            },
            state = Inline(),
            network = Inline(),
            background = object : BackgroundTime {
                override fun begin() = Unit
                override fun end() = Unit
            },
            readApp = { app },
            inMainProcess = { true },
            clock = { WALL_START },
            elapsed = { WALL_START },
            push = PushView(),
        )
        engine.configure(key, endpoint)
        engine.start()
        engine.noteForeground()
    }

    val installId: String get() = engine.installId

    /** What `PushBridge.notificationOpened(campaign, delivery)` does. */
    fun notificationOpened(campaign: String, delivery: String) = engine.notificationOpened(campaign, delivery)

    /** Sends what is queued and returns the one batch. */
    fun batch(): String {
        engine.flush()
        return bodies.single()
    }
}
