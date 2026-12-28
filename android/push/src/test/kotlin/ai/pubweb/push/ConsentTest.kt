package ai.pubweb.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The marketing consent on disk: a withdrawal that cannot be written never comes back as a grant. */
class ConsentTest {
    /** Stands for a full disk: the new file cannot be written, and the old one can still be deleted. */
    private fun fillDisk(lab: Lab): File = File(lab.folder, "${Files.CONSENT}.tmp").apply {
        mkdirs()
        File(this, "x").writeText("x")
    }

    private fun retries(lab: Lab): Int = lab.work.timers.count { it.live && it.delayMs == PushEngine.RETRY_WRITE_MS }

    @Test
    fun `should delete the old grant when a withdrawal cannot be written`() {
        val lab = Lab()
        val engine = lab.launched()
        engine.setConsent(true)
        assertEquals("true", lab.file(Files.CONSENT).readText())

        fillDisk(lab)
        engine.setConsent(false)
        assertFalse("the old true is deleted: the fallback is not asked", lab.file(Files.CONSENT).exists())
        assertEquals("and the write is tried again", 1, retries(lab))

        // Killed before the disk had room: the next process reads no consent, never the old true.
        lab.launched()
        assertEquals("null", field(lab.analytics.registers.single().body, "marketing_consent"))
    }

    @Test
    fun `should try the consent again every second until the latest value is stored`() {
        val lab = Lab()
        val engine = lab.launched()
        val full = fillDisk(lab)
        engine.setConsent(true)
        engine.setConsent(false)
        assertFalse(lab.file(Files.CONSENT).exists())
        assertEquals("one chain of tries", 1, retries(lab))

        lab.advance(PushEngine.RETRY_WRITE_MS)
        assertEquals("still full: tried again", 1, retries(lab))

        full.deleteRecursively()
        lab.advance(PushEngine.RETRY_WRITE_MS)
        assertEquals("the latest value, never the true before it", "false", lab.file(Files.CONSENT).readText())
        assertEquals("stored: no more tries", 0, retries(lab))

        lab.launched()
        assertEquals("false", field(lab.analytics.registers.single().body, "marketing_consent"))
    }

    @Test
    fun `should try again to delete the consent of the install a reset replaced`() {
        val lab = Lab()
        val engine = lab.launched()
        engine.setConsent(true)

        // Nothing in the folder can be written or deleted while the reset comes.
        lab.folder.setWritable(false)
        try {
            lab.analytics.reset()
            assertTrue(lab.file(Files.CONSENT).exists())
        } finally {
            lab.folder.setWritable(true)
        }
        lab.advance(PushEngine.RETRY_WRITE_MS)
        assertFalse("reset() deleted it once the folder could be written", lab.file(Files.CONSENT).exists())

        lab.launched()
        val register = lab.analytics.registers.single()
        assertEquals(lab.analytics.installId, register.install)
        assertEquals("the new install has no consent", "null", field(register.body, "marketing_consent"))
    }
}
