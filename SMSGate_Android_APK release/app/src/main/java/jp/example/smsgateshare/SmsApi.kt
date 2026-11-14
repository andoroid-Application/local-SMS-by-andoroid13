package jp.example.smsgateshare

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * SMSGate Local API への接続、電話番号の国内形式への統一、連絡先名の解決、
 * 通知チャンネルの作成をまとめたヘルパー。
 */
object SmsApi {

    /** 通知から会話を開くときに MainActivity へ渡す宛先。 */
    const val EXTRA_OPEN_ADDRESS = "jp.example.smsgateshare.OPEN_ADDRESS"

    /** 受信SMS通知用のチャンネル。 */
    const val CHANNEL_INCOMING = "sms_incoming"

    /** 監視サービスの常駐通知用のチャンネル。 */
    const val CHANNEL_FOREGROUND = "sms_monitor"

    // SMSGate Local API の接続先とBasic認証情報。環境に合わせて変更する。
    private const val SERVER = "http://127.0.0.1:8080"
    private const val USERNAME = "sms"
    private const val PASSWORD = "12345678"

    fun request(path: String, method: String = "GET", body: String? = null): String {
        val conn = URL(SERVER + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 10000
            conn.readTimeout = 15000
            conn.setRequestProperty("Authorization", authHeader())
            conn.setRequestProperty("Accept", "application/json")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val result = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) throw Exception("HTTP $code: $result")
            return result
        } finally {
            conn.disconnect()
        }
    }

    private fun authHeader(): String =
        "Basic " + Base64.encodeToString("$USERNAME:$PASSWORD".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

    fun fetchInbox(limit: Int = 100): String = request("/inbox?type=SMS&limit=$limit")

    // includeContent を付けないと textMessage.text が応答に含まれないため必須。
    fun fetchSent(limit: Int = 100): String =
        request("/messages?limit=$limit&offset=0&includeContent=true&sort=-created_at")

    fun sendSms(phoneNumber: String, text: String) {
        val payload = JSONObject()
            .put("textMessage", JSONObject().put("text", text))
            .put("phoneNumbers", JSONArray().put(phoneNumber))
        request("/messages", "POST", payload.toString())
    }

    /**
     * 電話番号を国内形式（例: 09012345678）へ統一する。
     * +81 90-1234-5678 / 0081 90... / 81 90... / 09012345678 をすべて同じ文字列に揃えるため、
     * 番号の比較・重複判定のキーとして利用する。
     */
    fun normalizeNumber(number: String): String {
        val trimmed = number.trim()
        val digits = trimmed.filter { it.isDigit() }
        if (digits.isEmpty()) return trimmed
        if (digits.startsWith("0081")) return "0" + digits.removePrefix("0081").removePrefix("0")
        if (digits.startsWith("81") && digits.length in 11..13) {
            return "0" + digits.removePrefix("81").removePrefix("0")
        }
        // 日本の番号以外の国際表記はそのまま維持する
        if (trimmed.startsWith("+")) return "+$digits"
        return digits
    }

    fun parseTime(value: String): Long {
        value.toLongOrNull()?.let { return if (it < 100000000000L) it * 1000 else it }
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX", "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd HH:mm:ss", "yyyy/MM/dd HH:mm:ss"
        )
        for (pattern in patterns) try {
            return SimpleDateFormat(pattern, Locale.getDefault()).parse(value)?.time ?: 0L
        } catch (_: Exception) { }
        return 0L
    }

    /** 連絡先に登録された名前を返す。見つからない場合は国内形式の電話番号を返す。 */
    fun contactName(context: Context, number: String): String {
        val fallback = normalizeNumber(number)
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return fallback
        }
        val direct = lookupName(context, number)
        if (!direct.isNullOrBlank()) return direct
        return scanContacts(context, fallback) ?: fallback
    }

    private fun lookupName(context: Context, number: String): String? = try {
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        var name: String? = null
        context.contentResolver.query(
            uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) name = cursor.getString(0)
        }
        name
    } catch (_: Exception) {
        null
    }

    // +81表記と0表記の揺れでも一致するよう、国内形式へ変換してから照合する。
    private fun scanContacts(context: Context, normalized: String): String? {
        if (normalized.isBlank()) return null
        var name: String? = null
        try {
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI, projection, null, null, null
            )?.use { cursor ->
                val nameCol = cursor.getColumnIndex(projection[0])
                val numberCol = cursor.getColumnIndex(projection[1])
                while (cursor.moveToNext()) {
                    val candidate = cursor.getString(numberCol)?.trim().orEmpty()
                    if (candidate.isNotBlank() && normalizeNumber(candidate) == normalized) {
                        name = cursor.getString(nameCol)?.trim()
                        break
                    }
                }
            }
        } catch (_: Exception) {
        }
        return name
    }

    fun ensureNotificationChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_INCOMING, "SMS受信", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "受信したSMSを通知します"
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_FOREGROUND, "SMS監視", NotificationManager.IMPORTANCE_LOW).apply {
                description = "SMSの受信監視を継続するための通知です"
            }
        )
    }

    /** 会話（電話番号）ごとの通知ID。同じ相手の通知は上書きされる。 */
    fun notificationIdFor(address: String): Int =
        2000 + (Math.abs(normalizeNumber(address).hashCode()) % 100000)
}
