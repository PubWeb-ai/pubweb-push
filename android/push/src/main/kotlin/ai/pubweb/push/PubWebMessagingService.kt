package ai.pubweb.push

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Draws PubWeb's messages and hands the address Firebase gives to [PubWebPush]. Open: an app can declare it in its
 * manifest with Firebase's messaging action and extend it, or keep its own service and forward [PubWebPush.handle],
 * [PubWebPush.onNewToken] and [PubWebPush.onRegistered] from it instead.
 *
 * An app that extends it and has messages of its own overrides [onMessageReceived]:
 * `if (PubWebPush.handle(this, message)) return`, then its own.
 */
open class PubWebMessagingService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        PubWebPush.handle(applicationContext, message)
    }

    @Deprecated("Firebase replaced registration tokens with FIDs (onRegistered). Kept for apps that have not turned FIDs on.")
    @Suppress("DEPRECATION")
    override fun onNewToken(token: String) {
        super.onNewToken(token)
        PubWebPush.onNewToken(applicationContext, token)
    }

    override fun onRegistered(installationId: String) {
        super.onRegistered(installationId)
        PubWebPush.onRegistered(applicationContext, installationId)
    }
}
