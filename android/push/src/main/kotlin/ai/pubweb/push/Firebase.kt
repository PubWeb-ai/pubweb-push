package ai.pubweb.push

import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import java.util.concurrent.Executor

/**
 * Where the address comes from. Only this file, [PubWebMessagingService] and the two calls of [PubWebPush] that take a
 * `RemoteMessage` name Firebase.
 */
internal interface Provider {
    /** firebase-messaging 25.1.0 or later is in the app. */
    val available: Boolean

    /**
     * Asks for the address of this launch. An FID arrives through the app's messaging service (`onRegistered`); a
     * registration token, in an app that has not turned FIDs on, arrives in [token], on [executor].
     */
    fun ask(executor: Executor, token: (String) -> Unit)
}

/** Checks for what 25.1.0 added, never a version text: R8 drops BuildConfig, and a const is copied when the library is built. */
internal object Probe {
    fun supports(messaging: () -> Class<*>, service: () -> Class<*>): Boolean = try {
        messaging().getMethod("register")
        service().getMethod("onRegistered", String::class.java)
        true
    } catch (_: LinkageError) {
        // No Firebase Messaging in the app at all.
        false
    } catch (_: ReflectiveOperationException) {
        // One older than 25.1.0.
        false
    } catch (_: SecurityException) {
        false
    }
}

internal object FirebaseProvider : Provider {
    override val available: Boolean by lazy {
        Probe.supports({ FirebaseMessaging::class.java }, { FirebaseMessagingService::class.java })
    }

    @Suppress("DEPRECATION")
    override fun ask(executor: Executor, token: (String) -> Unit) {
        val messaging = try {
            FirebaseMessaging.getInstance()
        } catch (_: Exception) {
            // Firebase is not initialised (no google-services.json): there is no address.
            return
        }
        // Exactly one of the two works: register() when the app turned FIDs on in its manifest
        // (firebase_messaging_installation_id_enabled), getToken() otherwise. The other fails at once, with no request.
        messaging.register().addOnCompleteListener(executor) { registered ->
            if (registered.isSuccessful) return@addOnCompleteListener
            try {
                // getToken() is deprecated by Firebase for FIDs, and still the only address of an app without them.
                messaging.token.addOnSuccessListener(executor) { value -> value?.let(token) }
            } catch (_: Exception) {
                // No address in this launch; the next foreground asks again.
            }
        }
    }
}

/** The data of a message, read only here: the rest of the library sees a plain map. */
internal object FirebaseMessages {
    fun data(message: RemoteMessage?): Map<String, String> = message?.data.orEmpty()
}
