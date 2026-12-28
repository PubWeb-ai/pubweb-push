package ai.pubweb.push

import ai.pubweb.push.PubWebPush.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** CONTRACT.md, Opt-out and Delivery: what goes after an opt-out, and in which order. */
class OptOutTest {
    private fun Lab.waitingUnregisters(): List<Unregister> = Files({ folder }).read().outbox

    @Test
    fun `should start no register after pushOptOut returns, and send the unregister`() {
        val lab = Lab()
        val engine = lab.launched()
        // A change is on its way to the network when the person opts out.
        lab.net.held = true
        engine.setConsent(true)
        engine.pushOptOut()
        lab.net.release()
        assertEquals(listOf(Wire.REGISTER, Wire.UNREGISTER), lab.analytics.calls.map { it.path })
        assertEquals(lab.analytics.installId, lab.analytics.unregisters.single().install)
        assertEquals(Status.PUSH_OPTED_OUT, engine.status)
        // The cut register is not retried, nor counted as a failure; it never started, so it owes no second unregister.
        assertTrue(lab.waits.isEmpty())
        engine.setConsent(false)
        lab.system.comeBack()
        lab.advance(600_000)
        assertEquals(2, lab.analytics.calls.size)
    }

    @Test
    fun `should start no register after PubWeb optOut returns, and send the unregister`() {
        val lab = Lab()
        val engine = lab.launched()
        lab.net.held = true
        engine.setConsent(true)
        lab.analytics.optOut()
        lab.net.release()
        assertEquals(listOf(Wire.REGISTER, Wire.UNREGISTER), lab.analytics.calls.map { it.path })
        assertEquals(Status.ANALYTICS_OPTED_OUT, engine.status)
    }

    /** The body is out; the opt-out comes while the answer is awaited, and the answer never arrives. */
    private fun Lab.cutRegister(): PushEngine {
        val engine = process()
        engine.configure(PubWebPush.Options())
        analytics.answer = { call ->
            if (call.path == Wire.REGISTER) {
                engine.pushOptOut()
                null
            } else {
                Answer(202, null)
            }
        }
        engine.setAddress(FID, fid = true)
        return engine
    }

    @Test
    fun `should undo a register cut under way with two unregisters, the second 60 s later, and no more`() {
        val lab = Lab()
        val engine = lab.cutRegister()
        assertEquals(listOf(Wire.REGISTER, Wire.UNREGISTER), lab.analytics.calls.map { it.path })
        // No backoff: only the wait of the second unregister. The register's bytes may reach PubWeb after the first one.
        assertEquals(listOf(PushEngine.CUT_REGISTER_DELAY_MS), lab.waits)
        assertTrue(lab.file(Files.REGISTERED).exists())
        assertEquals(1, lab.waitingUnregisters().size)
        lab.system.comeBack()
        lab.advance(PushEngine.CUT_REGISTER_DELAY_MS - 1)
        assertEquals(1, lab.analytics.unregisters.size)
        lab.advance(1)
        assertEquals(listOf(Wire.REGISTER, Wire.UNREGISTER, Wire.UNREGISTER), lab.analytics.calls.map { it.path })
        val install = lab.analytics.installId
        assertEquals(listOf(install, install), lab.analytics.unregisters.map { it.install })
        assertFalse(lab.file(Files.REGISTERED).exists())
        assertFalse(lab.file(Files.OUTBOX).exists())
        lab.advance(600_000)
        lab.system.comeBack()
        assertEquals(3, lab.analytics.calls.size)
        assertEquals(Status.PUSH_OPTED_OUT, engine.status)
        lab.analytics.answer = { Answer(202, null) }
        lab.launched()
        assertTrue(lab.analytics.calls.isEmpty())
    }

    @Test
    fun `should send exactly one unregister when no register is under way at the opt-out`() {
        for (analytics in listOf(true, false)) {
            val lab = Lab()
            val engine = lab.launched()
            if (analytics) lab.analytics.optOut() else engine.pushOptOut()
            assertTrue(lab.waits.isEmpty())
            lab.advance(600_000)
            lab.system.comeBack()
            assertEquals(listOf(Wire.REGISTER, Wire.UNREGISTER), lab.analytics.calls.map { it.path })
            assertFalse(lab.file(Files.REGISTERED).exists())
        }
    }

    @Test
    fun `should owe no second unregister when the cut register's answer came`() {
        for (code in listOf(202, 409, 404, 400)) {
            val lab = Lab()
            val engine = lab.process()
            engine.configure(PubWebPush.Options())
            lab.analytics.answer = { call ->
                if (call.path == Wire.REGISTER) engine.pushOptOut()
                Answer(if (call.path == Wire.REGISTER) code else 202, null)
            }
            engine.setAddress(FID, fid = true)
            lab.advance(600_000)
            assertEquals("$code", listOf(Wire.REGISTER, Wire.UNREGISTER), lab.analytics.calls.map { it.path })
        }
    }

    @Test
    fun `should send the second unregister of a cut register in the next process after a kill, once`() {
        val lab = Lab()
        lab.cutRegister()
        assertEquals(1, lab.analytics.unregisters.size)
        // Killed while it waits: the timer is gone, the entry is still in outbox.
        lab.analytics.answer = { Answer(202, null) }
        val next = lab.process()
        lab.analytics.key = null
        lab.analytics.isStarted = false
        next.configure(PubWebPush.Options())
        val unregister = lab.analytics.unregisters.single()
        assertEquals("""{"k":"$KEY","v":1,"install_id":"${lab.analytics.installId}"}""", unregister.body)
        assertFalse(lab.file(Files.OUTBOX).exists())
        assertFalse(lab.file(Files.REGISTERED).exists())
        lab.advance(600_000)
        assertEquals(1, lab.analytics.calls.size)
        lab.analytics.key = KEY
        lab.launched()
        assertTrue(lab.analytics.calls.isEmpty())
    }

    @Test
    fun `should drop the second unregister of a cut register on pushOptIn, and register`() {
        val lab = Lab()
        val engine = lab.cutRegister()
        lab.analytics.answer = { Answer(202, null) }
        engine.pushOptIn()
        lab.advance(600_000)
        assertEquals(listOf(Wire.REGISTER, Wire.UNREGISTER, Wire.REGISTER), lab.analytics.calls.map { it.path })
        assertEquals(Status.REGISTERED, engine.status)
    }

    @Test
    fun `should keep an unregister sent offline across a kill and send it in the next process`() {
        val lab = Lab()
        val engine = lab.launched()
        lab.analytics.answer = { null }
        engine.pushOptOut()
        assertEquals(1, lab.waitingUnregisters().size)
        // Killed: a new engine over the same folder, with the network back and analytics not even configured.
        lab.analytics.answer = { Answer(202, null) }
        val next = lab.process()
        lab.analytics.key = null
        lab.analytics.isStarted = false
        next.configure(PubWebPush.Options())
        val unregister = lab.analytics.unregisters.single()
        assertEquals(UNREGISTER_URL, unregister.url)
        assertEquals("""{"k":"$KEY","v":1,"install_id":"${lab.analytics.installId}"}""", unregister.body)
        assertFalse(lab.file(Files.OUTBOX).exists())
        assertFalse(lab.file(Files.REGISTERED).exists())
        assertTrue(lab.analytics.registers.isEmpty())
    }

    @Test
    fun `should send the unregister to the key and endpoint of its install`() {
        val lab = Lab()
        lab.analytics.endpoint = "http://127.0.0.1:8080/api/sdk/batch"
        val engine = lab.launched()
        lab.analytics.answer = { null }
        engine.pushOptOut()
        lab.analytics.answer = { Answer(202, null) }
        // The next launch is pointed at another server, with another key.
        lab.analytics.endpoint = BATCH
        lab.analytics.key = "Other123Other123Other123Other123"
        lab.launched()
        val unregister = lab.analytics.unregisters.single()
        assertEquals("http://127.0.0.1:8080/api/sdk/push/unregister", unregister.url)
        assertEquals(KEY, field(unregister.body, "k"))
    }

    @Test
    fun `should heal a registered install when an opt-out it did not see is in force`() {
        val lab = Lab()
        lab.launched()
        // Analytics was opted out while this library was not running.
        lab.analytics.isOptedOut = true
        lab.launched()
        assertEquals(listOf(Wire.UNREGISTER), lab.analytics.calls.map { it.path })
        assertFalse(lab.file(Files.REGISTERED).exists())
        // Settled: nothing more is sent.
        lab.launched()
        assertTrue(lab.analytics.calls.isEmpty())
    }

    @Test
    fun `should heal when push_opted_out exists and outbox was lost`() {
        val lab = Lab()
        lab.launched()
        lab.file(Files.OPTED_OUT).createNewFile()
        val engine = lab.launched()
        assertEquals(listOf(Wire.UNREGISTER), lab.analytics.calls.map { it.path })
        assertEquals(Status.PUSH_OPTED_OUT, engine.status)
    }

    @Test
    fun `should heal when analytics opts out after the files were read, on its hook`() {
        val lab = Lab()
        val engine = lab.launched()
        lab.analytics.optOut()
        assertEquals(listOf(Wire.REGISTER, Wire.UNREGISTER), lab.analytics.calls.map { it.path })
        lab.analytics.optOut()
        assertEquals(2, lab.analytics.calls.size)
        assertEquals(Status.ANALYTICS_OPTED_OUT, engine.status)
    }

    @Test
    fun `should unregister both installs, once each, when an opt-out comes while previous_install is there`() {
        val lab = Lab()
        val engine = lab.launched()
        val old = lab.analytics.installId!!
        lab.analytics.answer = { call -> if (call.path == Wire.REGISTER) Answer(409, null) else Answer(202, null) }
        val new = lab.analytics.reset()!!
        assertTrue(lab.file(Files.PREVIOUS).exists())
        engine.pushOptOut()
        lab.advance(600_000)
        assertEquals(listOf(old, new), lab.analytics.unregisters.map { it.install })
        assertFalse(lab.file(Files.PREVIOUS).exists())
        assertFalse(lab.file(Files.REGISTERED).exists())
        assertFalse(lab.file(Files.OUTBOX).exists())
    }

    @Test
    fun `should send the unregisters first, oldest first, one at a time, then the register`() {
        val lab = Lab()
        val first = Target(newInstall(), KEY, BATCH)
        val second = Target(newInstall(), KEY, BATCH)
        Files({ lab.folder }).writeOutbox(listOf(Unregister(first), Unregister(second)))
        var underWay = 0
        var most = 0
        lab.analytics.answer = {
            most = maxOf(most, ++underWay)
            underWay -= 1
            Answer(202, null)
        }
        lab.launched()
        assertEquals(
            listOf(Wire.UNREGISTER to first.install, Wire.UNREGISTER to second.install, Wire.REGISTER to lab.analytics.installId),
            lab.analytics.calls.map { it.path to it.install },
        )
        assertEquals(1, most)
    }

    @Test
    fun `should never send a register ahead of an unregister of the same install`() {
        val lab = Lab()
        lab.launched()
        val current = Target(lab.analytics.installId!!, KEY, BATCH)
        Files({ lab.folder }).writeOutbox(listOf(Unregister(current)))
        lab.analytics.answer = { call -> if (call.path == Wire.UNREGISTER) null else Answer(202, null) }
        lab.launched()
        lab.advance(1_000)
        assertEquals(listOf(Wire.UNREGISTER, Wire.UNREGISTER), lab.analytics.calls.map { it.path })
    }

    @Test
    fun `should drop the current install's waiting unregister on pushOptIn, and register`() {
        val lab = Lab()
        val engine = lab.launched()
        lab.analytics.answer = { null }
        engine.pushOptOut()
        lab.analytics.answer = { Answer(202, null) }
        engine.pushOptIn()
        assertTrue(lab.waitingUnregisters().isEmpty())
        assertFalse(lab.file(Files.OPTED_OUT).exists())
        // The backoff of the failed unregister still runs.
        lab.advance(1_000)
        assertEquals(listOf(Wire.REGISTER, Wire.UNREGISTER, Wire.REGISTER), lab.analytics.calls.map { it.path })
        assertEquals(Status.REGISTERED, engine.status)
    }

    @Test
    fun `should not drop an unregister that is under way on pushOptIn`() {
        val lab = Lab()
        val engine = lab.launched()
        lab.net.held = true
        engine.pushOptOut()
        engine.pushOptIn()
        lab.net.release()
        assertEquals(listOf(Wire.REGISTER, Wire.UNREGISTER, Wire.REGISTER), lab.analytics.calls.map { it.path })
    }

    /** A register due behind an unregister of its install is still to come: registering comes before registered. */
    @Test
    fun `should say registering while a register waits behind an unregister of its install`() {
        for (analytics in listOf(false, true)) {
            val lab = Lab()
            val engine = lab.launched()
            assertEquals(Status.REGISTERED, engine.status)
            lab.net.held = true
            if (analytics) {
                lab.analytics.optOut()
                lab.analytics.optIn()
                lab.analytics.start()
            } else {
                engine.pushOptOut()
                engine.pushOptIn()
            }
            assertEquals("$analytics", Status.REGISTERING, engine.status)
            lab.net.release()
            assertEquals(listOf(Wire.REGISTER, Wire.UNREGISTER, Wire.REGISTER), lab.analytics.calls.map { it.path })
            assertEquals(Status.REGISTERED, engine.status)
        }
    }

    @Test
    fun `should keep the register behind an unregister of its install answered 404, until the next process`() {
        val lab = Lab()
        val engine = lab.launched()
        lab.analytics.answer = { call -> if (call.path == Wire.UNREGISTER) Answer(404, null) else Answer(202, null) }
        lab.analytics.optOut()
        lab.analytics.optIn()
        lab.analytics.start()
        lab.system.comeBack()
        lab.advance(600_000)
        assertEquals(listOf(Wire.REGISTER, Wire.UNREGISTER), lab.analytics.calls.map { it.path })
        assertEquals(Status.REGISTERING, engine.status)
        lab.analytics.answer = { Answer(202, null) }
        lab.launched()
        assertEquals(listOf(Wire.UNREGISTER, Wire.REGISTER), lab.analytics.calls.map { it.path })
    }

    @Test
    fun `should not drop what an analytics opt-out still owes on pushOptIn`() {
        val lab = Lab()
        val engine = lab.launched()
        lab.analytics.answer = { null }
        lab.analytics.optOut()
        engine.pushOptOut()
        engine.pushOptIn()
        assertEquals(1, lab.waitingUnregisters().size)
    }

    @Test
    fun `should drop nothing on PubWeb optIn, the unregister going first and the register once analytics started`() {
        val lab = Lab()
        val engine = lab.launched()
        lab.analytics.answer = { null }
        lab.analytics.optOut()
        lab.analytics.optIn()
        assertEquals(1, lab.waitingUnregisters().size)
        lab.analytics.answer = { Answer(202, null) }
        lab.analytics.start()
        lab.advance(1_000)
        assertEquals(listOf(Wire.REGISTER, Wire.UNREGISTER, Wire.UNREGISTER, Wire.REGISTER), lab.analytics.calls.map { it.path })
        assertEquals(Status.REGISTERED, engine.status)
    }

    @Test
    fun `should reach the disk at once before configure, and send nothing`() {
        val lab = Lab()
        val engine = lab.process()
        engine.pushOptOut()
        engine.setConsent(false)
        assertTrue(lab.file(Files.OPTED_OUT).exists())
        assertEquals("false", lab.file(Files.CONSENT).readText())
        assertEquals(Status.NOT_CONFIGURED, engine.status)
        engine.configure(PubWebPush.Options())
        engine.setAddress(FID, fid = true)
        assertEquals(Status.PUSH_OPTED_OUT, engine.status)
        assertTrue(lab.analytics.calls.isEmpty())
        // Remembered in the next launch: only pushOptIn() removes it.
        lab.launched()
        assertTrue(lab.analytics.calls.isEmpty())
    }

    @Test
    fun `should try to write push_opted_out again every second while it fails`() {
        val lab = Lab()
        val engine = lab.process()
        // Stands for a full disk: the folder cannot be made.
        lab.folder.writeText("x")
        engine.pushOptOut()
        assertEquals(listOf(1_000L), lab.waits)
        lab.advance(1_000)
        assertEquals(listOf(1_000L, 1_000L), lab.waits)
        lab.folder.delete()
        lab.advance(1_000)
        assertTrue(lab.file(Files.OPTED_OUT).exists())
        lab.advance(10_000)
        assertEquals(2, lab.waits.size)
    }
}
