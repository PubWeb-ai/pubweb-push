package ai.pubweb.push

internal const val SDK_VERSION = "0.1.0"

/** The channel the library draws on when the app names none or the one it names does not exist. Made at the first push. */
internal const val OWN_CHANNEL_ID = "pubweb_push"

internal const val FCM_TOKEN = "fcm_token"
internal const val FCM_FID = "fcm_fid"

/** Where a call goes: one install of one app on one server. The address is never part of it. */
internal data class Target(
    val install: String,
    val key: String,
    /** Analytics' batch endpoint, from which the push endpoints come. */
    val endpoint: String,
)

/** In memory only, asked for again at every launch. */
internal data class Address(val value: String, val type: String)

/** What a register carries that can change within a launch. The envelope is read when the body is built. */
internal data class Values(
    val target: Target,
    val address: Address,
    val permission: Permission,
    val consent: Boolean?,
)

/** An unregister waiting in `outbox` for an answer that removes it. */
internal data class Unregister(
    val target: Target,
    /** Processes in which it was sent. */
    val tries: Int = 0,
    /** Processes in which it was answered 404. */
    val notFound: Int = 0,
)

internal enum class Permission(val id: String) {
    AUTHORIZED("authorized"),
    NOT_DETERMINED("not_determined"),
    DENIED("denied"),
    ;

    companion object {
        /** The contract's Android rule. [asked] = `permission_asked` exists, or the app asked in this process. */
        fun of(platform: Platform, asked: Boolean): Permission = when {
            platform.enabled && !platform.channelBlocked -> AUTHORIZED
            platform.asksAtRuntime && !platform.granted && !asked -> NOT_DETERMINED
            else -> DENIED
        }
    }
}

/** What the system says about notifications for this app, read without asking anything. */
internal data class Platform(
    /** Notifications are enabled for the app. */
    val enabled: Boolean,
    /** The channel the library draws on, or its group, is blocked. False while that channel does not exist. */
    val channelBlocked: Boolean,
    /** POST_NOTIFICATIONS is granted, or the system has no such permission. */
    val granted: Boolean,
    /** Android 13 and later: notifications need a runtime permission. */
    val asksAtRuntime: Boolean,
)

/** The envelope values the register repeats (contract, Wire), as analytics last described the app. */
internal data class Envelope(
    val appVersion: String,
    val osVersion: String,
    val locale: String,
    val timezone: String,
    val deviceType: String,
)

/** What a POST got: the status code and `Retry-After` in ms when it holds whole seconds above 0. */
internal data class Answer(val code: Int, val retryAfterMs: Long?)

internal fun interface Cancellable {
    fun cancel()
}

/** Runs its tasks one at a time, in the order they came. */
internal interface Worker {
    fun execute(task: () -> Unit)
    fun schedule(delayMs: Long, task: () -> Unit): Cancellable
}
