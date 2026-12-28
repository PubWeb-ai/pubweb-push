package ai.pubweb.push

import java.io.ByteArrayOutputStream
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * What tells a tap on a notification this library drew from an Intent another app made up (contract, Payload). The
 * Activity a tap opens is usually exported, so any app can start it with the extras of a PubWeb tap; only the library
 * holds the key (`tap_key`) that signs them. HMAC-SHA256 over the push's `d`, `c`, `t` and `l`, keyed per install of the
 * app on this device. Stateless: a tap verifies in any process, after any restart, and on a restored Activity.
 */
internal object TapProof {
    const val KEY_BYTES = 32
    private const val ALGORITHM = "HmacSHA256"
    private const val MAC_BYTES = 32
    private val DOMAIN = "pubweb-push-tap-v1".toByteArray(Charsets.US_ASCII)

    fun sign(key: ByteArray, push: Push): String = hex(mac(key, push))

    /** In constant time; a missing proof, or one of another length or form, never matches. */
    fun matches(key: ByteArray, push: Push, proof: String?): Boolean {
        val given = proof?.let { unhex(it) } ?: return false
        val expected = mac(key, push)
        if (given.size != expected.size) return false
        var difference = 0
        for (index in expected.indices) difference = difference or (expected[index].toInt() xor given[index].toInt())
        return difference == 0
    }

    private fun mac(key: ByteArray, push: Push): ByteArray {
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(SecretKeySpec(key, ALGORITHM))
        return mac.doFinal(message(push))
    }

    /**
     * One reading only: each field is marked present or absent and written with its length, char by char, so that no two
     * different pushes give the same bytes (`c="a", d="bc"` against `c="ab", d="c"`; no `l` against an empty one).
     */
    internal fun message(push: Push): ByteArray {
        val out = ByteArrayOutputStream(256)
        out.write(DOMAIN)
        for (field in listOf(push.delivery, push.campaign, push.signature, push.link)) {
            if (field == null) {
                out.write(0)
                continue
            }
            out.write(1)
            val length = field.length
            for (shift in intArrayOf(24, 16, 8, 0)) out.write(length ushr shift)
            for (char in field) {
                out.write(char.code ushr 8)
                out.write(char.code)
            }
        }
        return out.toByteArray()
    }

    private fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            out.append(DIGITS[value ushr 4]).append(DIGITS[value and 0x0F])
        }
        return out.toString()
    }

    /** Null for anything but [MAC_BYTES] bytes of lowercase hex. */
    private fun unhex(text: String): ByteArray? {
        if (text.length != MAC_BYTES * 2) return null
        val out = ByteArray(MAC_BYTES)
        for (index in out.indices) {
            val high = DIGITS.indexOf(text[index * 2])
            val low = DIGITS.indexOf(text[index * 2 + 1])
            if (high < 0 || low < 0) return null
            out[index] = ((high shl 4) or low).toByte()
        }
        return out
    }

    private const val DIGITS = "0123456789abcdef"
}
