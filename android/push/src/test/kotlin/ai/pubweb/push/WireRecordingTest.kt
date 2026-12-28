package ai.pubweb.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The story both push libraries play, so that PubWeb's server contract tests read what they really send: a register, one
 * tap on a PubWeb push (the interaction), pushOptOut()'s unregister, and last the analytics batch that carries the tap's
 * `notification_open` with `c` and `d` (PubWeb Analytics' own engine, through the call `PushBridge` makes). With
 * PUBWEB_PUSH_WIRE_OUT set, the requests are written there as
 * `[{"path": "push/register" | "push/interaction" | "push/unregister" | "sdk/batch", "body": {...}}]`.
 */
class WireRecordingTest {
    @Test
    fun `should send one register, one interaction for the tap, after pushOptOut one unregister, and the open to analytics`() {
        val lab = Lab()
        lab.system.platform = AUTHORIZED
        val engine = lab.process()
        val install = lab.analytics.installId!!
        val analytics = AnalyticsRecording(KEY, BATCH, install)
        lab.analytics.onOpened = { c, d -> analytics.notificationOpened(c, d) }
        engine.setConsent(true)
        engine.configure(PubWebPush.Options())
        engine.setAddress(FID, fid = true)
        assertEquals(true, engine.handle(lab.message(l = "https://example.test/promo")))
        val notice = lab.system.notices.single()
        assertEquals("https://example.test/promo", engine.notificationOpened(notice.push, notice.proof))
        engine.pushOptOut()
        val batch = analytics.batch()

        val calls = lab.analytics.calls
        assertEquals(listOf(REGISTER_URL, INTERACTION_URL, UNREGISTER_URL), calls.map { it.url })
        assertEquals(
            """{"k":"$KEY","v":1,"install_id":"$install","platform":"android","provider":"fcm","address_type":"fcm_fid",""" +
                """"address":"$FID","permission":"authorized","marketing_consent":true,"app_version":"3.4.1",""" +
                """"sdk_version":"0.2.1","os_version":"14","locale":"pt-BR","timezone":"America/Sao_Paulo",""" +
                """"device_type":"phone"}""",
            calls[0].body,
        )
        assertEquals(
            """{"k":"$KEY","v":1,"install_id":"$install","c":"$CAMPAIGN","d":"$DELIVERY","t":"$SIGNATURE","type":"open"}""",
            calls[1].body,
        )
        assertEquals("""{"k":"$KEY","v":1,"install_id":"$install"}""", calls[2].body)

        // The same app and install, and the open with its c and d inside props.
        assertEquals(install, analytics.installId)
        assertTrue(batch, batch.startsWith("""{"k":"$KEY","v":1,"""))
        assertTrue(batch, batch.contains(""""install_id":"$install""""))
        val opens = Regex("""\{"eid":"[^"]+","ev":"notification_open"[^{}]*(\{[^{}]*\})?\}""").findAll(batch).map { it.value }.toList()
        assertEquals(1, opens.size)
        assertTrue(opens[0], opens[0].endsWith(""","props":{"c":"$CAMPAIGN","d":"$DELIVERY"}}"""))
        assertFalse(batch, batch.contains(SIGNATURE))

        System.getenv("PUBWEB_PUSH_WIRE_OUT")?.let { path ->
            val rows = calls.map { """{"path":"${it.path}","body":${it.body}}""" } + """{"path":"sdk/batch","body":$batch}"""
            File(path).apply { absoluteFile.parentFile?.mkdirs() }.writeText(rows.joinToString(",\n", "[", "]\n"))
        }
    }
}
