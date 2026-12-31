package com.eddigits.eddido.cloud

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Hears that the shared list was changed by someone else. Pop-ups come over the same line; those are
 * Eddi Station's to show, and so are new versions of this app, which it finds for all of the user's apps.
 */
class PushService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        if (!isNews(message.data)) return
        // Android gives a message some twenty seconds.
        runBlocking { withTimeoutOrNull(15_000) { Cloud.sync(this@PushService) } }
    }

    /** Google dropped messages that waited too long. */
    override fun onDeletedMessages() = Cloud.soon(this)

    override fun onNewToken(token: String) = Cloud.listen(this)

    companion object {
        /** Not for a change that was made here. */
        internal fun isNews(data: Map<String, String>): Boolean = "list" in data && data["by"] != "eddido"
    }
}
