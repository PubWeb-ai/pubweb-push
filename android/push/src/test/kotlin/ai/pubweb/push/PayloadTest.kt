package ai.pubweb.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What makes a data message PubWeb's, and the `pw` it reads (CONTRACT.md, Payload). */
class PayloadTest {
    @Test
    fun `should read pw as one JSON object with a string d, and c, t and l when they are strings`() {
        assertEquals(
            Push(DELIVERY, CAMPAIGN, SIGNATURE, "https://example.test/a?b=1"),
            Payload.read("""{"d":"$DELIVERY","c":"$CAMPAIGN","t":"$SIGNATURE","l":"https:\/\/example.test\/a?b=1"}"""),
        )
        assertEquals(Push(DELIVERY, null, null, null), Payload.read(""" { "d" : "$DELIVERY" } """))
        assertEquals(Push(DELIVERY, null, null, null), Payload.read("""{"d":"$DELIVERY","c":7,"t":null,"l":["x"]}"""))
        assertEquals(
            "keys it does not know are ignored, whatever they hold",
            Push(DELIVERY, CAMPAIGN, null, null),
            Payload.read("""{"x":{"y":[1,-2.5e+3,0,true,false,null,{"z":"w"}]},"d":"$DELIVERY","c":"$CAMPAIGN","e":""}"""),
        )
    }

    @Test
    fun `should decode the escapes of a JSON string`() {
        assertEquals("a\"b\\c/d\b\u000C\n\r\té€", Json.strings("""{"d":"a\"b\\c\/d\b\f\n\r\t\u00e9\u20AC"}""")?.get("d"))
        assertEquals("\uD83D\uDE00", Json.strings("""{"d":"\uD83D\uDE00"}""")?.get("d"))
        assertEquals("ação", Json.strings("""{"d":"ação"}""")?.get("d"))
    }

    @Test
    fun `should take the last of a key written twice`() {
        assertEquals("b", Json.strings("""{"d":"a","d":"b"}""")?.get("d"))
        assertNull(Json.strings("""{"d":"a","d":1}""")?.get("d"))
    }

    @Test
    fun `should find no PubWeb push in anything that is not one JSON object with a string d`() {
        val notPubWebs = listOf(
            null, "", " ", "{}", "[]", "null", "\"$DELIVERY\"", "7",
            """{"d":7}""", """{"d":null}""", """{"d":true}""", """{"d":{"v":"x"}}""", """{"c":"$CAMPAIGN"}""",
            """{"d":"$DELIVERY"""", """{"d":"$DELIVERY",}""", """{"d":"$DELIVERY"} {}""", """{"d":"$DELIVERY"}x""",
            """{d:"$DELIVERY"}""", """{'d':'$DELIVERY'}""", """{"d":"a""" + "\n" + """b"}""", """{"d":"\x"}""",
            """{"d":"\u12"}""", """{"d" "$DELIVERY"}""", """{"x":01,"d":"$DELIVERY"}""", """{"x":1.,"d":"$DELIVERY"}""",
            """{"x":-,"d":"$DELIVERY"}""", """{"x":tru,"d":"$DELIVERY"}""", """{"x":[1,],"d":"$DELIVERY"}""",
            """[{"d":"$DELIVERY"}]""",
        )
        for (text in notPubWebs) assertNull(text, Payload.read(text))
    }

    @Test
    fun `should refuse a pw nested deeper than it reads, never overflow`() {
        val deep = "[".repeat(10_000) + "]".repeat(10_000)
        assertNull(Payload.read("""{"x":$deep,"d":"$DELIVERY"}"""))
        val fine = "[".repeat(20) + "]".repeat(20)
        assertEquals(DELIVERY, Payload.read("""{"x":$fine,"d":"$DELIVERY"}""")?.delivery)
    }

    @Test
    fun `should count only c and d as lowercase UUIDs and t as a non-empty string`() {
        assertTrue(Push(DELIVERY, CAMPAIGN, SIGNATURE, null).counted)
        assertFalse(Push(DELIVERY, null, null, null).counted)
        assertFalse(Push(DELIVERY, CAMPAIGN, "", null).counted)
        assertFalse(Push(DELIVERY.uppercase(), CAMPAIGN, SIGNATURE, null).counted)
        assertFalse(Push(DELIVERY, "$CAMPAIGN\n", SIGNATURE, null).counted)
        assertTrue(Payload.isLowerUuid(DELIVERY))
        assertFalse(Payload.isLowerUuid("x$DELIVERY"))
    }

    @Test
    fun `should write the interaction exactly as the contract, keys in its order`() {
        val open = Open(Target("8f0c0000-0000-4000-8000-000000000001", KEY, BATCH), CAMPAIGN, DELIVERY, SIGNATURE, WALL_START)
        assertEquals(
            """{"k":"$KEY","v":1,"install_id":"8f0c0000-0000-4000-8000-000000000001","c":"$CAMPAIGN","d":"$DELIVERY",""" +
                """"t":"$SIGNATURE","type":"open"}""",
            Wire.interaction(open),
        )
        assertEquals(INTERACTION_URL, Wire.endpoint(BATCH, Wire.INTERACTION))
    }
}
