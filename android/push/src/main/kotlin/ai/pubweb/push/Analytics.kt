@file:OptIn(PubWebPushSpi::class)

package ai.pubweb.push

import ai.pubweb.analytics.PubWebPushSpi
import ai.pubweb.analytics.PushBridge
import android.content.Context

/**
 * What this library reads from PubWeb Analytics while the app runs. Every read answers at once, from any thread. Nothing
 * here may be touched before [level] said 1 or more: below it the bridge does not exist.
 */
internal interface Analytics {
    /** Push support level of the analytics library in the app. 0 when it has none. */
    val level: Int
    val installId: String?
    /** Counts a `PubWeb.optOut()` from the moment it is called. */
    val isOptedOut: Boolean
    val key: String?
    val endpoint: String
    val isConfigured: Boolean
    val isStarted: Boolean
    val cameToScreen: Boolean
    val envelope: Envelope?
    fun flush()

    /** Records analytics' `notification_open` for a counted tap, with the push's campaign and delivery (contract, Payload). */
    fun notificationOpened(campaign: String, delivery: String)

    /** [optOut] runs on the thread of `PubWeb.optOut()` / `optIn()`, before it returns; the others on analytics' thread. */
    fun watch(optOut: (Boolean) -> Unit, install: (String?, String?) -> Unit, state: () -> Unit)

    fun isMainProcess(): Boolean

    /**
     * One POST through analytics' own connection, with its user agent: no cookie, no cache, no redirect. [begin] gets the
     * step that starts the request and runs it, or returns false. Null: no answer (no network, or cut). Blocks.
     */
    fun post(url: String, body: String, begin: (() -> Unit) -> Boolean): Answer?
}

/** The PubWeb Analytics of the app, through its `PushBridge`. */
internal class LiveAnalytics(private val context: Context) : Analytics {
    override val level: Int get() = bridgeLevel()
    override val installId: String? get() = PushBridge.installId
    override val isOptedOut: Boolean get() = PushBridge.isOptedOut
    override val key: String? get() = PushBridge.key
    override val endpoint: String get() = PushBridge.endpoint
    override val isConfigured: Boolean get() = PushBridge.isConfigured
    override val isStarted: Boolean get() = PushBridge.isStarted
    override val cameToScreen: Boolean get() = PushBridge.cameToScreen

    override val envelope: Envelope?
        get() = PushBridge.envelope?.let { Envelope(it.appVersion, it.osVersion, it.lang, it.tz, it.deviceType) }

    override fun flush() = PushBridge.flush()

    /**
     * Through the bridge's own call, from level 2 (analytics 0.3.0). Below it (an app that forced analytics 0.2.0) nothing
     * is recorded, never `PubWeb.notificationOpened()`, which is the app's own for notifications PubWeb did not send; the
     * open still counts through `push/interaction`.
     */
    override fun notificationOpened(campaign: String, delivery: String) {
        if (bridgeLevel() < OPEN_LEVEL) return
        try {
            PushBridge.notificationOpened(campaign, delivery)
        } catch (_: LinkageError) {
            // A bridge that says level 2 and lacks the call: nothing to record.
        }
    }

    override fun watch(optOut: (Boolean) -> Unit, install: (String?, String?) -> Unit, state: () -> Unit) {
        // Set first, then read: a hook hears only what changes after it is set.
        PushBridge.onOptOutChanged = optOut
        PushBridge.onInstallChanged = install
        PushBridge.onStateChanged = state
    }

    override fun isMainProcess(): Boolean = PushBridge.isMainProcess(context)

    override fun post(url: String, body: String, begin: (() -> Unit) -> Boolean): Answer? =
        PushBridge.post(url, body, PushBridge.userAgent(context), begin)?.let { Answer(it.code, it.retryAfterMs) }

    companion object {
        /** The bridge level whose `notificationOpened(campaign, delivery)` records `notification_open`. */
        const val OPEN_LEVEL = 2

        /** PubWeb Analytics 0.1.x has no `PushBridge` class at all: that is level 0, never a crash. */
        fun bridgeLevel(): Int = try {
            PushBridge.level
        } catch (_: LinkageError) {
            0
        } catch (_: Exception) {
            0
        }

        /** Only after [bridgeLevel] said 1 or more. */
        fun installIdOrNull(): String? = PushBridge.installId
    }
}
