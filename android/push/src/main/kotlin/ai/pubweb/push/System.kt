package ai.pubweb.push

import android.annotation.TargetApi
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.StrictMode
import android.os.UserManager
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** What this library asks of Android, apart from its files and Firebase. */
internal interface PushSystem {
    /** Reads the notification state. Asks nothing and shows nothing. */
    fun platform(channelId: String?): Platform

    /** [foreground] runs each time the app comes to the screen. */
    fun follow(foreground: () -> Unit)

    /** Shows the system question for POST_NOTIFICATIONS over [activity]; [done] runs once, on any thread, after it. */
    fun askPermission(activity: Activity, done: () -> Unit)

    fun onMain(task: () -> Unit)

    /** The caller runs on the app's main thread. */
    val onMainThread: Boolean

    /** The app made a channel with this id. False below Android 8, which has no channels. */
    fun channelExists(id: String): Boolean

    /** Makes the library's own channel, or gives it the name the app's resources hold now. Nothing below Android 8. */
    fun makeOwnChannel()

    /** Posts [notice]; a tap opens its Activity with the push's `pw`. */
    fun notify(notice: Notice)

    /** An Activity of the app's own package views [link]. */
    fun viewsLink(link: String): Boolean

    /** [task] reads a small file on the caller's thread, which may be the main one, without the app's StrictMode objecting. */
    fun <T> readingDisk(task: () -> T): T

    fun log(line: String)

    /** The phone was unlocked since it started: the library's folder can be read. */
    val unlocked: Boolean
}

/** What a tap on a PubWeb notification carries to the Activity it opens: the push's `pw`, as plain strings. */
internal object TapExtras {
    const val CAMPAIGN = "ai.pubweb.push.c"
    const val DELIVERY = "ai.pubweb.push.d"
    const val SIGNATURE = "ai.pubweb.push.t"
    const val LINK = "ai.pubweb.push.l"

    /** [TapProof] of the four above: only the library can make it. */
    const val PROOF = "ai.pubweb.push.proof"

    /** Set on the Intent once `notificationOpened` read it: a recreated Activity gets the same Intent back. */
    const val READ = "ai.pubweb.push.read"

    /** The notifications of the library, one per delivery, apart from the app's own (a tag of their own). */
    const val TAG = "ai.pubweb.push:"
}

internal class AndroidSystem(private val context: Context) : PushSystem {
    override fun platform(channelId: String?): Platform {
        val asks = Build.VERSION.SDK_INT >= 33
        return try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            Platform(
                enabled = manager?.areNotificationsEnabled() == true,
                channelBlocked = manager?.let { blocked(it, channelId) } == true,
                granted = !asks || context.checkSelfPermission(POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
                asksAtRuntime = asks,
            )
        } catch (_: Exception) {
            Platform(enabled = false, channelBlocked = false, granted = !asks, asksAtRuntime = asks)
        }
    }

    /** The app's channel when it exists, else the library's own; and its group. */
    private fun blocked(manager: NotificationManager, channelId: String?): Boolean {
        if (Build.VERSION.SDK_INT < 26) return false
        val channel = channelId?.let { manager.getNotificationChannel(it) }
            ?: manager.getNotificationChannel(OWN_CHANNEL_ID)
            ?: return false
        if (channel.importance == NotificationManager.IMPORTANCE_NONE) return true
        if (Build.VERSION.SDK_INT < 28) return false
        return channel.group?.let { manager.getNotificationChannelGroup(it) }?.isBlocked == true
    }

    override fun follow(foreground: () -> Unit) = onMain {
        try {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_START) foreground() },
            )
        } catch (_: Throwable) {
            // Without ProcessLifecycleOwner the permission is read at configure and after requestPushPermission only.
        }
    }

    override fun askPermission(activity: Activity, done: () -> Unit) = onMain {
        val id = PermissionRequests.add(done)
        try {
            activity.startActivity(Intent(activity, PermissionActivity::class.java).putExtra(PermissionActivity.EXTRA_ID, id))
        } catch (_: Exception) {
            PermissionRequests.finish(id)
        }
    }

    override fun onMain(task: () -> Unit) {
        val main = Looper.getMainLooper()
        if (Looper.myLooper() == main) task() else Handler(main).post(task)
    }

    override val onMainThread: Boolean get() = Looper.myLooper() == Looper.getMainLooper()

    private val notifications: NotificationManager?
        get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    override fun channelExists(id: String): Boolean =
        Build.VERSION.SDK_INT >= 26 && notifications?.getNotificationChannel(id) != null

    override fun makeOwnChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        // The name is a resource of the library, which the app replaces with its own string of the same name.
        val name = context.getString(R.string.pubweb_push_channel_name)
        notifications?.createNotificationChannel(NotificationChannel(OWN_CHANNEL_ID, name, NotificationManager.IMPORTANCE_DEFAULT))
    }

    override fun notify(notice: Notice) {
        val manager = notifications ?: return
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(context, notice.channel)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        builder.setSmallIcon(icon(notice.smallIcon))
            .setContentTitle(notice.title)
            .setContentText(notice.body)
            .setStyle(Notification.BigTextStyle().bigText(notice.body))
            .setAutoCancel(true)
        notice.color?.let { builder.setColor(it) }
        tap(notice)?.let { builder.setContentIntent(it) }
        manager.notify(TapExtras.TAG + notice.push.delivery, 1, builder.build())
    }

    /** The Activity a tap opens, with the push's `pw`. Without one the notification still shows, with no tap. */
    private fun tap(notice: Notice): PendingIntent? {
        val intent = notice.openActivity?.let { Intent(context, it) }
            ?: context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: return null
        // As Firebase opens the app for a notification it draws itself.
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val push = notice.push
        intent.putExtra(TapExtras.DELIVERY, push.delivery)
        push.campaign?.let { intent.putExtra(TapExtras.CAMPAIGN, it) }
        push.signature?.let { intent.putExtra(TapExtras.SIGNATURE, it) }
        push.link?.let { intent.putExtra(TapExtras.LINK, it) }
        notice.proof?.let { intent.putExtra(TapExtras.PROOF, it) }
        // One per delivery: the extras do not tell two PendingIntents apart, the request code does.
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        return PendingIntent.getActivity(context, push.delivery.hashCode(), intent, flags)
    }

    /** The app's choice, else its own icon, else the system's: as Firebase, which a bad icon would crash. */
    private fun icon(given: Int): Int = listOf(given, context.applicationInfo.icon).firstOrNull { it != 0 && drawable(it) }
        ?: android.R.drawable.sym_def_app_icon

    /** Android 8.0 cannot draw an adaptive icon in the status bar. */
    private fun drawable(id: Int): Boolean = try {
        val image = context.resources.getDrawable(id, null)
        image != null && !(Build.VERSION.SDK_INT == 26 && adaptive(image))
    } catch (_: Resources.NotFoundException) {
        false
    }

    @TargetApi(26)
    private fun adaptive(image: Drawable): Boolean = image is AdaptiveIconDrawable

    override fun <T> readingDisk(task: () -> T): T {
        val policy = StrictMode.allowThreadDiskReads()
        try {
            return task()
        } finally {
            StrictMode.setThreadPolicy(policy)
        }
    }

    override fun viewsLink(link: String): Boolean = try {
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(link)).setPackage(context.packageName)
        context.packageManager.queryIntentActivities(view, 0).isNotEmpty()
    } catch (_: Exception) {
        false
    }

    override fun log(line: String) {
        Log.w("PubWebPush", line)
    }

    override val unlocked: Boolean
        get() = try {
            (context.getSystemService(Context.USER_SERVICE) as? UserManager)?.isUserUnlocked != false
        } catch (_: Exception) {
            true
        }

    companion object {
        const val POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"
    }
}

/** The callbacks of the questions shown, until the system answers them. */
internal object PermissionRequests {
    private val next = AtomicLong()
    private val pending = ConcurrentHashMap<Long, () -> Unit>()

    fun add(done: () -> Unit): Long = next.incrementAndGet().also { pending[it] = done }

    /** Once per question. */
    fun finish(id: Long) {
        try {
            pending.remove(id)?.invoke()
        } catch (_: Exception) {
            // The app's own failure is not the library's.
        }
    }
}

/**
 * Transparent, and finished as soon as the system answers. It exists because the answer to `requestPermissions` goes to
 * the Activity that asked, and the app's own Activity is not the library's to change.
 */
class PermissionActivity : Activity() {
    private val id get() = intent?.getLongExtra(EXTRA_ID, 0L) ?: 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Recreated while the question is open, it waits for the answer the system gives the new one.
        if (savedInstanceState != null) return
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(AndroidSystem.POST_NOTIFICATIONS), REQUEST)
        } else {
            close()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        close()
    }

    override fun onDestroy() {
        super.onDestroy()
        // Also when it is closed some other way: the app always hears back.
        if (isFinishing) PermissionRequests.finish(id)
    }

    private fun close() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
        PermissionRequests.finish(id)
    }

    internal companion object {
        const val EXTRA_ID = "ai.pubweb.push.permission_request"
        private const val REQUEST = 0x7057
    }
}
