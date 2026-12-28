package ai.pubweb.push

import ai.pubweb.push.PubWebPush.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the library registers (CONTRACT.md, When the library registers; Identity). */
class RegisterTest {
    private val denied = Platform(enabled = false, channelBlocked = false, granted = true, asksAtRuntime = true)

    @Test
    fun `should register once per launch as soon as everything holds`() {
        val lab = Lab()
        val engine = lab.launched()
        val register = lab.analytics.registers.single()
        assertEquals(REGISTER_URL, register.url)
        assertEquals(FID, field(register.body, "address"))
        assertEquals("fcm_fid", field(register.body, "address_type"))
        assertEquals("authorized", field(register.body, "permission"))
        assertEquals(lab.analytics.installId, register.install)
        assertEquals(Status.REGISTERED, engine.status)
        lab.system.comeBack()
        lab.analytics.told()
        assertEquals(1, lab.analytics.calls.size)
    }

    @Test
    fun `should register again in the next launch with nothing changed`() {
        val lab = Lab()
        lab.launched()
        lab.launched()
        assertEquals(1, lab.analytics.registers.size)
        assertEquals(lab.analytics.installId, lab.analytics.registers.single().install)
    }

    @Test
    fun `should register again when a foreground finds another permission`() {
        val lab = Lab()
        lab.launched()
        lab.system.platform = denied
        lab.system.comeBack()
        assertEquals(listOf("authorized", "denied"), lab.analytics.registers.map { field(it.body, "permission") })
        lab.system.comeBack()
        assertEquals(2, lab.analytics.registers.size)
    }

    @Test
    fun `should register again when the address changes, and not for the same one`() {
        val lab = Lab()
        val engine = lab.launched()
        engine.setAddress(FID, fid = true)
        engine.setAddress("fid-0002-test", fid = true)
        assertEquals(listOf(FID, "fid-0002-test"), lab.analytics.registers.map { field(it.body, "address") })
    }

    @Test
    fun `should post a change of the marketing consent at once, and nothing for the same value`() {
        val lab = Lab()
        val engine = lab.launched()
        engine.setConsent(true)
        engine.setConsent(true)
        engine.setConsent(false)
        engine.setConsent(null)
        assertEquals(listOf("null", "true", "false", "null"), lab.analytics.registers.map { field(it.body, "marketing_consent") })
    }

    @Test
    fun `should send the permission whatever it is, not_determined included`() {
        val lab = Lab()
        lab.system.platform = NOT_ASKED
        lab.launched()
        assertEquals("not_determined", field(lab.analytics.registers.single().body, "permission"))
    }

    @Test
    fun `should build the body when it leaves, with the envelope of that moment`() {
        val lab = Lab()
        val engine = lab.process()
        engine.configure(PubWebPush.Options())
        lab.analytics.envelope = PIXEL.copy(locale = "en-US", timezone = "UTC", appVersion = "3.5.0")
        engine.setAddress(FID, fid = true)
        val body = lab.analytics.registers.single().body
        assertEquals(listOf("en-US", "UTC", "3.5.0"), listOf(field(body, "locale"), field(body, "timezone"), field(body, "app_version")))
    }

    @Test
    fun `should wait until analytics has started and the app has come to the screen`() {
        val lab = Lab()
        val engine = lab.process()
        lab.analytics.isStarted = false
        lab.analytics.cameToScreen = false
        engine.configure(PubWebPush.Options())
        engine.setAddress(FID, fid = true)
        assertEquals(Status.WAITING_FOR_ANALYTICS, engine.status)
        lab.analytics.start()
        assertTrue(lab.analytics.calls.isEmpty())
        lab.analytics.comeToScreen()
        assertEquals(1, lab.analytics.registers.size)
        assertEquals(Status.REGISTERED, engine.status)
    }

    @Test
    fun `should wait for analytics to describe the app and to have a key and an install`() {
        val lab = Lab()
        val engine = lab.process()
        lab.analytics.envelope = null
        lab.analytics.key = null
        lab.analytics.installId = null
        engine.configure(PubWebPush.Options())
        engine.setAddress(FID, fid = true)
        lab.analytics.key = KEY
        lab.analytics.told()
        lab.analytics.reset(newInstall())
        assertTrue(lab.analytics.calls.isEmpty())
        lab.analytics.envelope = PIXEL
        lab.analytics.told()
        assertEquals(1, lab.analytics.registers.size)
    }

    @Test
    fun `should send nothing before configure, and register at configure`() {
        val lab = Lab()
        val engine = lab.process()
        engine.setAddress(FID, fid = true)
        engine.setConsent(true)
        assertEquals(Status.NOT_CONFIGURED, engine.status)
        assertTrue(lab.analytics.calls.isEmpty())
        engine.configure(PubWebPush.Options())
        engine.configure(PubWebPush.Options())
        assertEquals("true", field(lab.analytics.registers.single().body, "marketing_consent"))
    }

    @Test
    fun `should register for the new install after reset, flush on its first 409 only, and keep the old one meanwhile`() {
        val lab = Lab()
        val engine = lab.launched()
        engine.setConsent(true)
        val old = lab.analytics.installId!!
        var refusals = 0
        lab.analytics.answer = { call -> if (call.install != old && refusals++ < 2) Answer(409, null) else Answer(202, null) }
        val new = lab.analytics.reset()!!
        assertEquals(1, lab.analytics.flushes)
        assertTrue(lab.file(Files.PREVIOUS).readText().contains(old))
        assertTrue(lab.file(Files.REGISTERED).readText().contains(new))
        assertEquals(Status.REGISTERING, engine.status)
        lab.advance(1_000)
        assertEquals(1, lab.analytics.flushes)
        lab.advance(2_000)
        val bodies = lab.analytics.registers.map { it.install to field(it.body, "marketing_consent") }
        assertEquals(listOf(old to "null", old to "true", new to "null", new to "null", new to "null"), bodies)
        assertFalse(lab.file(Files.PREVIOUS).exists())
        assertFalse(lab.file(Files.CONSENT).exists())
        assertEquals(Status.REGISTERED, engine.status)
    }

    /** Analytics shows the new id a moment before its hook reaches the library: the old consent never goes with it. */
    @Test
    fun `should send no register for a new install until its change is heard`() {
        val lab = Lab()
        val engine = lab.launched()
        engine.setConsent(true)
        val old = lab.analytics.installId!!
        val new = newInstall()
        lab.analytics.installId = new
        lab.analytics.told()
        lab.system.comeBack()
        assertEquals(listOf(old to "null", old to "true"), lab.analytics.registers.map { it.install to field(it.body, "marketing_consent") })
        lab.analytics.tellInstall(old, new)
        assertEquals(
            listOf(old to "null", old to "true", new to "null"),
            lab.analytics.registers.map { it.install to field(it.body, "marketing_consent") },
        )
        assertFalse(lab.file(Files.CONSENT).exists())
    }

    /** A reset() before analytics read its files is told as the id it ends, then the new one (analytics' PushBridge). */
    @Test
    fun `should forget the consent when the id read and the reset come in two calls`() {
        val lab = Lab()
        lab.launched().setConsent(true)
        val old = lab.analytics.installId!!
        val engine = lab.process()
        val new = newInstall()
        lab.analytics.installId = null
        engine.configure(PubWebPush.Options())
        engine.setAddress(FID, fid = true)
        lab.analytics.installId = new
        lab.analytics.tellInstall(null, old)
        assertTrue(lab.analytics.calls.isEmpty())
        lab.analytics.tellInstall(old, new)
        assertEquals(listOf(new to "null"), lab.analytics.registers.map { it.install to field(it.body, "marketing_consent") })
    }

    @Test
    fun `should flush again on the first 409 of the next launch`() {
        val lab = Lab()
        lab.analytics.answer = { Answer(409, null) }
        lab.launched()
        lab.advance(1_000)
        assertEquals(1, lab.analytics.flushes)
        lab.launched()
        assertEquals(1, lab.analytics.flushes)
    }

    @Test
    fun `should treat an install change it was not told about as a reset`() {
        val lab = Lab()
        lab.launched()
        val old = lab.analytics.installId!!
        lab.analytics.installId = newInstall()
        lab.launched()
        assertTrue(lab.file(Files.REGISTERED).readText().contains(lab.analytics.installId!!))
        // The new install's register was accepted: the address is its own.
        assertFalse(lab.file(Files.PREVIOUS).exists())
        assertFalse(lab.analytics.registers.any { it.install == old })
    }

    @Test
    fun `should register again after pushOptIn`() {
        val lab = Lab()
        val engine = lab.launched()
        engine.pushOptOut()
        engine.pushOptIn()
        assertEquals(listOf(Wire.REGISTER, Wire.UNREGISTER, Wire.REGISTER), lab.analytics.calls.map { it.path })
        assertEquals(Status.REGISTERED, engine.status)
    }

    @Test
    fun `should keep the FID once one came, whatever token follows`() {
        val lab = Lab()
        val engine = lab.launched()
        engine.setAddress("token-0001", fid = false)
        assertEquals(1, lab.analytics.registers.size)
        assertEquals("fcm_fid", field(lab.analytics.registers.single().body, "address_type"))
    }

    @Test
    fun `should replace a token with the FID that comes after it`() {
        val lab = Lab()
        val engine = lab.process()
        engine.configure(PubWebPush.Options())
        engine.setAddress("token-0001", fid = false)
        engine.setAddress(FID, fid = true)
        engine.setAddress("token-0002", fid = false)
        assertEquals(
            listOf("token-0001" to "fcm_token", FID to "fcm_fid"),
            lab.analytics.registers.map { field(it.body, "address") to field(it.body, "address_type") },
        )
    }

    @Test
    fun `should send a token Firebase gives when the app has not turned FIDs on`() {
        val lab = Lab()
        val engine = lab.process()
        lab.provider.token = "token-0001"
        engine.configure(PubWebPush.Options())
        assertEquals("token-0001" to "fcm_token", lab.analytics.registers.single().body.let { field(it, "address") to field(it, "address_type") })
    }

    @Test
    fun `should ask Firebase once a launch, only when the address is all a register waits for`() {
        val lab = Lab()
        val engine = lab.process()
        lab.analytics.isStarted = false
        engine.configure(PubWebPush.Options())
        assertEquals(0, lab.provider.asks)
        lab.analytics.start()
        lab.analytics.told()
        assertEquals(1, lab.provider.asks)
        assertEquals(Status.NO_ADDRESS, engine.status)
        // No address came: the next foreground asks again.
        lab.system.comeBack()
        assertEquals(2, lab.provider.asks)
        engine.setAddress(FID, fid = true)
        lab.system.comeBack()
        assertEquals(2, lab.provider.asks)
    }

    @Test
    fun `should not ask Firebase while either opt-out is in force`() {
        val lab = Lab()
        val engine = lab.process()
        engine.pushOptOut()
        engine.configure(PubWebPush.Options())
        assertEquals(0, lab.provider.asks)
        engine.pushOptIn()
        assertEquals(1, lab.provider.asks)
    }

    @Test
    fun `should register and send nothing in a process that is not the main one`() {
        val lab = Lab()
        val engine = lab.process()
        lab.analytics.mainProcess = false
        engine.configure(PubWebPush.Options())
        engine.setAddress(FID, fid = true)
        engine.setConsent(true)
        lab.system.comeBack()
        assertTrue(lab.analytics.calls.isEmpty())
        assertFalse(lab.analytics.watched)
        assertEquals(0, lab.provider.asks)
        assertEquals(Status.WAITING_FOR_ANALYTICS, engine.status)
        // The person's own choices still reach the disk; the main process sends what they owe.
        engine.pushOptOut()
        assertEquals(setOf(Files.CONSENT, Files.OPTED_OUT), lab.folder.list()!!.toSet())
    }

    @Test
    fun `should say what it is doing`() {
        val lab = Lab()
        val engine = lab.process()
        assertEquals(Status.NOT_CONFIGURED, engine.status)
        engine.configure(PubWebPush.Options())
        assertEquals(Status.NO_ADDRESS, engine.status)
        lab.net.held = true
        engine.setAddress(FID, fid = true)
        assertEquals(Status.REGISTERING, engine.status)
        lab.net.release()
        assertEquals(Status.REGISTERED, engine.status)
        assertEquals(lab.analytics.installId, engine.installId)
        lab.analytics.optOut()
        assertEquals(Status.ANALYTICS_OPTED_OUT, engine.status)
        lab.analytics.optIn()
        engine.pushOptOut()
        assertEquals(Status.PUSH_OPTED_OUT, engine.status)
    }

    @Test
    fun `should hold the address in memory only`() {
        val lab = Lab()
        val engine = lab.launched()
        engine.setConsent(true)
        engine.pushOptOut()
        lab.analytics.answer = { null }
        engine.pushOptIn()
        val written = lab.folder.listFiles()!!.joinToString { it.name + "=" + it.readText() }
        assertFalse(written, written.contains(FID))
        assertTrue(written, written.contains(Files.REGISTERED))
    }
}
