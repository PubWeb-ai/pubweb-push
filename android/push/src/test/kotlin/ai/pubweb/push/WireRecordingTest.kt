package ai.pubweb.push

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * The story both push libraries play, so that PubWeb's server contract tests read what they really send: a register,
 * then pushOptOut()'s unregister. With PUBWEB_PUSH_WIRE_OUT set, the requests are written there as
 * `[{"path": "push/register" | "push/unregister", "body": {...}}]`.
 */
class WireRecordingTest {
    @Test
    fun `should send one register and, after pushOptOut, one unregister`() {
        val lab = Lab()
        lab.system.platform = AUTHORIZED
        val engine = lab.process()
        engine.setConsent(true)
        engine.configure(PubWebPush.Options())
        engine.setAddress(FID, fid = true)
        engine.pushOptOut()

        val calls = lab.analytics.calls
        assertEquals(listOf(REGISTER_URL, UNREGISTER_URL), calls.map { it.url })
        val install = lab.analytics.installId
        assertEquals(
            """{"k":"$KEY","v":1,"install_id":"$install","platform":"android","provider":"fcm","address_type":"fcm_fid",""" +
                """"address":"$FID","permission":"authorized","marketing_consent":true,"app_version":"3.4.1",""" +
                """"sdk_version":"0.1.0","os_version":"14","locale":"pt-BR","timezone":"America/Sao_Paulo",""" +
                """"device_type":"phone"}""",
            calls[0].body,
        )
        assertEquals("""{"k":"$KEY","v":1,"install_id":"$install"}""", calls[1].body)

        System.getenv("PUBWEB_PUSH_WIRE_OUT")?.let { path ->
            val recorded = calls.joinToString(",\n", "[", "]\n") { """{"path":"${it.path}","body":${it.body}}""" }
            File(path).apply { absoluteFile.parentFile?.mkdirs() }.writeText(recorded)
        }
    }
}
