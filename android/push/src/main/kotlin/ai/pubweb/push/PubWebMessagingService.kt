package ai.pubweb.push

import com.google.firebase.messaging.FirebaseMessagingService

/**
 * Hands the address Firebase gives to [PubWebPush]. Open: an app can declare it in its manifest with Firebase's messaging
 * action and extend it, or forward [PubWebPush.onNewToken] and [PubWebPush.onRegistered] from its own service instead.
 *
 * This version draws no notification: a PubWeb message reaches [onMessageReceived] like any other.
 */
open class PubWebMessagingService : FirebaseMessagingService() {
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
