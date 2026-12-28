package ai.pubweb.push

/**
 * What the library reads of a PubWeb data message: `pw`, `title` and `body`, nothing else (contract, Payload). `pw` is the
 * iOS object as JSON text.
 */
internal data class Push(
    /** The delivery: this push to this device. Its presence is what makes a message PubWeb's. */
    val delivery: String,
    val campaign: String?,
    val signature: String?,
    val link: String?,
) {
    /**
     * The three values that make an open count are there, each in its form: `c` and `d` lowercase UUIDs, `t` a non-empty
     * string. False for a test push (`d` only) and for anything that is not in those forms.
     */
    val counted: Boolean
        get() = campaign != null && !signature.isNullOrEmpty() && Payload.isLowerUuid(campaign) &&
            Payload.isLowerUuid(delivery)

    /**
     * The push's link when its scheme is `http` or `https`, or one an Activity of the app's own package views ([viewed]
     * asks); null for anything else, for a relative link and for none. Returned as the push wrote it.
     */
    fun url(viewed: (String) -> Boolean): String? {
        val link = link?.takeIf { text -> text.isNotEmpty() && text.none { it.isWhitespace() || it.isISOControl() } }
            ?: return null
        val scheme = SCHEME.find(link)?.groupValues?.get(1)?.lowercase() ?: return null
        return link.takeIf { scheme == "http" || scheme == "https" || viewed(it) }
    }

    private companion object {
        /** RFC 3986: a letter, then letters, digits, `+`, `-` or `.`, then the colon. */
        val SCHEME = Regex("^([A-Za-z][A-Za-z0-9+.\\-]*):")
    }
}

internal object Payload {
    const val PW = "pw"
    const val TITLE = "title"
    const val BODY = "body"

    private val lowerUuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    /** Null when [pw] is missing, is not one JSON object, or has no string `d`: the message is not PubWeb's. */
    fun read(pw: String?): Push? {
        val fields = Json.strings(pw ?: return null) ?: return null
        val delivery = fields["d"] ?: return null
        return Push(delivery, fields["c"], fields["t"], fields["l"])
    }

    /** The whole text, not a piece of it. */
    fun isLowerUuid(text: String): Boolean = lowerUuid.matches(text)
}

/**
 * Just enough JSON to read `pw`: one object, whose members with a string value it returns; members of any other type are
 * read and left out. By hand, as [Wire] writes by hand: `org.json` is a stub in the JVM tests.
 */
internal object Json {
    private const val MAX_DEPTH = 32

    /** Null when [text] is not exactly one JSON object (white space around it aside). */
    fun strings(text: String): Map<String, String>? = try {
        val reader = Reader(text)
        reader.space()
        val fields = reader.obj(0)
        reader.space()
        if (reader.done) fields else null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: IndexOutOfBoundsException) {
        null
    }

    private class Reader(private val text: String) {
        private var at = 0
        val done: Boolean get() = at == text.length

        fun space() {
            while (at < text.length && text[at] in " \t\n\r") at += 1
        }

        /** An object at [at]: its string members. */
        fun obj(depth: Int): Map<String, String> {
            require(depth < MAX_DEPTH)
            expect('{')
            val fields = LinkedHashMap<String, String>()
            space()
            if (peek() == '}') {
                at += 1
                return fields
            }
            while (true) {
                space()
                val name = string()
                space()
                expect(':')
                space()
                val value = value(depth + 1)
                if (value is String) fields[name] = value else fields.remove(name)
                space()
                when (next()) {
                    ',' -> continue
                    '}' -> return fields
                    else -> throw IllegalArgumentException()
                }
            }
        }

        /** Any value; a string comes back as itself, anything else as [Unit]. */
        private fun value(depth: Int): Any = when (peek()) {
            '"' -> string()
            '{' -> obj(depth).let { }
            '[' -> array(depth)
            't' -> word("true")
            'f' -> word("false")
            'n' -> word("null")
            else -> number()
        }

        private fun array(depth: Int) {
            require(depth < MAX_DEPTH)
            expect('[')
            space()
            if (peek() == ']') {
                at += 1
                return
            }
            while (true) {
                space()
                value(depth + 1)
                space()
                when (next()) {
                    ',' -> continue
                    ']' -> return
                    else -> throw IllegalArgumentException()
                }
            }
        }

        private fun word(word: String) {
            require(text.startsWith(word, at))
            at += word.length
        }

        private fun number() {
            val start = at
            if (peek() == '-') at += 1
            digits(leadingZero = true)
            if (at < text.length && text[at] == '.') {
                at += 1
                digits(leadingZero = false)
            }
            if (at < text.length && text[at] in "eE") {
                at += 1
                if (at < text.length && text[at] in "+-") at += 1
                digits(leadingZero = false)
            }
            require(at > start)
        }

        /** At least one digit; with [leadingZero], a 0 is the whole integer part. */
        private fun digits(leadingZero: Boolean) {
            val start = at
            if (leadingZero && at < text.length && text[at] == '0') {
                at += 1
                return
            }
            while (at < text.length && text[at] in '0'..'9') at += 1
            require(at > start)
        }

        private fun string(): String {
            expect('"')
            val out = StringBuilder()
            while (true) {
                val char = next()
                when {
                    char == '"' -> return out.toString()
                    char == '\\' -> out.append(escaped())
                    char < ' ' -> throw IllegalArgumentException()
                    else -> out.append(char)
                }
            }
        }

        private fun escaped(): Char = when (next()) {
            '"' -> '"'
            '\\' -> '\\'
            '/' -> '/'
            'b' -> '\b'
            'f' -> '\u000C'
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'u' -> {
                val hex = text.substring(at, at + 4)
                require(hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' })
                at += 4
                hex.toInt(16).toChar()
            }
            else -> throw IllegalArgumentException()
        }

        private fun peek(): Char = text[at]

        private fun next(): Char = text[at++]

        private fun expect(char: Char) {
            require(next() == char)
        }
    }
}
