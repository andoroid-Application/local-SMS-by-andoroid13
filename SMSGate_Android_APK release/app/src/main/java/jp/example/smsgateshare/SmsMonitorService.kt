package jp.example.smsgateshare

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import kotlin.concurrent.thread

class SmsMonitorService : Service() {

    companion object {
        private const val FOREGROUND_ID = 1001
        private const val MAX_SEEN = 1000
    }

    private var running = false
    private var seeded = false

    // 通知済みメッセージの判定用。電話番号は国内形式に統一し、本文と受信日時で同一性を判定する。
    private val seenKeys = LinkedHashSet<String>()

    override fun onCreate() {
        super.onCreate()
        SmsApi.ensureNotificationChannels(this)
        startForeground(FOREGROUND_ID, makeForegroundNotification())
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        if (!running) {
            running = true
            thread {
                monitorLoop()
            }
        }
        return START_STICKY
    }

    private fun monitorLoop() {
        while (running) {
            try {
                val messages = getMessages()
                val newMessages = messages.filter { seenKeys.add(messageKey(it)) }

                // 初回は既存の受信履歴を基準として取り込むだけで通知しない
                if (seeded) newMessages.forEach { showIncomingNotification(it) }
                seeded = true
                trimSeenKeys()

            } catch (e: Exception) {
                Log.e("SmsMonitor", "監視エラー", e)
            }

            Thread.sleep(10000)
        }
    }

    // 本文と受信日時が一致し、電話番号（国内形式）も一致するものは同一メッセージとみなす。
    private fun messageKey(o: JSONObject): String {
        val address = SmsApi.normalizeNumber(
            firstValue(o, "sender", "phoneNumber", "phone", "address", "from")
        )
        val body = firstValue(o, "contentPreview", "text", "message", "body", "content")
        val rawDate = firstValue(o, "createdAt", "date", "timestamp", "receivedAt")
        val time = SmsApi.parseTime(rawDate)
        val stamp = if (time > 0) (time / 1000).toString() else rawDate
        return "$address|$body|$stamp"
    }

    private fun trimSeenKeys() {
        if (seenKeys.size <= MAX_SEEN) return
        val keep = seenKeys.toList().takeLast(MAX_SEEN / 2)
        seenKeys.clear()
        seenKeys.addAll(keep)
    }

    private fun getMessages(): List<JSONObject> {
        val json = SmsApi.fetchInbox().trim()
        val result = mutableListOf<JSONObject>()
        if (json.isEmpty()) return result

        if (json.startsWith("[")) {
            val array = JSONArray(json)
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let { result.add(it) }
            }
        } else {
            val obj = JSONObject(json)
            val keys = listOf("messages", "items", "data", "results")
            for (key in keys) {
                val array = obj.optJSONArray(key)
                if (array != null) {
                    for (i in 0 until array.length()) {
                        array.optJSONObject(i)?.let { result.add(it) }
                    }
                    break
                }
            }
        }
        return result
    }

    private fun firstValue(o: JSONObject?, vararg keys: String): String {
        if (o == null) return ""
        for (key in keys) {
            val value = o.opt(key)
            if (value != null && value != JSONObject.NULL) {
                val s = value.toString().trim()
                if (s.isNotEmpty() && s != "null") return s
            }
        }
        return ""
    }

    /** 相手の名前・電話番号・本文を表示し、タップで会話を開き、通知からそのまま返信できる通知を出す。 */
    private fun showIncomingNotification(o: JSONObject) {
        val address = SmsApi.normalizeNumber(
            firstValue(o, "sender", "phoneNumber", "phone", "address", "from")
        ).ifBlank { "番号不明" }
        val body = firstValue(o, "contentPreview", "text", "message", "body", "content")
            .ifBlank { "(本文なし)" }
        val parsedTime = SmsApi.parseTime(firstValue(o, "createdAt", "date", "timestamp", "receivedAt"))
        val timestamp = if (parsedTime > 0) parsedTime else System.currentTimeMillis()

        val name = SmsApi.contactName(this, address)
        val hasName = name.isNotBlank() && name != address
        val notificationId = SmsApi.notificationIdFor(address)

        val openPending = PendingIntent.getActivity(
            this,
            notificationId,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(SmsApi.EXTRA_OPEN_ADDRESS, address)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // 通知の「返信」から直接返信する（インライン返信）
        val replyPending = PendingIntent.getBroadcast(
            this,
            notificationId,
            Intent(this, SmsReplyReceiver::class.java).apply {
                action = SmsReplyReceiver.ACTION_REPLY
                putExtra(SmsReplyReceiver.EXTRA_ADDRESS, address)
                putExtra(SmsReplyReceiver.EXTRA_NOTIFICATION_ID, notificationId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        val replyAction = Notification.Action.Builder(
            android.R.drawable.ic_menu_send, "返信", replyPending
        ).addRemoteInput(
            RemoteInput.Builder(SmsReplyReceiver.KEY_REPLY_TEXT).setLabel("返信を入力").build()
        ).build()

        // 返信画面をピクチャーインピクチャーで表示する
        val pipPending = PendingIntent.getActivity(
            this,
            notificationId + 1,
            Intent(this, ReplyActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(ReplyActivity.EXTRA_ADDRESS, address)
                putExtra(ReplyActivity.EXTRA_ENTER_PIP, true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = Notification.Builder(this, SmsApi.CHANNEL_INCOMING)
            .setSmallIcon(android.R.drawable.sym_action_email)
            .setContentTitle(if (hasName) name else address)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setWhen(timestamp)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setContentIntent(openPending)
            .addAction(replyAction)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_edit, "PiPで返信", pipPending
                ).build()
            )
        if (hasName) builder.setSubText(address)

        getSystemService(NotificationManager::class.java).notify(notificationId, builder.build())
    }

    private fun makeForegroundNotification(): Notification =
        Notification.Builder(this, SmsApi.CHANNEL_FOREGROUND)
            .setSmallIcon(android.R.drawable.sym_action_email)
            .setContentTitle("共有SMS")
            .setContentText("SMS受信を監視中")
            .setOngoing(true)
            .build()

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
