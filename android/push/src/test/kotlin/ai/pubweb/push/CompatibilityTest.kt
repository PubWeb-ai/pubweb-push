package ai.pubweb.push

import ai.pubweb.analytics.PubWeb
import ai.pubweb.analytics.PubWebPushSpi
import ai.pubweb.analytics.PushBridge
import ai.pubweb.push.PubWebPush.Status
import android.app.Activity
import android.app.Application
import android.content.Intent
import com.google.firebase.messaging.RemoteMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Stand for the Firebase Messaging classes of 25.1.0 and later, and of the versions before it. */
class NewMessaging {
    fun register(): Any? = null
}

class NewService {
    fun onRegistered(installationId: String) = Unit
}

class OldMessaging {
    fun getToken(): Any? = null
}

class OldService {
    fun onNewToken(token: String) = Unit
}

/** PubWeb Analytics 0.1.x: the bridge class is not there, so touching any of it throws. */
private class AbsentAnalytics : Analytics {
    var levelReads = 0
    var touches = 0

    private fun missing(): Nothing {
        touches += 1
        throw NoClassDefFoundError("ai/pubweb/analytics/PushBridge")
    }

    override val level: Int
        get() {
            levelReads += 1
            throw NoClassDefFoundError("ai/pubweb/analytics/PushBridge")
        }
    override val installId: String? get() = missing()
    override val isOptedOut: Boolean get() = missing()
    override val key: String? get() = missing()
    override val endpoint: String get() = missing()
    override val isConfigured: Boolean get() = missing()
    override val isStarted: Boolean get() = missing()
    override val cameToScreen: Boolean get() = missing()
    override val envelope: Envelope? get() = missing()
    override fun flush() = missing()
    override fun notificationOpened(campaign: String, delivery: String) = missing()
    override fun watch(optOut: (Boolean) -> Unit, install: (String?, String?) -> Unit, state: () -> Unit) = missing()
    override fun isMainProcess(): Boolean = missing()
    override fun post(url: String, body: String, begin: (() -> Unit) -> Boolean): Answer? = missing()
}

/** CONTRACT.md, Versions and Status: what the library needs around it. */
class CompatibilityTest {
    @Test
    fun `should send nothing, touch nothing of analytics and say incompatible below level 1, with one log line`() {
        val lab = Lab()
        val absent = AbsentAnalytics()
        val engine = PushEngine(absent, lab.system, lab.provider, Files({ lab.folder }), lab.work, lab.net)
        engine.configure(PubWebPush.Options())
        engine.configure(PubWebPush.Options())
        engine.setAddress(FID, fid = true)
        engine.setConsent(true)
        engine.requestPermission(Activity()) {}
        engine.noteForeground()
        engine.pushOptOut()
        engine.pushOptIn()
        assertEquals(Status.INCOMPATIBLE, engine.status)
        assertNull(engine.installId)
        assertEquals(listOf("PubWebPush 0.2.1 needs PubWeb Analytics 0.2.0 or later"), lab.system.logs)
        assertEquals(1, absent.levelReads)
        assertEquals(0, absent.touches)
        assertEquals(0, lab.provider.asks)
        assertTrue(lab.system.foreground == null)
    }

    @Test
    fun `should say incompatible when analytics has the bridge at level 0`() {
        val lab = Lab()
        val engine = lab.process()
        lab.analytics.levelOrThrow = { 0 }
        engine.configure(PubWebPush.Options())
        engine.setAddress(FID, fid = true)
        assertEquals(Status.INCOMPATIBLE, engine.status)
        assertTrue(lab.analytics.calls.isEmpty())
        assertFalse(lab.analytics.watched)
        assertEquals(1, lab.system.logs.size)
    }

    @Test
    fun `should say provider_missing and send nothing without firebase-messaging 25_1_0`() {
        val lab = Lab()
        lab.launched()
        lab.file(Files.OPTED_OUT).createNewFile()
        val engine = lab.process()
        lab.provider.available = false
        engine.configure(PubWebPush.Options())
        engine.setAddress(FID, fid = true)
        lab.analytics.optOut()
        assertEquals(Status.PROVIDER_MISSING, engine.status)
        assertTrue(lab.analytics.calls.isEmpty())
        assertEquals(listOf("PubWebPush 0.2.1 needs firebase-messaging 25.1.0 or later"), lab.system.logs)
    }

    @Test
    fun `should find Firebase Messaging 25_1_0 by what it added, and nothing older or missing`() {
        assertTrue(Probe.supports({ NewMessaging::class.java }, { NewService::class.java }))
        assertFalse(Probe.supports({ OldMessaging::class.java }, { NewService::class.java }))
        assertFalse(Probe.supports({ NewMessaging::class.java }, { OldService::class.java }))
        assertFalse(Probe.supports({ throw NoClassDefFoundError("com/google/firebase/messaging/FirebaseMessaging") }, { NewService::class.java }))
    }

    @Test
    fun `should find no Firebase in these tests without crashing, through the real probe`() {
        // firebase-messaging is compileOnly: it is not on the test runtime classpath, as in an app that lacks it.
        assertFalse(FirebaseProvider.available)
        assertEquals(Status.PROVIDER_MISSING, PubWebPush.status)
    }

    @Test
    fun `should take every call with nulls, return at once and never throw`() {
        PubWebPush.configure(null)
        PubWebPush.configure(null, null)
        PubWebPush.onNewToken(null, null)
        PubWebPush.onRegistered(null, FID)
        PubWebPush.requestPushPermission(null, null)
        PubWebPush.pushOptOut(null)
        PubWebPush.pushOptIn(null)
        PubWebPush.setPushMarketingConsent(null, true)
        // These name RemoteMessage, which is not on this classpath, as in an app without Firebase.
        assertFalse(PubWebPush.handle(null, null))
        assertFalse(PubWebPush.isPubWebNotification(null as RemoteMessage?))
        assertFalse(PubWebPush.isPubWebNotification(null as Intent?))
        assertFalse(PubWebPush.isPubWebNotification(Intent()))
        assertNull(PubWebPush.notificationOpened(null, null))
        assertNull(PubWebPush.notificationOpened(null, Intent()))
        assertNull(PubWebPush.installId)
        assertEquals(Status.PROVIDER_MISSING, PubWebPush.status)
    }

    @Test
    fun `should name its version and the contract's status ids`() {
        assertEquals("0.2.1", PubWebPush.VERSION)
        assertEquals(
            listOf(
                "incompatible", "provider_missing", "not_configured", "analytics_opted_out", "push_opted_out",
                "waiting_for_analytics", "no_address", "refused", "registering", "registered",
            ),
            Status.entries.map { it.id },
        )
    }

    @OptIn(PubWebPushSpi::class)
    @Test
    fun `should read analytics 0_3_0 through its real bridge`() {
        val live = LiveAnalytics(Application())
        assertEquals(2, live.level)
        assertEquals(2, LiveAnalytics.bridgeLevel())
        // Level 2: the open goes to analytics' own call, which records nothing before analytics has started.
        live.notificationOpened(CAMPAIGN, DELIVERY)
        var states = 0
        live.watch({}, { _, _ -> }, { states += 1 })
        try {
            PubWeb.configure(KEY, PubWeb.Options(endpoint = "http://127.0.0.1:8080/api/sdk/batch"))
            assertEquals(1, states)
            assertEquals(KEY, live.key)
            assertEquals("http://127.0.0.1:8080/api/sdk/batch", live.endpoint)
            assertEquals("http://127.0.0.1:8080/api/sdk/push/register", Wire.endpoint(live.endpoint, Wire.REGISTER))
            assertTrue(live.isConfigured)
            assertFalse(live.isStarted || live.cameToScreen || live.isOptedOut)
            assertNull(live.installId)
            assertNull(live.envelope)
            assertTrue(live.isMainProcess())
        } finally {
            PushBridge.onOptOutChanged = null
            PushBridge.onInstallChanged = null
            PushBridge.onStateChanged = null
            PubWeb.configure(null)
        }
    }
}
