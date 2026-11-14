package jp.example.smsgateshare

import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlin.concurrent.thread

/**
 * 通知の「返信」ボタン（インライン返信）から直接SMSを送信するレシーバー。
 */
class SmsReplyReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_REPLY = "jp.example.smsgateshare.action.REPLY"
        const val EXTRA_ADDRESS = "jp.example.smsgateshare.extra.REPLY_ADDRESS"
        const val EXTRA_NOTIFICATION_ID = "jp.example.smsgateshare.extra.REPLY_NOTIFICATION_ID"
        const val KEY_REPLY_TEXT = "reply_text"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val address = intent.getStringExtra(EXTRA_ADDRESS)?.takeIf { it.isNotBlank() } ?: return
        val text = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(KEY_REPLY_TEXT)?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return

        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, SmsApi.notificationIdFor(address))
        val manager = context.getSystemService(NotificationManager::class.java)

        // インライン返信の入力欄が待機状態のままにならないよう、まず送信中を表示する。
        manager?.notify(notificationId, statusNotification(context, "$address へ送信中…", text))

        val pendingResult = goAsync()
        thread {
            try {
                SmsApi.sendSms(address, text)
                manager?.cancel(notificationId)
            } catch (e: Exception) {
                Log.e("SmsReplyReceiver", "返信の送信に失敗しました", e)
                val name = SmsApi.contactName(context, address)
                manager?.notify(
                    notificationId,
                    statusNotification(context, "送信できませんでした（$name）", e.message ?: "接続エラー")
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun statusNotification(context: Context, title: String, text: String): Notification =
        Notification.Builder(context, SmsApi.CHANNEL_INCOMING)
            .setSmallIcon(android.R.drawable.sym_action_email)
            .setContentTitle(title)
            .setContentText(text)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .build()
}
