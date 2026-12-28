package ai.pubweb.push

import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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

    fun log(line: String)

    /** The phone was unlocked since it started: the library's folder can be read. */
    val unlocked: Boolean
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
