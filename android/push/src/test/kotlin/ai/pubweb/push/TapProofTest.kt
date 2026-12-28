package ai.pubweb.push

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A tap is the library's only when it carries the proof the library drew into it (CONTRACT.md, Payload): the Activity a
 * tap opens is exported, so any app on the phone can start it with made-up PubWeb extras.
 */
class TapProofTest {
    private val link = "https://example.test/promo"

    /** A launch that drew one PubWeb push, and that notification. */
    private fun drawn(lab: Lab): Pair<PushEngine, Notice> {
        val engine = lab.launched()
        assertTrue(engine.handle(lab.message(l = link)))
        return engine to lab.system.notices.single()
    }

    private fun Lab.key(): ByteArray = file(Files.TAP_KEY).readBytes()

    @Test
    fun `should count nothing and give no link for a made-up tap, with no proof or a wrong one`() {
        val lab = Lab()
        val (engine, notice) = drawn(lab)
        val push = notice.push
        val proof = notice.proof!!
        val forged = listOf(
            push to null,
            push to "",
            push to "not-hex",
            push to proof.dropLast(2),
            push to proof + "00",
            push to proof.uppercase(),
            push to (if (proof[0] == '0') "1" else "0") + proof.drop(1),
            push.copy(link = "https://attacker.test/") to proof,
            push.copy(link = null) to proof,
            push.copy(campaign = OTHER_DELIVERY) to proof,
            push.copy(delivery = OTHER_DELIVERY) to proof,
            push.copy(signature = "x$SIGNATURE") to proof,
            push to Lab().proof(push),
        )
        for ((tap, given) in forged) {
            assertFalse("$tap $given", engine.isTap(tap, given))
            assertNull("$tap $given", engine.notificationOpened(tap, given))
        }
        assertTrue(lab.analytics.interactions.isEmpty())
        assertTrue(lab.analytics.opened.isEmpty())
        assertFalse(lab.file(Files.OUTBOX).exists())
        // The real one still counts after all of them.
        assertEquals(link, engine.notificationOpened(push, proof))
        assertEquals(1, lab.analytics.interactions.size)
    }

    @Test
    fun `should report a real tap once and give its link every time`() {
        val lab = Lab()
        val (engine, notice) = drawn(lab)
        assertTrue(engine.isTap(notice.push, notice.proof))
        assertEquals(link, engine.notificationOpened(notice.push, notice.proof))
        assertEquals(link, engine.notificationOpened(notice.push, notice.proof))
        assertEquals(1, lab.analytics.interactions.size)
        assertEquals(listOf(CAMPAIGN to DELIVERY), lab.analytics.opened)
    }

    /** The common case: the process that drew the push is gone when the person taps; and a restored Activity later. */
    @Test
    fun `should verify a tap in a later process, and again when an Activity is restored after the process ended`() {
        val lab = Lab()
        val (_, notice) = drawn(lab)
        val tapped = lab.launched()
        assertEquals(link, tapped.notificationOpened(notice.push, notice.proof))
        assertEquals(DELIVERY, field(lab.analytics.interactions.single().body, "d"))
        val restored = lab.launched()
        assertTrue(restored.isTap(notice.push, notice.proof))
        assertEquals(link, restored.notificationOpened(notice.push, notice.proof))
    }

    @Test
    fun `should make the key once, at the first push drawn, and keep it for every draw and process`() {
        val lab = Lab()
        lab.launched()
        assertFalse("never at configure: a launch with nothing to keep writes nothing of it", lab.file(Files.TAP_KEY).exists())
        val (engine, first) = drawn(lab)
        val key = lab.key()
        assertEquals(TapProof.KEY_BYTES, key.size)
        engine.handle(lab.message(d = OTHER_DELIVERY))
        val other = lab.process()
        lab.analytics.mainProcess = false
        other.configure(PubWebPush.Options())
        other.handle(lab.message(l = link))
        assertArrayEquals(key, lab.key())
        assertEquals("the same push, the same proof, in any process", first.proof, lab.system.notices.single().proof)
        // The folder's own clean-up keeps it.
        lab.launched()
        assertArrayEquals(key, lab.key())
        assertNotEquals("another phone, another key", key.toList(), Lab().apply { drawn(this) }.key().toList())
    }

    @Test
    fun `should make the key again when a kill left it short, and sign with the new one`() {
        val lab = Lab()
        lab.launched()
        lab.file(Files.TAP_KEY).writeBytes(byteArrayOf(1, 2, 3))
        val (engine, notice) = drawn(lab)
        assertEquals(TapProof.KEY_BYTES, lab.key().size)
        assertTrue(engine.isTap(notice.push, notice.proof))
        assertTrue(TapProof.matches(lab.key(), notice.push, notice.proof))
    }

    @Test
    fun `should still draw when no key can be kept, with a tap that counts nothing`() {
        val lab = Lab()
        val engine = lab.launched()
        assertTrue(lab.folder.setWritable(false))
        try {
            assertTrue(engine.handle(lab.message(l = link)))
            val notice = lab.system.notices.single()
            assertNull(notice.proof)
            assertNull(engine.notificationOpened(notice.push, notice.proof))
            assertTrue(lab.analytics.interactions.isEmpty())
        } finally {
            lab.folder.setWritable(true)
        }
    }

    @Test
    fun `should read the key on the caller's thread only when this process has not read it yet`() {
        val lab = Lab()
        lab.launched()
        // This process configured before any key existed; another one then drew the first push, and made the key.
        val main = lab.process()
        main.configure(PubWebPush.Options())
        val push = Push(DELIVERY, CAMPAIGN, SIGNATURE, link)
        val proof = lab.proof(push)
        assertEquals(link, main.notificationOpened(push, proof))
        assertEquals(1, lab.system.callerReads)
        main.notificationOpened(push, proof)
        assertEquals("in memory after that", 1, lab.system.callerReads)

        // A process that found the key at configure reads nothing on the caller's thread.
        val later = lab.launched()
        assertEquals(link, later.notificationOpened(push, proof))
        assertEquals(0, lab.system.callerReads)
    }

    @Test
    fun `should give no two different pushes the same signed bytes`() {
        val pairs = listOf(
            Push("a", "bc", null, null) to Push("ab", "c", null, null),
            Push(DELIVERY, CAMPAIGN, SIGNATURE, null) to Push(DELIVERY, CAMPAIGN, SIGNATURE, ""),
            Push(DELIVERY, null, SIGNATURE, null) to Push(DELIVERY, SIGNATURE, null, null),
            Push("\uD800", null, null, null) to Push("?", null, null, null),
        )
        for ((one, other) in pairs) assertFalse("$one $other", TapProof.message(one).contentEquals(TapProof.message(other)))
        val key = ByteArray(TapProof.KEY_BYTES) { it.toByte() }
        val proof = TapProof.sign(key, pairs[0].first)
        assertEquals(64, proof.length)
        assertTrue(proof.all { it in "0123456789abcdef" })
        assertTrue(TapProof.matches(key, pairs[0].first, proof))
        assertFalse(TapProof.matches(key, pairs[0].second, proof))
        assertFalse(TapProof.matches(ByteArray(TapProof.KEY_BYTES), pairs[0].first, proof))
        assertNotNull(Files({ Lab.newDirectory() }).tapKey(create = true))
        assertNull(Files({ Lab.newDirectory() }).tapKey(create = false))
    }
}
