package ai.pubweb.push

import android.app.Activity
import android.content.Context
import android.content.Intent
import com.google.firebase.messaging.RemoteMessage
import java.io.File

/**
 * PubWeb push for the app's own Firebase project. Needs PubWeb Analytics 0.2.0 or later in the same app (0.3.0, its
 * dependency, to record the open as `notification_open`), configured and started, and firebase-messaging 25.1.0 or later,
 * which the app declares itself.
 *
 * Every call returns at once, can come from any thread and never throws: a null from Java is ignored. Disk, JSON and
 * network run on the library's own threads, never on the app's main thread; [handle] draws on Firebase's thread, before
 * it returns. It never shows the system's notification question by itself: [requestPushPermission] is the only call that
 * can.
 *
 * It registers and unregisters the device, draws every PubWeb notification ([handle]) and counts the tap on one
 * ([notificationOpened]).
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

    /** How the library draws a PubWeb notification ([handle]). The first [configure] of a process sets them. */
    class Options @JvmOverloads constructor(
        /** A drawable of the app, for the status bar; 0 = the app's icon. */
        val smallIcon: Int = 0,
        /** An ARGB color, or null. */
        val color: Int? = null,
        /**
         * A channel the app made. When it does not exist, the library's own (`pubweb_push`, made at the first PubWeb push it
         * draws, importance default, named by the string resource `pubweb_push_channel_name`, which the app can replace).
         * The permission reads the state of the channel the library draws on.
         */
        val channelId: String? = null,
        /** What a tap opens, with the push's `pw` as extras; null = the app's launch Activity. */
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

    /**
     * True for a message PubWeb sent: a data message whose `pw` is a JSON object with a string `d`. The app hands every
     * other message to its own code or SDK. Reads `pw` only.
     */
    @JvmStatic
    fun isPubWebNotification(message: RemoteMessage?): Boolean =
        guarded(false) { Payload.read(FirebaseMessages.data(message)[Payload.PW]) != null }

    /**
     * True for the Intent a tap on a PubWeb notification this library drew opened: it carries the push's `pw` and the
     * library's proof of it. An Intent another app made up with the same extras is not: false.
     */
    @JvmStatic
    fun isPubWebNotification(intent: Intent?): Boolean = guarded(false) {
        val tap = tapOf(intent)
        tap != null && engine?.isTap(tap, intent?.getStringExtra(TapExtras.PROOF)) == true
    }

    /**
     * From `onMessageReceived` of the app's own FirebaseMessagingService ([PubWebMessagingService] makes the call itself).
     * False: not PubWeb's, the app handles it. True: PubWeb's, and the library drew it, on [Options.channelId] (or its own
     * channel), or drew nothing: while `PubWeb.optOut()` or [pushOptOut] is in force, while notifications are not allowed,
     * or when the title or the body is missing. It draws before it returns. Works in any process.
     */
    @JvmStatic
    fun handle(context: Context?, message: RemoteMessage?): Boolean = callFor(context, false) { engine ->
        val data = FirebaseMessages.data(message)
        if (data.isEmpty()) false else engine.handle(data)
    }

    /**
     * From `onCreate` and `onNewIntent` of the Activity a tap opens. Counts the open of a PubWeb push once per process (a
     * test push, which carries no campaign, counts nothing) and returns the push's link: `http`, `https`, or a scheme an
     * Activity of the app's own package views; else null. The app opens the link itself, with its own navigation. A tap is
     * read once: the Intent is marked, so a recreated Activity does not count it again, and an Activity opened again from
     * the recent apps counts nothing. An Intent another app made up with the same extras, without the library's proof,
     * counts nothing and gives null. The link is the campaign's: check its host against the app's own list before opening
     * it in a WebView or the app's own navigation. Analytics' `PubWeb.notificationOpened()` stays for notifications PubWeb
     * did not send.
     */
    @JvmStatic
    fun notificationOpened(context: Context?, intent: Intent?): String? = callFor(context, null) { engine ->
        val tap = tapOf(intent)
        val proof = intent?.getStringExtra(TapExtras.PROOF)
        when {
            intent == null || tap == null || !engine.isTap(tap, proof) -> null
            intent.getBooleanExtra(TapExtras.READ, false) -> null
            else -> {
                intent.putExtra(TapExtras.READ, true)
                if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) null else engine.notificationOpened(tap, proof)
            }
        }
    }

    /** The push's values a tap carries, unverified; null for an Intent that carries none. */
    private fun tapOf(intent: Intent?): Push? {
        val delivery = intent?.getStringExtra(TapExtras.DELIVERY) ?: return null
        return Push(
            delivery = delivery,
            campaign = intent.getStringExtra(TapExtras.CAMPAIGN),
            signature = intent.getStringExtra(TapExtras.SIGNATURE),
            link = intent.getStringExtra(TapExtras.LINK),
        )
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
    private fun call(context: Context?, task: (PushEngine) -> Unit) = callFor(context, Unit, task)

    private inline fun <T> callFor(context: Context?, fallback: T, task: (PushEngine) -> T): T = guarded(fallback) {
        val current = engine ?: context?.let { given ->
            synchronized(gate) { engine ?: newEngine(given.applicationContext ?: given).also { engine = it } }
        }
        if (current != null) task(current) else fallback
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
