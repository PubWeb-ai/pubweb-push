package ai.pubweb.push

import android.app.Activity
import android.content.Context
import java.io.File

/**
 * PubWeb push for the app's own Firebase project. Needs PubWeb Analytics 0.2.0 or later in the same app,
 * configured and started, and firebase-messaging 25.1.0 or later, which the app declares itself.
 *
 * Every call returns at once, can come from any thread and never throws: a null from Java is ignored. Disk, JSON and
 * network run on the library's own threads, never on the app's main thread. It never shows the system's notification
 * question by itself: [requestPushPermission] is the only call that can.
 *
 * This version registers and unregisters the device. It draws no notification and counts no open yet.
 */
object PubWebPush {
    const val VERSION: String = SDK_VERSION

    /** What the library is doing. [id] is the contract's text, the same on iOS. */
    enum class Status(val id: String) {
        /** The PubWeb Analytics in the app is older than 0.2.0. Nothing is sent. */
        INCOMPATIBLE("incompatible"),

        /** firebase-messaging is missing or older than 25.1.0. Nothing is sent. */
        PROVIDER_MISSING("provider_missing"),
        NOT_CONFIGURED("not_configured"),
        ANALYTICS_OPTED_OUT("analytics_opted_out"),
        PUSH_OPTED_OUT("push_opted_out"),

        /** Analytics is not configured or not started, has no install id, or the app has not come to the screen yet. */
        WAITING_FOR_ANALYTICS("waiting_for_analytics"),
        NO_ADDRESS("no_address"),
        REFUSED("refused"),
        REGISTERING("registering"),
        REGISTERED("registered"),
        ;

        override fun toString(): String = id
    }

    /**
     * Kept for the notifications a later version draws. [channelId] already counts: the permission reads that channel's
     * state when it exists.
     */
    class Options @JvmOverloads constructor(
        /** A drawable of the app; 0 = the app's icon. */
        val smallIcon: Int = 0,
        /** An ARGB color, or null. */
        val color: Int? = null,
        /** A channel the app made; when it does not exist, the library's own. */
        val channelId: String? = null,
        /** What a tap opens; null = the app's launch Activity. */
        val openActivity: Class<out Activity>? = null,
    )

    /** The answer of [requestPushPermission], on the main thread. */
    fun interface PermissionCallback {
        /** True when notifications are allowed after the question (`authorized`). */
        fun onResult(allowed: Boolean)
    }

    private val gate = Any()

    @Volatile
    private var engine: PushEngine? = null

    /**
     * At every launch, in `Application.onCreate`, before or after `PubWeb.configure`, also when the person has turned the
     * statistics off: it is the call that sends an unregister still owed. Shows no question. A second call does nothing.
     */
    @JvmStatic
    @JvmOverloads
    fun configure(context: Context?, options: Options? = null) = call(context) { it.configure(options ?: Options()) }

    /** From the app's FirebaseMessagingService (PubWebMessagingService makes the call itself). Ignored once an FID came. */
    @JvmStatic
    fun onNewToken(context: Context?, token: String?) = call(context) { it.setAddress(token, fid = false) }

    /** From the app's FirebaseMessagingService `onRegistered`: the Firebase installation id. */
    @JvmStatic
    fun onRegistered(context: Context?, fid: String?) = call(context) { it.setAddress(fid, fid = true) }

    /**
     * The only call that can show the system question (Android 13 and later), in context, after the app's own
     * explanation. When the permission is already granted, or the system has no question to show, [onResult] gets the
     * current state at once.
     */
    @JvmStatic
    fun requestPushPermission(activity: Activity?, onResult: PermissionCallback?) {
        if (activity == null) return
        call(activity) { engine -> engine.requestPermission(activity) { allowed -> onResult?.onResult(allowed) } }
    }

    /** Stops PubWeb pushes to this device, for this launch and the next ones. Works before [configure] too. */
    @JvmStatic
    fun pushOptOut(context: Context?) = call(context) { it.pushOptOut() }

    /** Allows them again and registers at once. Works before [configure] too. */
    @JvmStatic
    fun pushOptIn(context: Context?) = call(context) { it.pushOptIn() }

    /**
     * True = the person agreed to promotional pushes in the app's own screen; false = no; null = not asked. Only true lets
     * promotions through. Kept on the device and sent with every register. Works before [configure] too.
     */
    @JvmStatic
    fun setPushMarketingConsent(context: Context?, granted: Boolean?) = call(context) { it.setConsent(granted) }

    /** This install's id, for "Send test" in the PubWeb panel. Null until analytics has read its files in this launch. */
    @JvmStatic
    val installId: String?
        get() = guarded(null) {
            engine?.installId ?: LiveAnalytics.bridgeLevel().takeIf { it >= 1 }?.let { LiveAnalytics.installIdOrNull() }
        }

    @JvmStatic
    val status: Status
        get() = guarded(Status.NOT_CONFIGURED) {
            engine?.status ?: when {
                LiveAnalytics.bridgeLevel() < 1 -> Status.INCOMPATIBLE
                !FirebaseProvider.available -> Status.PROVIDER_MISSING
                else -> Status.NOT_CONFIGURED
            }
        }

    /** The engine exists from the first call that brings a context. */
    private fun call(context: Context?, task: (PushEngine) -> Unit) {
        guarded(Unit) {
            val current = engine ?: context?.let { given ->
                synchronized(gate) { engine ?: newEngine(given.applicationContext ?: given).also { engine = it } }
            }
            if (current != null) task(current)
        }
    }

    private fun newEngine(context: Context): PushEngine {
        val system = AndroidSystem(context)
        return PushEngine(
            analytics = LiveAnalytics(context),
            system = system,
            provider = FirebaseProvider,
            files = Files({ File(context.noBackupFilesDir, "pubweb-push") }, { system.unlocked }),
            work = SerialWorker("pubweb-push"),
            net = SerialWorker("pubweb-push-network"),
        )
    }

    private inline fun <T> guarded(fallback: T, task: () -> T): T = try {
        task()
    } catch (_: Exception) {
        fallback
    } catch (_: LinkageError) {
        fallback
    }
}
