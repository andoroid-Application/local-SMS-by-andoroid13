package jp.example.smsgateshare

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.content.Context
import android.provider.ContactsContract
import android.app.AlertDialog
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val ink = Color.rgb(32, 39, 48)
    private val muted = Color.rgb(111, 120, 132)
    private val accent = Color.rgb(24, 119, 210)
    private val page = Color.rgb(246, 248, 251)
    private val outgoing = Color.rgb(220, 239, 255)
    private val incoming = Color.WHITE

    private data class Sms(
        val id: String,
        val address: String,
        val body: String,
        val date: String,
        val timestamp: Long,
        val sent: Boolean = false,
        val state: String = ""
    )

    private var messages = mutableListOf<Sms>()
    private var currentAddress: String? = null
    private var screen = "inbox"
    private var statusView: TextView? = null
    private var root: LinearLayout? = null
    private var searchQuery = ""
    private val contactsByNumber = mutableMapOf<String, String>()
    private val customContactNames = mutableMapOf<String, String>()
    private val customContactIcons = mutableMapOf<String, String>()
    private val customContactBackgrounds = mutableMapOf<String, String>()
    private val customContactTextColors = mutableMapOf<String, String>()
    private val contactPrefs by lazy { getSharedPreferences("custom_contacts", MODE_PRIVATE) }
    private val deletedThreadPrefs by lazy { getSharedPreferences("deleted_threads", MODE_PRIVATE) }
    // 削除したスレッド（番号 → 削除時刻）。削除時刻より新しいメッセージが届いたら再表示する。
    private val deletedThreads = mutableMapOf<String, Long>()
    // 会話ごとの入力途中の下書き。リアルタイム更新の再描画で入力を失わないようにする。
    private val composerDrafts = mutableMapOf<String, String>()
    // アプリが前面にある間だけ、ローカルAPIを一定間隔で読み直す。
    private val POLL_INTERVAL_MS = 5000L
    private val pollHandler = Handler(Looper.getMainLooper())
    private var polling = false
    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!polling) return
            loadInbox(background = true)
            pollHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }
    private data class ContactEntry(val name: String, val number: String)
    private var pendingContactAction: (() -> Unit)? = null
    // 通知から開いた会話。メッセージ同期が終わってから表示する。
    private var pendingOpenAddress: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingOpenAddress = intent?.getStringExtra(SmsApi.EXTRA_OPEN_ADDRESS)
        loadCustomContacts()
        loadDeletedThreads()
        renderInbox()
        loadInbox()
        requestNotificationPermission()
        requestContactsPermission()
        startSmsMonitor()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        val address = intent?.getStringExtra(SmsApi.EXTRA_OPEN_ADDRESS) ?: return
        if (address.isBlank()) return
        pendingOpenAddress = address
        loadInbox()
    }

    override fun onResume() {
        super.onResume()
        if (Build.VERSION.SDK_INT < 23 ||
            checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
            loadContacts()
        }
        startPolling()
    }

    override fun onPause() {
        super.onPause()
        stopPolling()
    }

    // アプリが前面にある間だけ、ローカルAPIを定期取得してリアルタイムに近い形で反映する。
    private fun startPolling() {
        if (polling) return
        polling = true
        pollHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }

    private fun stopPolling() {
        polling = false
        pollHandler.removeCallbacks(pollRunnable)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun request(path: String, method: String = "GET", body: String? = null): String =
        SmsApi.request(path, method, body)

    private fun parseMessages(raw: String, sentMessages: Boolean = false): List<Sms> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        val array = if (trimmed.startsWith("[")) JSONArray(trimmed) else {
            val obj = JSONObject(trimmed)
            listOf("messages", "items", "data", "results")
                .firstNotNullOfOrNull { obj.optJSONArray(it) }
                ?: obj.optJSONObject("data")?.optJSONArray("messages")
                ?: JSONArray().put(obj)
        }

        val result = mutableListOf<Sms>()
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val smsMessage = o.optJSONObject("smsMessage")
            val textMessage = o.optJSONObject("textMessage")
            val recipients = o.optJSONArray("recipients")

            // 重複判定で比較するため、電話番号は国内形式へ統一して保持する
            val address = SmsApi.normalizeNumber(
                if (sentMessages) {
                    val recipient = recipients?.optJSONObject(0)
                    firstValue(recipient, "phoneNumber", "phone", "address")
                } else {
                    firstValue(o, "sender", "phoneNumber", "phone", "address", "from")
                }.ifBlank { "番号不明" }
            )

            val body = if (sentMessages) {
                firstValue(textMessage, "text")
                    .ifBlank { firstValue(smsMessage, "text", "subject") }
            } else {
                firstValue(o, "contentPreview", "text", "message", "body", "content")
                    .ifBlank { firstValue(smsMessage, "text", "subject") }
            }

            val date = firstValue(o, "createdAt", "date", "timestamp", "receivedAt")
            val id = firstValue(o, "id", "messageId").ifBlank { "$address-$date-$i" }
            val state = if (sentMessages) {
                firstValue(recipients?.optJSONObject(0), "state")
                    .ifBlank { firstValue(o, "state") }
            } else ""
            result.add(
                Sms(
                    id = id,
                    address = address,
                    body = body.ifBlank { "(本文なし)" },
                    date = date,
                    timestamp = SmsApi.parseTime(date),
                    sent = sentMessages,
                    state = state
                )
            )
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

    /**
     * 本文と受信日時が一致する重複メッセージを取り除く。
     * 受信と送信は別メッセージとして扱うため、送信区分が異なるものは重複とみなさない。
     */
    private fun dedupeMessages(list: List<Sms>): List<Sms> {
        val kept = mutableListOf<Sms>()
        for (sms in list) {
            if (kept.any { isDuplicate(it, sms) }) continue
            kept.add(sms)
        }
        return kept
    }

    private fun isDuplicate(a: Sms, b: Sms): Boolean {
        if (a.sent != b.sent) return false
        if (normalizeNumber(a.address) != normalizeNumber(b.address)) return false
        if (a.body != b.body) return false
        // 日時の表記ゆれ（秒/ミリ秒・形式差）を吸収するため2秒以内は同一とみなす
        if (a.timestamp > 0 && b.timestamp > 0) return kotlin.math.abs(a.timestamp - b.timestamp) <= 2000L
        return a.date == b.date
    }

    private fun loadInbox(background: Boolean = false) {
        if (!background) setStatus("送受信メッセージを同期中…")
        thread {
            try {
                val received = parseMessages(request("/inbox?type=SMS&limit=100"), false)
                // The Local Server API documents GET /messages. includeContent is needed
                // because textMessage.text is otherwise omitted from the response.
                val sent = parseMessages(
                    request("/messages?limit=100&offset=0&includeContent=true&sort=-created_at"),
                    true
                )
                runOnUiThread {
                    val localSent = messages.filter { it.sent && it.id.startsWith("local-") }
                    val combined = dedupeMessages(received + sent + localSent)
                    // 削除済みスレッドでも、削除時刻より新しいメッセージが届いていれば再表示する。
                    var revived = false
                    deletedThreads.keys.toList().forEach { number ->
                        val deletedAt = deletedThreads[number] ?: return@forEach
                        if (combined.any { normalizeNumber(it.address) == number && it.timestamp > deletedAt }) {
                            deletedThreads.remove(number)
                            revived = true
                        }
                    }
                    if (revived) saveDeletedThreads()
                    val next = combined
                        .filterNot { sms ->
                            val deletedAt = deletedThreads[normalizeNumber(sms.address)]
                            deletedAt != null && sms.timestamp <= deletedAt
                        }
                        .sortedByDescending { it.timestamp }
                        .toMutableList()
                    val changed = revived || next != messages
                    messages = next
                    val open = pendingOpenAddress
                    if (open != null) {
                        pendingOpenAddress = null
                        renderChat(open)
                    } else if (changed) {
                        if (screen == "inbox") renderConversationRows()
                        else if (screen == "chat") renderChat(currentAddress ?: "")
                    }
                    if (!background) setStatus("受信 ${received.size}件 / 送信 ${sent.size}件")
                }
            } catch (e: Exception) {
                runOnUiThread {
                    // 通知から会話を開く場合は、同期に失敗しても該当スレッドを表示する
                    val open = pendingOpenAddress
                    if (open != null) {
                        pendingOpenAddress = null
                        renderChat(open)
                    }
                    if (!background) setStatus("同期エラー: ${e.message ?: "接続できません"}")
                }
            }
        }
    }

    private fun setStatus(text: String) { statusView?.text = text }

    private fun baseScreen(title: String, back: Boolean = false): LinearLayout {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(page)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setBackgroundColor(Color.WHITE)
        }
        if (back) {
            val backButton = textButton("‹", 30, ink).apply {
                setOnClickListener { renderInbox() }
            }
            bar.addView(backButton, LinearLayout.LayoutParams(dp(42), dp(48)))
        }
        val heading = TextView(this).apply {
            text = title
            textSize = 21f
            setTextColor(ink)
            typeface = Typeface.DEFAULT_BOLD
        }
        bar.addView(heading, LinearLayout.LayoutParams(0, -2, 1f))
        if (screen == "chat" && currentAddress != null) {
            val editContact = textButton("✎", 22, accent).apply {
                contentDescription = "連絡先の名前とアイコンを編集"
                setOnClickListener { editContact(currentAddress!!) }
            }
            bar.addView(editContact, LinearLayout.LayoutParams(dp(44), dp(48)))
        }
        outer.addView(bar)
        val divider = View(this).apply { setBackgroundColor(Color.rgb(232, 235, 240)) }
        outer.addView(divider, LinearLayout.LayoutParams(-1, dp(1)))
        root = outer
        setContentView(outer)
        return outer
    }

    private fun textButton(label: String, size: Int, color: Int): TextView =
        TextView(this).apply {
            text = label
            textSize = size.toFloat()
            setTextColor(color)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
        }

    private fun requestContactsPermission() {
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 101)
        } else loadContacts()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                loadContacts()
                if (screen == "inbox") renderInbox()
                pendingContactAction?.invoke()
                pendingContactAction = null
            } else {
                Toast.makeText(this, "連絡先へのアクセスが許可されていません。電話番号での利用は可能です。", Toast.LENGTH_LONG).show()
            }
        }
    }

    // +81 90... / 0081 90... / 81 90... / 090... を同じ国内形式に統一する。
    private fun normalizeNumber(number: String): String = SmsApi.normalizeNumber(number)

    private fun readContactEntries(): List<ContactEntry> {
        val entries = mutableListOf<ContactEntry>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI, projection, null, null,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " COLLATE LOCALIZED ASC"
        )?.use { cursor ->
            val nameCol = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val numberCol = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameCol)?.trim().orEmpty()
                val number = cursor.getString(numberCol)?.trim().orEmpty()
                if (name.isNotBlank() && number.isNotBlank()) entries.add(ContactEntry(name, number))
            }
        }
        return entries
    }

    private fun loadContacts() {
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return
        thread {
            val entries = try { readContactEntries() } catch (_: Exception) { emptyList() }
            runOnUiThread {
                contactsByNumber.clear()
                entries.forEach { contactsByNumber[normalizeNumber(it.number)] = it.name }
                if (screen == "inbox") renderConversationRows()
            }
        }
    }

    private fun loadCustomContacts() {
        customContactNames.clear()
        customContactIcons.clear()
        val names = try { JSONObject(contactPrefs.getString("names", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
        val icons = try { JSONObject(contactPrefs.getString("icons", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
        val backgrounds = try { JSONObject(contactPrefs.getString("backgrounds", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
        val textColors = try { JSONObject(contactPrefs.getString("textColors", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
        names.keys().forEach { key -> customContactNames[key] = names.optString(key) }
        icons.keys().forEach { key -> customContactIcons[key] = icons.optString(key) }
        backgrounds.keys().forEach { key -> customContactBackgrounds[key] = backgrounds.optString(key) }
        textColors.keys().forEach { key -> customContactTextColors[key] = textColors.optString(key) }
    }

    private fun saveCustomContacts() {
        val names = JSONObject()
        customContactNames.forEach { (key, value) -> names.put(key, value) }
        val icons = JSONObject()
        customContactIcons.forEach { (key, value) -> icons.put(key, value) }
        val backgrounds = JSONObject()
        customContactBackgrounds.forEach { (key, value) -> backgrounds.put(key, value) }
        val textColors = JSONObject()
        customContactTextColors.forEach { (key, value) -> textColors.put(key, value) }
        contactPrefs.edit()
            .putString("names", names.toString())
            .putString("icons", icons.toString())
            .putString("backgrounds", backgrounds.toString())
            .putString("textColors", textColors.toString())
            .apply()
    }

    private fun contactName(number: String): String {
        val key = normalizeNumber(number)
        return customContactNames[key]?.takeIf { it.isNotBlank() }
            ?: contactsByNumber[key]
            ?: number
    }

    private fun contactIcon(number: String): String =
        customContactIcons[normalizeNumber(number)]?.takeIf { it.isNotBlank() } ?: "👤"

    private data class IconColorOption(val label: String, val hex: String)

    private val iconColorOptions = listOf(
        IconColorOption("ライトブルー", "#E2EFFA"),
        IconColorOption("ブルー", "#2563EB"),
        IconColorOption("ネイビー", "#1E3A8A"),
        IconColorOption("ライトグリーン", "#DCFCE7"),
        IconColorOption("グリーン", "#16A34A"),
        IconColorOption("イエロー", "#FEF3C7"),
        IconColorOption("オレンジ", "#F97316"),
        IconColorOption("ピンク", "#FCE7F3"),
        IconColorOption("パープル", "#7C3AED"),
        IconColorOption("グレー", "#E5E7EB"),
        IconColorOption("ブラック", "#202730"),
        IconColorOption("ホワイト", "#FFFFFF")
    )

    private fun contactBackgroundColor(number: String): Int {
        val hex = customContactBackgrounds[normalizeNumber(number)] ?: "#E2EFFA"
        return try { Color.parseColor(hex) } catch (_: Exception) { Color.rgb(226, 239, 250) }
    }

    private fun contactTextColor(number: String): Int {
        val hex = customContactTextColors[normalizeNumber(number)] ?: "#1877D2"
        return try { Color.parseColor(hex) } catch (_: Exception) { accent }
    }

    private fun editContact(number: String) {
        val key = normalizeNumber(number)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val nameInput = EditText(this).apply {
            hint = "連絡先の名前"
            setSingleLine(true)
            setText(contactName(number))
            textSize = 16f
        }
        val iconInput = EditText(this).apply {
            hint = "アイコン内の文字・絵文字"
            setSingleLine(true)
            setText(contactIcon(number))
            textSize = 18f
        }

        fun makeColorSpinner(currentHex: String): Spinner {
            val spinner = Spinner(this)
            val labels = iconColorOptions.map { "${it.label}  ${it.hex}" }
            spinner.adapter = ArrayAdapter(
                this,
                android.R.layout.simple_spinner_dropdown_item,
                labels
            )
            val selected = iconColorOptions.indexOfFirst { it.hex.equals(currentHex, true) }
            spinner.setSelection(if (selected >= 0) selected else 0)
            return spinner
        }

        val currentBackground = customContactBackgrounds[key] ?: "#E2EFFA"
        val currentTextColor = customContactTextColors[key] ?: "#1877D2"
        val backgroundSpinner = makeColorSpinner(currentBackground)
        val textColorSpinner = makeColorSpinner(currentTextColor)

        fun addCaption(label: String) {
            form.addView(TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(muted)
                setPadding(0, dp(12), 0, dp(2))
            })
        }

        addCaption("連絡先の名前")
        form.addView(nameInput, LinearLayout.LayoutParams(-1, -2))
        addCaption("アイコン内の文字・絵文字")
        form.addView(iconInput, LinearLayout.LayoutParams(-1, -2))
        addCaption("背景色")
        form.addView(backgroundSpinner, LinearLayout.LayoutParams(-1, dp(48)))
        addCaption("文字色")
        form.addView(textColorSpinner, LinearLayout.LayoutParams(-1, dp(48)))

        AlertDialog.Builder(this)
            .setTitle("連絡先を編集")
            .setMessage(number)
            .setView(form)
            .setPositiveButton("保存") { _, _ ->
                val name = nameInput.text.toString().trim()
                val icon = iconInput.text.toString().trim()
                if (name.isNotBlank()) customContactNames[key] = name else customContactNames.remove(key)
                if (icon.isNotBlank()) customContactIcons[key] = icon else customContactIcons.remove(key)
                customContactBackgrounds[key] = iconColorOptions[backgroundSpinner.selectedItemPosition].hex
                customContactTextColors[key] = iconColorOptions[textColorSpinner.selectedItemPosition].hex
                saveCustomContacts()
                if (screen == "chat") renderChat(number) else renderInbox()
                Toast.makeText(this, "連絡先を保存しました", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("初期設定に戻す") { _, _ ->
                customContactNames.remove(key)
                customContactIcons.remove(key)
                customContactBackgrounds.remove(key)
                customContactTextColors.remove(key)
                saveCustomContacts()
                if (screen == "chat") renderChat(number) else renderInbox()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showContactPicker(onSelected: (ContactEntry) -> Unit) {
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            pendingContactAction = { showContactPicker(onSelected) }
            requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 101)
            return
        }
        thread {
            val entries = try { readContactEntries() } catch (_: Exception) { emptyList() }
            runOnUiThread {
                if (entries.isEmpty()) {
                    Toast.makeText(this, "電話番号付きの連絡先がありません", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                AlertDialog.Builder(this)
                    .setTitle("連絡先を選択")
                    .setItems(entries.map { "${it.name}  ${it.number}" }.toTypedArray()) { _, which ->
                        onSelected(entries[which])
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            }
        }
    }

    private fun renderInbox() {
        screen = "inbox"
        currentAddress = null
        val outer = baseScreen("メッセージ")
        val search = EditText(this).apply {
            hint = "検索"
            textSize = 15f
            setSingleLine(true)
            setText(searchQuery)
            setPadding(dp(14), 0, dp(14), 0)
            background = rounded(Color.WHITE, 24)
            addTextChangedListener(SimpleTextWatcher { searchQuery = it; renderConversationRows() })
        }
        outer.addView(search, LinearLayout.LayoutParams(-1, dp(46)).apply {
            setMargins(dp(16), dp(12), dp(16), dp(8))
        })
        statusView = TextView(this).apply {
            textSize = 12f
            setTextColor(muted)
            setPadding(dp(18), dp(2), dp(18), dp(8))
        }
        outer.addView(statusView)
        val scroll = ScrollView(this)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; tag = "conversation_list" }
        scroll.addView(list)
        outer.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val bottom = LinearLayout(this).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(12))
            setBackgroundColor(page)
        }
        val compose = TextView(this).apply {
            text = "＋  新しいメッセージ"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = rounded(accent, 28)
            setPadding(dp(20), dp(13), dp(20), dp(13))
            setOnClickListener { renderCompose() }
        }
        bottom.addView(compose)
        outer.addView(bottom)
        renderConversationRows()
    }

    private fun renderConversationRows() {
        val list = root?.findViewWithTag<LinearLayout>("conversation_list") ?: return
        list.removeAllViews()
        val conversations = messages.groupBy { normalizeNumber(it.address) }
            .map { (_, msgs) -> msgs.maxByOrNull { it.timestamp }!! }
            .sortedByDescending { it.timestamp }
            .filter { it.address.contains(searchQuery, true) ||
                    contactName(it.address).contains(searchQuery, true) ||
                    it.body.contains(searchQuery, true) }
        if (conversations.isEmpty()) {
            val empty = TextView(this).apply {
                text = if (messages.isEmpty()) "メッセージはまだありません" else "一致するメッセージがありません"
                textSize = 15f; setTextColor(muted); gravity = Gravity.CENTER
                setPadding(dp(24), dp(60), dp(24), dp(60))
            }
            list.addView(empty)
        }
        conversations.forEach { entry ->
            val latest = entry
            val address = latest.address
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(12))
                setBackgroundColor(Color.WHITE)
                setOnClickListener { renderChat(address) }
                setOnLongClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle(contactName(address))
                        .setItems(arrayOf("スレッドを開く", "連絡先を編集", "スレッドを削除")) { _, which ->
                            when (which) {
                                0 -> renderChat(address)
                                1 -> editContact(address)
                                2 -> confirmDeleteThread(address)
                            }
                        }
                        .show()
                    true
                }
            }
            val avatar = TextView(this).apply {
                text = contactIcon(address)
                textSize = if (text.length >= 3) 13f else 19f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(contactTextColor(address))
                gravity = Gravity.CENTER
                background = rounded(contactBackgroundColor(address), 48)
                maxLines = 2
                includeFontPadding = false
            }
            row.addView(avatar, LinearLayout.LayoutParams(dp(48), dp(48)))
            val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0) }
            val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            val name = TextView(this).apply {
                text = contactName(address); textSize = 16f; typeface = Typeface.DEFAULT_BOLD; setTextColor(ink)
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            }
            top.addView(name, LinearLayout.LayoutParams(0, -2, 1f))
            top.addView(TextView(this).apply {
                text = formatDate(latest.timestamp, latest.date); textSize = 11f; setTextColor(muted)
            })
            column.addView(top)
            column.addView(TextView(this).apply {
                text = latest.body; textSize = 14f; setTextColor(muted)
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(5), 0, 0)
            })
            row.addView(column, LinearLayout.LayoutParams(0, -2, 1f))
            list.addView(row)
            list.addView(View(this).apply { setBackgroundColor(Color.rgb(237, 239, 243)) },
                LinearLayout.LayoutParams(-1, dp(1)))
        }
    }

    private fun confirmDeleteThread(address: String) {
        AlertDialog.Builder(this)
            .setTitle("スレッドを削除")
            .setMessage("${contactName(address)} との会話をこのアプリの一覧から非表示にします。SMS Gateway側の履歴や端末のSMSは削除されません。よろしいですか？")
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("削除") { _, _ ->
                val key = normalizeNumber(address)
                deletedThreads[key] = System.currentTimeMillis()
                saveDeletedThreads()
                composerDrafts.remove(key)
                messages.removeAll { normalizeNumber(it.address) == key }
                renderInbox()
                setStatus("スレッドを削除しました")
            }
            .show()
    }

    private fun loadDeletedThreads() {
        deletedThreads.clear()
        val raw = deletedThreadPrefs.getString("threads", null)
        if (raw != null) {
            try {
                val obj = JSONObject(raw)
                obj.keys().forEach { key -> deletedThreads[key] = obj.optLong(key, 0L) }
            } catch (_: Exception) {
                // 壊れた保存内容は無視する
            }
        } else {
            // 旧形式（削除時刻なし）からの移行。移行以降の新着メッセージで再表示する。
            val legacy = deletedThreadPrefs.getStringSet("numbers", emptySet()) ?: emptySet()
            val now = System.currentTimeMillis()
            legacy.forEach { deletedThreads[it] = now }
            if (legacy.isNotEmpty()) saveDeletedThreads()
        }
    }

    private fun saveDeletedThreads() {
        val obj = JSONObject()
        deletedThreads.forEach { (number, time) -> obj.put(number, time) }
        deletedThreadPrefs.edit().putString("threads", obj.toString()).remove("numbers").apply()
    }

    private fun renderChat(address: String) {
        screen = "chat"
        currentAddress = address
        val outer = baseScreen(contactName(address), true)
        statusView = TextView(this).apply { textSize = 12f; setTextColor(muted); setPadding(dp(16), dp(5), dp(16), dp(5)) }
        outer.addView(statusView)
        val scroll = ScrollView(this)
        val messagesColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
        }
        messages.filter { normalizeNumber(it.address) == normalizeNumber(address) }
            .sortedBy { it.timestamp }.forEach { sms ->
                val line = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = if (sms.sent) Gravity.END else Gravity.START
                    setPadding(0, dp(3), 0, dp(3))
                }
                val bubble = TextView(this).apply {
                    text = sms.body + "\n" + formatDate(sms.timestamp, sms.date)
                    textSize = 14f; setTextColor(ink)
                    setPadding(dp(13), dp(9), dp(13), dp(7))
                    background = rounded(if (sms.sent) outgoing else incoming, 18)
                    maxWidth = (resources.displayMetrics.widthPixels * .78f).toInt()
                }
                line.addView(bubble)
                messagesColumn.addView(line)
            }
        if (messagesColumn.childCount == 0) {
            messagesColumn.addView(TextView(this).apply {
                text = "この相手とのメッセージはありません"
                setTextColor(muted); gravity = Gravity.CENTER; setPadding(0, dp(40), 0, dp(40))
            })
        }
        scroll.addView(messagesColumn)
        outer.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val composer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8)); setBackgroundColor(Color.WHITE)
        }
        val draftKey = normalizeNumber(address)
        val input = EditText(this).apply {
            hint = "SMSを入力"; textSize = 15f; minLines = 1; maxLines = 4
            setPadding(dp(14), dp(8), dp(14), dp(8)); background = rounded(page, 22)
            setText(composerDrafts[draftKey] ?: "")
            setSelection(text.length)
            addTextChangedListener(SimpleTextWatcher { composerDrafts[draftKey] = it })
        }
        composer.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        val send = TextView(this).apply {
            text = "送信"; textSize = 15f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = rounded(accent, 24); setPadding(dp(16), dp(11), dp(16), dp(11))
            setOnClickListener {
                val body = input.text.toString().trim()
                if (body.isNotEmpty()) sendSms(address, body) {
                    composerDrafts.remove(draftKey)
                    input.setText("")
                    renderChat(address)
                }
            }
        }
        composer.addView(send, LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(8), 0, 0, 0) })
        outer.addView(composer)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun renderCompose() {
        screen = "compose"
        val outer = baseScreen("新しいメッセージ", true)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        val number = EditText(this).apply {
            hint = "宛先（電話番号）"; inputType = android.text.InputType.TYPE_CLASS_PHONE
            textSize = 16f
        }
        val body = EditText(this).apply {
            hint = "メッセージを入力"; minLines = 5; gravity = Gravity.TOP
            textSize = 16f
        }
        val recipientRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        recipientRow.addView(number, LinearLayout.LayoutParams(0, dp(54), 1f))
        val pick = TextView(this).apply {
            text = "連絡先"
            textSize = 14f
            setTextColor(accent)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener {
                showContactPicker { contact ->
                    number.setText(contact.number)
                    number.setSelection(number.text.length)
                }
            }
        }
        recipientRow.addView(pick, LinearLayout.LayoutParams(-2, dp(54)))
        form.addView(recipientRow)
        form.addView(body, LinearLayout.LayoutParams(-1, dp(150)).apply { topMargin = dp(12) })
        val send = Button(this).apply {
            text = "SMSを送信"
            setOnClickListener {
                val to = number.text.toString().trim()
                val text = body.text.toString().trim()
                if (to.isBlank() || text.isBlank()) {
                    Toast.makeText(this@MainActivity, "宛先と本文を入力してください", Toast.LENGTH_SHORT).show()
                } else sendSms(to, text) { renderChat(to) }
            }
        }
        form.addView(send, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(16) })
        outer.addView(form)
    }

    private fun sendSms(address: String, body: String, onSent: () -> Unit) {
        setStatus("送信中…")
        thread {
            try {
                SmsApi.sendSms(address, body)
                runOnUiThread {
                    messages.add(Sms("local-${System.currentTimeMillis()}", normalizeNumber(address), body,
                        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date()),
                        System.currentTimeMillis(), true))
                    messages = dedupeMessages(messages).sortedByDescending { it.timestamp }.toMutableList()
                    Toast.makeText(this, "SMSを送信しました", Toast.LENGTH_SHORT).show()
                    onSent()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "送信エラー: ${e.message}", Toast.LENGTH_LONG).show()
                    setStatus("送信に失敗しました")
                }
            }
        }
    }

    private fun rounded(color: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

    private fun formatDate(timestamp: Long, original: String): String {
        if (timestamp <= 0) return original.take(16)
        val pattern = if (Date(timestamp).time > System.currentTimeMillis() - 86400000L) "HH:mm" else "M/d"
        return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(timestamp))
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }
    }

    private fun startSmsMonitor() {
        val intent = Intent(this, SmsMonitorService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
    }

    override fun onBackPressed() {
        if (screen != "inbox") renderInbox() else super.onBackPressed()
    }

    private class SimpleTextWatcher(val changed: (String) -> Unit) : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { changed(s?.toString() ?: "") }
        override fun afterTextChanged(s: android.text.Editable?) {}
    }
}