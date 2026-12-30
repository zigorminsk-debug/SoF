package dev.sof.messenger.push

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dev.sof.messenger.app.SofRuntime
import dev.sof.messenger.core.Logx

/**
 * Приём Google Push: «стук» о том, что собеседник хочет поднять канал (и, возможно,
 * сразу mailbox-конверт с сообщением). Текст переписки в открытом виде в пуше не ходит.
 */
class SofFirebaseMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        Logx.i("push", "новый FCM-токен")
        SofRuntime.onNewFcmToken(token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        if (data["sof"] != "knock") {
            Logx.i("push", "игнорирую push без sof=knock")
            return
        }
        SofRuntime.onKnock(applicationContext, data)
    }
}
