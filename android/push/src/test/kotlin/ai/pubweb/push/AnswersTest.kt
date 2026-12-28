package ai.pubweb.push

import ai.pubweb.push.PubWebPush.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every row of the Register and Unregister tables (CONTRACT.md, Answers), and the backoff of Delivery. */
class AnswersTest {
    // Register.

    @Test
    fun `should be done for the launch on any 2xx, with registered written and the backoff back to the start`() {
        for (code in listOf(200, 202, 204)) {
            val lab = Lab()
            var answers = listOf<Answer?>(null, Answer(500, null), Answer(code, null))
            lab.analytics.answer = { answers.firstOrNull().also { answers = answers.drop(1) } ?: Answer(500, null) }
            val engine = lab.launched()
            lab.advance(1_000)
            lab.advance(2_000)
            assertEquals(Status.REGISTERED, engine.status)
            assertEquals(3, lab.analytics.registers.size)
            assertTrue(lab.file(Files.REGISTERED).readText().contains(lab.analytics.installId!!))
            lab.system.comeBack()
            assertEquals(3, lab.analytics.registers.size)
            // A change after a 2xx: its failure waits 1 s again.
            engine.setConsent(true)
            assertEquals(listOf(1_000L, 2_000L, 1_000L), lab.waits)
        }
    }

    @Test
    fun `should keep the register waiting on 409, with the backoff`() {
        val lab = Lab()
        lab.analytics.answer = { Answer(409, null) }
        val engine = lab.launched()
        lab.advance(1_000)
        lab.advance(2_000)
        lab.advance(4_000)
        assertEquals(4, lab.analytics.registers.size)
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L), lab.waits)
        assertEquals(Status.REGISTERING, engine.status)
        lab.analytics.answer = { Answer(202, null) }
        lab.advance(8_000)
        assertEquals(Status.REGISTERED, engine.status)
    }

    @Test
    fun `should send no register with that key until the next launch after a 404, whatever else changes`() {
        val lab = Lab()
        lab.analytics.answer = { Answer(404, null) }
        val engine = lab.launched()
        assertEquals(Status.REFUSED, engine.status)
        engine.setConsent(true)
        engine.setAddress("fid-0002-test", fid = true)
        lab.system.platform = NOT_ASKED
        lab.system.comeBack()
        lab.advance(600_000)
        assertEquals(1, lab.analytics.registers.size)
        assertEquals(Status.REFUSED, engine.status)
        // Another key is another app for PubWeb.
        lab.analytics.answer = { Answer(202, null) }
        lab.analytics.key = "Other123Other123Other123Other123"
        lab.analytics.told()
        assertEquals(2, lab.analytics.registers.size)
        assertEquals(Status.REGISTERED, engine.status)
        lab.analytics.key = KEY
        lab.launched()
        assertEquals(1, lab.analytics.registers.size)
    }

    @Test
    fun `should wait the Retry-After of a 429 or a 503, and the backoff without one`() {
        for (code in listOf(429, 503)) {
            val lab = Lab()
            var answers = listOf(Answer(code, 7_000L), Answer(code, null))
            lab.analytics.answer = { answers.firstOrNull().also { answers = answers.drop(1) } ?: Answer(202, null) }
            val engine = lab.launched()
            assertEquals(listOf(7_000L), lab.waits)
            lab.advance(6_999)
            assertEquals(1, lab.analytics.registers.size)
            lab.advance(1)
            assertEquals(listOf(7_000L, 1_000L), lab.waits)
            lab.advance(1_000)
            assertEquals(3, lab.analytics.registers.size)
            assertEquals(Status.REGISTERED, engine.status)
        }
    }

    @Test
    fun `should not send a refused body again, but a changed one, and again at the next launch`() {
        for (code in listOf(400, 413, 422, 418, 499)) {
            val lab = Lab()
            lab.analytics.answer = { Answer(code, null) }
            val engine = lab.launched()
            assertEquals(Status.REFUSED, engine.status)
            lab.system.comeBack()
            lab.advance(600_000)
            assertEquals(1, lab.analytics.registers.size)
            assertTrue(lab.waits.isEmpty())
            engine.setConsent(false)
            assertEquals(2, lab.analytics.registers.size)
            lab.launched()
            assertEquals(1, lab.analytics.registers.size)
        }
    }

    @Test
    fun `should back off on anything else, a redirect and no network included, doubling up to 5 minutes`() {
        for (answer in listOf(Answer(500, null), Answer(302, null), Answer(301, null), Answer(100, null), null)) {
            val lab = Lab()
            lab.analytics.answer = { answer }
            val engine = lab.launched()
            repeat(12) { lab.advance(300_000) }
            assertEquals(
                listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 64_000L, 128_000L, 256_000L, 300_000L, 300_000L),
                lab.waits.take(11),
            )
            assertEquals(Status.REGISTERING, engine.status)
            // Every process starts again at 1 s.
            lab.launched()
            assertEquals(listOf(1_000L), lab.waits)
        }
    }

    // Unregister.

    /** A launch that registered, then pushOptOut() with [answer] for the unregister. */
    private fun optedOut(lab: Lab, answer: (Call) -> Answer?): PushEngine {
        val engine = lab.launched()
        lab.analytics.answer = answer
        engine.pushOptOut()
        return engine
    }

    private fun Lab.waitingUnregisters(): List<Unregister> = Files({ folder }).read().outbox

    @Test
    fun `should delete the entry and registered on a 2xx or a 409`() {
        for (code in listOf(200, 202, 409)) {
            val lab = Lab()
            optedOut(lab) { Answer(code, null) }
            assertEquals(1, lab.analytics.unregisters.size)
            assertFalse(lab.file(Files.OUTBOX).exists())
            assertFalse(lab.file(Files.REGISTERED).exists())
            lab.launched()
            assertTrue(lab.analytics.calls.isEmpty())
        }
    }

    @Test
    fun `should keep an unregister answered 404 for the next launch only, and delete it after N launches`() {
        val lab = Lab()
        optedOut(lab) { Answer(404, null) }
        lab.advance(600_000)
        lab.system.comeBack()
        assertEquals(1, lab.analytics.unregisters.size)
        assertEquals(1, lab.waitingUnregisters().single().notFound)
        for (launch in 2..PushEngine.NOT_FOUND_PROCESSES) {
            lab.launched()
            assertEquals("launch $launch", 1, lab.analytics.unregisters.size)
        }
        assertFalse(lab.file(Files.OUTBOX).exists())
        assertFalse(lab.file(Files.REGISTERED).exists())
        lab.launched()
        assertTrue(lab.analytics.calls.isEmpty())
    }

    @Test
    fun `should wait the Retry-After of a 429 or a 503 for an unregister`() {
        for (code in listOf(429, 503)) {
            val lab = Lab()
            var answers = listOf(Answer(code, 3_000L), Answer(code, null))
            optedOut(lab) { answers.firstOrNull().also { answers = answers.drop(1) } ?: Answer(202, null) }
            assertEquals(listOf(3_000L), lab.waits)
            lab.advance(3_000)
            lab.advance(1_000)
            assertEquals(3, lab.analytics.unregisters.size)
            assertFalse(lab.file(Files.OUTBOX).exists())
        }
    }

    @Test
    fun `should delete an unregister the server refuses, as the same body would be refused again`() {
        for (code in listOf(400, 413, 422, 418)) {
            val lab = Lab()
            optedOut(lab) { Answer(code, null) }
            assertFalse(lab.file(Files.OUTBOX).exists())
            assertFalse(lab.file(Files.REGISTERED).exists())
            lab.advance(600_000)
            assertEquals(1, lab.analytics.unregisters.size)
        }
    }

    @Test
    fun `should keep an unregister on anything else, with the backoff, and send it again in the next process`() {
        for (answer in listOf(Answer(500, null), Answer(307, null), null)) {
            val lab = Lab()
            optedOut(lab) { answer }
            lab.advance(1_000)
            assertEquals(2, lab.analytics.unregisters.size)
            assertEquals(1, lab.waitingUnregisters().single().tries)
            lab.analytics.answer = { Answer(202, null) }
            lab.process().configure(PubWebPush.Options())
            assertEquals(1, lab.analytics.unregisters.size)
            assertFalse(lab.file(Files.OUTBOX).exists())
        }
    }

    @Test
    fun `should give up an unregister after it was sent in SENT_PROCESSES processes`() {
        val lab = Lab()
        optedOut(lab) { null }
        for (process in 2..PushEngine.SENT_PROCESSES) {
            lab.process().configure(PubWebPush.Options())
            assertEquals("process $process", 1, lab.analytics.unregisters.size)
        }
        assertEquals(PushEngine.SENT_PROCESSES, lab.waitingUnregisters().single().tries)
        lab.process().configure(PubWebPush.Options())
        assertTrue(lab.analytics.calls.isEmpty())
        assertFalse(lab.file(Files.OUTBOX).exists())
        assertFalse(lab.file(Files.REGISTERED).exists())
    }

    @Test
    fun `should never store a register`() {
        val lab = Lab()
        lab.analytics.answer = { null }
        lab.launched()
        assertTrue(lab.waitingUnregisters().isEmpty())
        assertEquals(setOf(Files.REGISTERED), lab.folder.list()!!.toSet())
    }
}
