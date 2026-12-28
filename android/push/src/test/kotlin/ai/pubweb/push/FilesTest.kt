package ai.pubweb.push

import ai.pubweb.push.PubWebPush.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** CONTRACT.md, Files. */
class FilesTest {
    @Test
    fun `should make no folder in a launch with nothing to keep`() {
        val lab = Lab()
        val engine = lab.process()
        lab.analytics.isStarted = false
        engine.configure(PubWebPush.Options())
        engine.setAddress(FID, fid = true)
        lab.system.comeBack()
        assertFalse(lab.folder.exists())
    }

    @Test
    fun `should delete any other file when the folder opens, and keep its own`() {
        val lab = Lab()
        lab.folder.mkdirs()
        lab.file("outbox.tmp").writeText("half")
        lab.file("notes").writeText("x")
        lab.file(Files.CONSENT).writeText("true")
        lab.launched()
        assertEquals(setOf(Files.CONSENT, Files.REGISTERED), lab.folder.list()!!.toSet())
        assertEquals("true", field(lab.analytics.registers.single().body, "marketing_consent"))
    }

    @Test
    fun `should keep the consent as true or false, and no file when not asked or after a reset`() {
        val lab = Lab()
        val engine = lab.launched()
        engine.setConsent(true)
        assertEquals("true", lab.file(Files.CONSENT).readText())
        engine.setConsent(false)
        assertEquals("false", lab.file(Files.CONSENT).readText())
        lab.analytics.reset()
        assertFalse(lab.file(Files.CONSENT).exists())
        engine.setConsent(false)
        engine.setConsent(null)
        assertFalse(lab.file(Files.CONSENT).exists())
    }

    @Test
    fun `should send the consent kept by an earlier launch`() {
        val lab = Lab()
        lab.launched().setConsent(false)
        lab.launched()
        assertEquals("false", field(lab.analytics.registers.single().body, "marketing_consent"))
    }

    @Test
    fun `should lose only the record a power cut left without its end`() {
        val lab = Lab()
        val kept = Target(newInstall(), KEY, BATCH)
        lab.folder.mkdirs()
        lab.file(Files.OUTBOX).writeText(
            "\nunregister\t${kept.install}\t$KEY\t$BATCH\t3\t1\t.\nunregister\t${newInstall()}\t$KEY\t${BATCH.take(12)}",
        )
        assertEquals(listOf(Unregister(kept, tries = 3, notFound = 1)), Files({ lab.folder }).read().outbox)
    }

    @Test
    fun `should read back what it wrote, special characters included`() {
        val lab = Lab()
        val files = Files({ lab.folder })
        val odd = Target(newInstall(), KEY, "http://127.0.0.1:8080/a\tb\\c\nd/batch")
        val other = Target(newInstall(), KEY, BATCH)
        files.writeOutbox(listOf(Unregister(odd, 2, 1), Unregister(other)))
        files.writeRegistered(odd)
        files.writePrevious(listOf(other, odd))
        files.mark(Files.PERMISSION_ASKED)
        val found = files.read()
        assertEquals(listOf(Unregister(odd, 2, 1), Unregister(other)), found.outbox)
        assertEquals(odd, found.registered)
        assertEquals(listOf(other, odd), found.previous)
        assertTrue(found.asked)
        assertFalse(found.optedOut)
        assertNull(found.consent)
    }

    @Test
    fun `should send nothing while the folder cannot be read, and try again at the next foreground`() {
        val lab = Lab()
        lab.launched()
        lab.file(Files.OPTED_OUT).createNewFile()
        val engine = lab.process()
        lab.system.unlocked = false
        engine.configure(PubWebPush.Options())
        engine.setAddress(FID, fid = true)
        assertTrue(lab.analytics.calls.isEmpty())
        // Not knowing of the opt-out on disk, it still says it waits, never that it is registered.
        assertEquals(Status.WAITING_FOR_ANALYTICS, engine.status)
        lab.system.unlocked = true
        lab.system.comeBack()
        assertEquals(listOf(Wire.UNREGISTER), lab.analytics.calls.map { it.path })
        assertEquals(Status.PUSH_OPTED_OUT, engine.status)
    }

    @Test
    fun `should delete registered and previous_install when their unregister leaves outbox, so a settled opt-out sends nothing more`() {
        val lab = Lab()
        val engine = lab.launched()
        engine.pushOptOut()
        assertEquals(emptyList<String>(), lab.folder.list()!!.filter { it != Files.OPTED_OUT })
        lab.launched()
        assertTrue(lab.analytics.calls.isEmpty())
    }
}
