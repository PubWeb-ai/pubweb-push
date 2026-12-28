package ai.pubweb.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** The bodies and endpoints of CONTRACT.md, Wire. */
class WireTest {
    private val install = "8f0c0000-0000-4000-8000-000000000001"
    private val target = Target(install, KEY, BATCH)

    /** The contract's register keys, in its order, without `env`, which goes only with `apns`. */
    private val contractKeys = listOf(
        "k", "v", "install_id", "platform", "provider", "address_type", "address", "permission", "marketing_consent",
        "app_version", "sdk_version", "os_version", "locale", "timezone", "device_type",
    )

    private fun keys(body: String) = Regex("\"([a-z_]+)\":").findAll(body).map { it.groupValues[1] }.toList()

    @Test
    fun `should write the register exactly as the contract, with the Android values and no env`() {
        val body = Wire.register(Values(target, Address(FID, FCM_FID), Permission.AUTHORIZED, true), PIXEL)
        assertEquals(
            """{"k":"Test1234Test1234Test1234Test1234","v":1,"install_id":"8f0c0000-0000-4000-8000-000000000001",""" +
                """"platform":"android","provider":"fcm","address_type":"fcm_fid","address":"fid-0001-test",""" +
                """"permission":"authorized","marketing_consent":true,"app_version":"3.4.1","sdk_version":"0.2.1",""" +
                """"os_version":"14","locale":"pt-BR","timezone":"America/Sao_Paulo","device_type":"phone"}""",
            body,
        )
        assertEquals(contractKeys, keys(body))
        assertFalse(body.contains("env"))
    }

    @Test
    fun `should always send marketing_consent, null when not asked, and the token type for a token`() {
        val body = Wire.register(Values(target, Address("tok:en", FCM_TOKEN), Permission.NOT_DETERMINED, null), PIXEL)
        assertEquals(contractKeys, keys(body))
        assertEquals("null", field(body, "marketing_consent"))
        assertEquals("fcm_token", field(body, "address_type"))
        assertEquals("not_determined", field(body, "permission"))
        val refused = Wire.register(Values(target, Address(FID, FCM_FID), Permission.DENIED, false), PIXEL)
        assertEquals("false", field(refused, "marketing_consent"))
        assertEquals("denied", field(refused, "permission"))
    }

    @Test
    fun `should write the unregister with its three keys only`() {
        assertEquals(
            """{"k":"Test1234Test1234Test1234Test1234","v":1,"install_id":"8f0c0000-0000-4000-8000-000000000001"}""",
            Wire.unregister(target),
        )
    }

    @Test
    fun `should escape what JSON needs and nothing else`() {
        val odd = Envelope("3.4.1 \"beta\"\\", "14", "pt-BR", "Tab\there\u0001", "phone")
        val body = Wire.register(Values(target, Address("é/ü", FCM_TOKEN), Permission.DENIED, null), odd)
        assertEquals("""3.4.1 \"beta\"\\""", Regex("\"app_version\":\"((?:[^\"\\\\]|\\\\.)*)\"").find(body)!!.groupValues[1])
        assertEquals("Tab\\there\\u0001", Regex("\"timezone\":\"((?:[^\"\\\\]|\\\\.)*)\"").find(body)!!.groupValues[1])
        assertEquals("é/ü", field(body, "address"))
    }

    @Test
    fun `should derive the push endpoints from the default analytics endpoint`() {
        assertEquals(REGISTER_URL, Wire.endpoint(BATCH, Wire.REGISTER))
        assertEquals(UNREGISTER_URL, Wire.endpoint(BATCH, Wire.UNREGISTER))
    }

    @Test
    fun `should keep the scheme, host, port and path of a local batch URL, without query or fragment`() {
        assertEquals(
            "http://127.0.0.1:8080/api/sdk/push/register",
            Wire.endpoint("http://127.0.0.1:8080/api/sdk/batch?debug=1#top", Wire.REGISTER),
        )
        assertEquals("http://10.0.2.2:9000/collect/v2/push/unregister", Wire.endpoint(" http://10.0.2.2:9000/collect/v2/batch ", Wire.UNREGISTER))
        assertEquals("https://example.test/api/sdk/push/register", Wire.endpoint("https://example.test/api/sdk/", Wire.REGISTER))
        assertEquals("https://example.test/push/register", Wire.endpoint("https://example.test", Wire.REGISTER))
        assertEquals("https://example.test/a%20b/push/register", Wire.endpoint("https://example.test/a%20b/batch", Wire.REGISTER))
    }

    @Test
    fun `should give no endpoint for what is not an http URL`() {
        assertNull(Wire.endpoint("collect.pubweb.app/api/sdk/batch", Wire.REGISTER))
        assertNull(Wire.endpoint("ftp://example.test/batch", Wire.REGISTER))
        assertNull(Wire.endpoint("https://exa mple.test/batch", Wire.REGISTER))
        assertNull(Wire.endpoint("", Wire.REGISTER))
    }
}
