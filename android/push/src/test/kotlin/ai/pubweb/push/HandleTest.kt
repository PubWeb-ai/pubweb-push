package ai.pubweb.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Drawing a PubWeb data message, `handle` (CONTRACT.md, Payload; Opt-out, What the person sees). */
class HandleTest {
    private val blocked = Platform(enabled = true, channelBlocked = true, granted = true, asksAtRuntime = true)
    private val off = Platform(enabled = false, channelBlocked = false, granted = true, asksAtRuntime = true)

    @Test
    fun `should draw a PubWeb message on the app's channel when it exists, with its icon, color and the push`() {
        val lab = Lab()
        lab.system.channels += "news"
        val engine = lab.process()
        engine.configure(PubWebPush.Options(smallIcon = 7, color = 0x00FF8800, channelId = "news"))
        engine.setAddress(FID, fid = true)
        assertTrue(engine.handle(lab.message(l = "https://example.test/promo")))
        val notice = lab.system.notices.single()
        assertEquals("news", notice.channel)
        assertEquals("Sale" to "Today only", notice.title to notice.body)
        assertEquals(7 to 0x00FF8800, notice.smallIcon to notice.color)
        assertEquals(null, notice.openActivity)
        assertEquals(Push(DELIVERY, CAMPAIGN, SIGNATURE, "https://example.test/promo"), notice.push)
        assertEquals(0, lab.system.ownChannelMade)
    }

    @Test
    fun `should draw on its own channel, made at the first push it draws, when the app's channel is missing or unnamed`() {
        for (options in listOf(PubWebPush.Options(channelId = "news"), PubWebPush.Options())) {
            val lab = Lab()
            val engine = lab.launched().apply { configure(options) }
            assertEquals(0, lab.system.ownChannelMade)
            assertTrue(engine.handle(lab.message()))
            assertTrue(engine.handle(lab.message(d = OTHER_DELIVERY)))
            assertEquals(listOf(OWN_CHANNEL_ID, OWN_CHANNEL_ID), lab.system.notices.map { it.channel })
            // Made again each time: the name follows the app's resource.
            assertEquals(2, lab.system.ownChannelMade)
            assertEquals(listOf(0, 0), lab.system.notices.map { it.smallIcon })
        }
    }

    @Test
    fun `should leave a message that is not PubWeb's untouched`() {
        val lab = Lab()
        val engine = lab.launched()
        val foreign = listOf(
            emptyMap(),
            mapOf("title" to "Hi", "body" to "Not ours"),
            mapOf("pw" to "", "title" to "Hi", "body" to "x"),
            mapOf("pw" to "{}", "title" to "Hi", "body" to "x"),
            mapOf("pw" to """{"c":"$CAMPAIGN","t":"$SIGNATURE"}""", "title" to "Hi", "body" to "x"),
            mapOf("pw" to """{"d":7}""", "title" to "Hi", "body" to "x"),
            mapOf("pw" to """{"d":null}""", "title" to "Hi", "body" to "x"),
            mapOf("pw" to """["$DELIVERY"]""", "title" to "Hi", "body" to "x"),
            mapOf("pw" to "\"$DELIVERY\"", "title" to "Hi", "body" to "x"),
            mapOf("pw" to """{"d":"$DELIVERY"""", "title" to "Hi", "body" to "x"),
            mapOf("pw" to """{"d":"$DELIVERY"} {}""", "title" to "Hi", "body" to "x"),
            mapOf("other" to """{"d":"$DELIVERY"}""", "title" to "Hi", "body" to "x"),
        )
        for (data in foreign) assertFalse(data.toString(), engine.handle(data))
        assertTrue(lab.system.notices.isEmpty())
        assertEquals(0, lab.system.ownChannelMade)
        assertTrue(lab.analytics.interactions.isEmpty())
    }

    @Test
    fun `should take a PubWeb message with keys it does not know, and a test push that carries d only`() {
        val lab = Lab()
        val engine = lab.launched()
        assertTrue(engine.handle(mapOf("pw" to """{"d":"not-a-uuid","x":{"y":[1,2.5e3,true,null]}}""", "title" to "T", "body" to "B")))
        assertTrue(engine.handle(lab.message(c = null, t = null, d = OTHER_DELIVERY)))
        assertEquals(listOf("not-a-uuid", OTHER_DELIVERY), lab.system.notices.map { it.push.delivery })
    }

    @Test
    fun `should draw nothing and still return true while pushOptOut is in force, also in a process that read no file`() {
        val lab = Lab()
        val engine = lab.launched()
        engine.pushOptOut()
        assertTrue(engine.handle(lab.message()))
        assertTrue(lab.system.notices.isEmpty())
        // Another process, never configured: the file says it.
        val other = lab.process()
        assertTrue(other.handle(lab.message()))
        assertTrue(lab.system.notices.isEmpty())
    }

    @Test
    fun `should read pushOptIn of this process above a push_opted_out it could not delete yet`() {
        val lab = Lab()
        lab.launched()
        lab.file(Files.OPTED_OUT).createNewFile()
        val engine = lab.process()
        assertTrue(engine.handle(lab.message()))
        assertTrue(lab.system.notices.isEmpty())
        engine.pushOptIn()
        lab.file(Files.OPTED_OUT).createNewFile()
        assertTrue(engine.handle(lab.message()))
        assertEquals(1, lab.system.notices.size)
    }

    @Test
    fun `should draw nothing and still return true while PubWeb optOut is in force`() {
        val lab = Lab()
        val engine = lab.launched()
        lab.analytics.optOut()
        assertTrue(engine.handle(lab.message()))
        assertTrue(lab.system.notices.isEmpty())
    }

    /** A process where analytics has not read its opt-out (it is not started there): the main process's files tell. */
    @Test
    fun `should draw nothing after an analytics opt-out that this process cannot read from analytics`() {
        val lab = Lab()
        lab.analytics.answer = { call -> if (call.path == Wire.UNREGISTER) null else Answer(202, null) }
        lab.launched()
        lab.analytics.optOut()
        assertTrue(lab.file(Files.OUTBOX).exists())
        val woken = lab.process()
        lab.analytics.isOptedOut = false
        woken.configure(PubWebPush.Options())
        assertTrue(woken.handle(lab.message()))
        assertTrue(lab.system.notices.isEmpty())

        // Once the unregister is accepted, no register is left on the device: still nothing.
        lab.analytics.answer = { Answer(202, null) }
        lab.analytics.isOptedOut = true
        lab.process().configure(PubWebPush.Options())
        assertFalse(lab.file(Files.OUTBOX).exists())
        assertFalse(lab.file(Files.REGISTERED).exists())
        val later = lab.process()
        lab.analytics.isOptedOut = false
        assertTrue(later.handle(lab.message()))
        assertTrue(lab.system.notices.isEmpty())
    }

    @Test
    fun `should draw again once a register left after an opt-in`() {
        val lab = Lab()
        val engine = lab.launched()
        engine.pushOptOut()
        assertTrue(engine.handle(lab.message()))
        engine.pushOptIn()
        assertTrue(engine.handle(lab.message()))
        assertEquals(1, lab.system.notices.size)
    }

    /** pushOptIn() drops only the current install's unregister: an older install's may wait, on a 404, for 30 processes. */
    @Test
    fun `should draw after pushOptIn while the unregister of an older install still waits`() {
        val lab = Lab()
        val engine = lab.launched()
        val old = lab.analytics.installId!!
        lab.analytics.answer = { call ->
            when {
                call.path == Wire.UNREGISTER -> Answer(404, null)
                call.install != old -> Answer(409, null)
                else -> Answer(202, null)
            }
        }
        val new = lab.analytics.reset()!!
        assertTrue(lab.file(Files.PREVIOUS).readText().contains(old))
        engine.pushOptOut()
        // The 409 of the new install's register is waiting its backoff; the unregisters go after it.
        lab.advance(1_000)
        assertEquals(setOf(old, new), lab.analytics.unregisters.map { it.install }.toSet())
        assertTrue(engine.handle(lab.message()))
        assertTrue(lab.system.notices.isEmpty())
        engine.pushOptIn()
        val outbox = lab.file(Files.OUTBOX).readText()
        assertTrue(outbox.contains(old))
        assertFalse(outbox.contains(new))
        assertTrue(lab.file(Files.REGISTERED).readText().contains(new))
        assertTrue(engine.handle(lab.message()))
        assertEquals(1, lab.system.notices.size)
    }

    @Test
    fun `should draw nothing on a phone where no register left`() {
        val lab = Lab()
        val engine = lab.process()
        engine.configure(PubWebPush.Options())
        assertTrue(engine.handle(lab.message()))
        assertTrue(lab.system.notices.isEmpty())
        assertFalse(lab.folder.exists())
    }

    @Test
    fun `should draw nothing while the permission is not authorized, and make no channel then`() {
        for (platform in listOf(NOT_ASKED, off, blocked)) {
            val lab = Lab()
            val engine = lab.launched()
            lab.system.platform = platform
            assertTrue(engine.handle(lab.message()))
            assertTrue(lab.system.notices.isEmpty())
            assertEquals(0, lab.system.ownChannelMade)
        }
    }

    @Test
    fun `should draw nothing when the title or the body is missing`() {
        val lab = Lab()
        val engine = lab.launched()
        for (data in listOf(lab.message(title = null), lab.message(body = null), lab.message(title = ""), lab.message(body = " "))) {
            assertTrue(engine.handle(data))
        }
        assertTrue(lab.system.notices.isEmpty())
    }

    @Test
    fun `should draw nothing while its folder cannot be read`() {
        val lab = Lab()
        lab.launched()
        val engine = lab.process()
        lab.system.unlocked = false
        assertTrue(engine.handle(lab.message()))
        assertTrue(lab.system.notices.isEmpty())
    }

    @Test
    fun `should draw in another process of the app, from what the main one wrote, and send nothing there`() {
        val lab = Lab()
        lab.launched()
        val other = lab.process()
        lab.analytics.mainProcess = false
        other.configure(PubWebPush.Options())
        assertTrue(other.handle(lab.message()))
        assertEquals(1, lab.system.notices.size)
        assertTrue(lab.analytics.calls.isEmpty())
        // The tap's key, made at that first push: drawing writes nothing else.
        assertEquals(setOf(Files.REGISTERED, Files.TAP_KEY), lab.folder.list()!!.toSet())
    }

    @Test
    fun `should draw before it returns on Firebase's thread, and on its own thread when called on the main one`() {
        val lab = Lab()
        val engine = lab.launched()
        lab.work.held = true
        assertTrue(engine.handle(lab.message()))
        assertEquals(1, lab.system.notices.size)
        lab.system.onMainThread = true
        assertTrue(engine.handle(lab.message(d = OTHER_DELIVERY)))
        assertEquals(1, lab.system.notices.size)
        lab.work.release()
        assertEquals(2, lab.system.notices.size)
    }

    @Test
    fun `should draw with the options of the first configure, before the library's thread has taken them`() {
        val lab = Lab()
        lab.launched()
        lab.system.channels += "news"
        val engine = lab.process()
        lab.work.held = true
        engine.configure(PubWebPush.Options(channelId = "news", smallIcon = 3))
        engine.configure(PubWebPush.Options(channelId = "other"))
        assertTrue(engine.handle(lab.message()))
        assertEquals("news" to 3, lab.system.notices.single().let { it.channel to it.smallIcon })
    }

    @Test
    fun `should never write the title or the body`() {
        val lab = Lab()
        lab.analytics.answer = { call -> if (call.path == Wire.INTERACTION) null else Answer(202, null) }
        val engine = lab.launched()
        engine.handle(lab.message(title = "Secret title", body = "Secret body"))
        val notice = lab.system.notices.single()
        engine.notificationOpened(notice.push, notice.proof)
        val written = lab.folder.listFiles()!!.joinToString { it.name + "=" + it.readText() }
        assertTrue(written, written.contains(DELIVERY))
        assertFalse(written, written.contains("Secret"))
    }
}
