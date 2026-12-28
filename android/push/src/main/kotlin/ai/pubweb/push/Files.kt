package ai.pubweb.push

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException
import java.security.SecureRandom

/**
 * The library's folder, `noBackupFilesDir/pubweb-push/`, next to analytics' own, which it never touches. The address is
 * never written here. [folder] is asked on the first use, because finding it is already disk work.
 */
internal class Files(folder: () -> File, private val unlocked: () -> Boolean = { true }) {
    private val root by lazy(folder)

    /** What the folder holds. A missing folder holds nothing. */
    data class Found(
        val optedOut: Boolean = false,
        val consent: Boolean? = null,
        val outbox: List<Unregister> = emptyList(),
        val opens: List<Open> = emptyList(),
        val registered: Target? = null,
        val previous: List<Target> = emptyList(),
        val asked: Boolean = false,
    )

    /** What drawing a push needs to know, read in any process (contract, Payload). */
    data class Seen(
        val optedOut: Boolean,
        /** What `registered` names: the install of the last register that left, until its unregister left `outbox`. */
        val registered: Target?,
        /** The installs whose unregister waits in `outbox`: an opt-out under way for each. */
        val unregistering: Set<Target>,
    )

    /**
     * Throws while the folder cannot be read (the phone is still locked after a reboot). Deletes every other file, such
     * as one a kill left in the middle of a write. A file that cannot be decoded is as good as none: the next write
     * replaces it.
     */
    fun read(): Found {
        if (!unlocked()) throw IOException("locked")
        if (!root.exists()) return Found()
        val names = root.list() ?: throw IOException("unreadable")
        for (name in names) if (name !in NAMES) File(root, name).delete()
        return Found(
            optedOut = exists(OPTED_OUT),
            consent = when (text(CONSENT)?.trim()) {
                "true" -> true
                "false" -> false
                else -> null
            },
            outbox = records(OUTBOX).mapNotNull { unregister(it) },
            opens = records(OUTBOX).mapNotNull { open(it) },
            registered = records(REGISTERED).firstNotNullOfOrNull { target(it) },
            previous = records(PREVIOUS).mapNotNull { target(it) }.distinct(),
            asked = exists(PERMISSION_ASKED),
        )
    }

    /**
     * Reads only, also in another process of the app: unlike [read], it never deletes a file, since the main process may be
     * in the middle of a write. Throws while the folder cannot be read.
     */
    fun peek(): Seen {
        if (!unlocked()) throw IOException("locked")
        if (!root.exists()) return Seen(optedOut = false, registered = null, unregistering = emptySet())
        if (root.list() == null) throw IOException("unreadable")
        return Seen(
            optedOut = exists(OPTED_OUT),
            registered = records(REGISTERED).firstNotNullOfOrNull { target(it) },
            unregistering = records(OUTBOX).mapNotNull { unregister(it)?.target }.toSet(),
        )
    }

    /**
     * The key that signs the taps of the notifications the library draws (`tap_key`, [TapProof.KEY_BYTES] random bytes),
     * made once, at the first notification drawn ([create]), and the same ever after. Made under a lock of the file itself,
     * so that two processes drawing their first push at once end with one key; one a kill left short is made again. Null
     * when there is none yet and [create] is false, or when the folder cannot be read or written.
     */
    fun tapKey(create: Boolean): ByteArray? {
        if (!unlocked()) return null
        val file = File(root, TAP_KEY)
        if (!create && !file.exists()) return null
        // One holder of the file's lock per process: a second channel of the same process would throw.
        return synchronized(KEY_GATE) {
            try {
                if (create) root.mkdirs()
                RandomAccessFile(file, "rw").use { access ->
                    access.channel.lock()
                    val kept = ByteArray(minOf(access.length(), TapProof.KEY_BYTES + 1L).toInt())
                    access.readFully(kept)
                    when {
                        kept.size == TapProof.KEY_BYTES -> kept
                        !create -> null
                        else -> {
                            val key = ByteArray(TapProof.KEY_BYTES).also { SecureRandom().nextBytes(it) }
                            access.setLength(0)
                            access.write(key)
                            access.fd.sync()
                            key
                        }
                    }
                }
            } catch (_: IOException) {
                null
            } catch (_: OverlappingFileLockException) {
                null
            } catch (_: SecurityException) {
                null
            }
        }
    }

    fun exists(name: String): Boolean = File(root, name).exists()

    /** An empty file that says something by being there, so it fits on a full disk. False when it could not be made. */
    fun mark(name: String): Boolean = quietly {
        root.mkdirs()
        FileOutputStream(File(root, name)).use { it.fd.sync() }
    }

    /** True when the file is gone, also when it never existed. */
    fun remove(name: String): Boolean {
        val file = File(root, name)
        return !file.exists() || file.delete()
    }

    fun writeConsent(consent: Boolean?): Boolean =
        if (consent == null) remove(CONSENT) else replace(CONSENT, consent.toString())

    /** The unregisters and the opens in one file, the unregisters first, each kind oldest first. */
    fun writeOutbox(entries: List<Unregister>, opens: List<Open> = emptyList()): Boolean =
        if (entries.isEmpty() && opens.isEmpty()) {
            remove(OUTBOX)
        } else {
            val unregisters = entries.joinToString("") { record("unregister", *fields(it.target), "${it.tries}", "${it.notFound}") }
            val taps = opens.joinToString("") {
                record("open", *fields(it.target), it.campaign, it.delivery, it.signature, "${it.at}")
            }
            replace(OUTBOX, unregisters + taps)
        }

    fun writeRegistered(target: Target?): Boolean =
        if (target == null) remove(REGISTERED) else replace(REGISTERED, record(*fields(target)))

    fun writePrevious(targets: List<Target>): Boolean =
        if (targets.isEmpty()) remove(PREVIOUS) else replace(PREVIOUS, targets.joinToString("") { record(*fields(it)) })

    /** Replaces the file whole: a kill leaves the old one, or the new one, never half of one. */
    private fun replace(name: String, text: String): Boolean = quietly {
        root.mkdirs()
        val tmp = File(root, "$name.tmp")
        try {
            FileOutputStream(tmp).use {
                it.write(text.toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            if (!tmp.renameTo(File(root, name))) throw IOException("cannot replace $name")
        } catch (failure: IOException) {
            tmp.delete()
            throw failure
        }
    }

    private fun text(name: String): String? {
        val file = File(root, name)
        return if (file.exists()) file.readText(Charsets.UTF_8) else null
    }

    /** The complete records of a file: one that a power cut left without its end spoils only itself. */
    private fun records(name: String): List<List<String>> = text(name).orEmpty().split('\n').mapNotNull { line ->
        val parts = line.split('\t')
        if (parts.size < 2 || parts.last() != ".") null else parts.dropLast(1).map { unescape(it) }
    }

    private fun unregister(parts: List<String>): Unregister? {
        if (parts.size != 6 || parts[0] != "unregister") return null
        val target = target(parts.subList(1, 4)) ?: return null
        return Unregister(target, parts[4].toIntOrNull() ?: return null, parts[5].toIntOrNull() ?: return null)
    }

    private fun open(parts: List<String>): Open? {
        if (parts.size != 8 || parts[0] != "open" || parts.subList(4, 7).any { it.isEmpty() }) return null
        val target = target(parts.subList(1, 4)) ?: return null
        return Open(target, parts[4], parts[5], parts[6], parts[7].toLongOrNull() ?: return null)
    }

    private fun target(parts: List<String>): Target? {
        if (parts.size != 3 || parts.any { it.isEmpty() }) return null
        return Target(parts[0], parts[1], parts[2])
    }

    private fun fields(target: Target) = arrayOf(target.install, target.key, target.endpoint)

    /** The line break first and the dot last, as in analytics' queue. */
    private fun record(vararg fields: String): String = fields.joinToString("\t", prefix = "\n", postfix = "\t.") { escape(it) }

    private fun escape(value: String): String =
        value.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")

    private fun unescape(value: String): String = ESCAPED.replace(value) {
        when (it.value) {
            "\\t" -> "\t"
            "\\n" -> "\n"
            "\\r" -> "\r"
            else -> "\\"
        }
    }

    /** False when the disk is full or the folder hidden. The copy in memory is the one in use. */
    private inline fun quietly(write: () -> Unit): Boolean = try {
        write()
        true
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    companion object {
        const val OPTED_OUT = "push_opted_out"
        const val CONSENT = "consent"
        const val OUTBOX = "outbox"
        const val REGISTERED = "registered"
        const val PREVIOUS = "previous_install"
        const val PERMISSION_ASKED = "permission_asked"
        const val TAP_KEY = "tap_key"

        /** All it keeps. Any other file is deleted when the folder opens: a new one must be added here. */
        val NAMES = setOf(OPTED_OUT, CONSENT, OUTBOX, REGISTERED, PREVIOUS, PERMISSION_ASKED, TAP_KEY)

        private val KEY_GATE = Any()
        private val ESCAPED = Regex("\\\\[tnr\\\\]")
    }
}
