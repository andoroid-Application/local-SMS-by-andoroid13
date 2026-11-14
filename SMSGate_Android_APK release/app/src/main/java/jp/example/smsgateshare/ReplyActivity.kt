package jp.example.smsgateshare

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.Rational
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

/**
 * 通知の「PiPで返信」から開く返信画面。
 * 起動後すぐにピクチャーインピクチャーへ縮小し、他のアプリを使いながら返信できる。
 */
class ReplyActivity : Activity() {

    companion object {
        const val EXTRA_ADDRESS = "jp.example.smsgateshare.extra.REPLY_ACTIVITY_ADDRESS"
        const val EXTRA_ENTER_PIP = "jp.example.smsgateshare.extra.ENTER_PIP"

        private val QUICK_REPLIES = listOf("了解", "ありがとう", "後で連絡します")
    }

    private val ink = Color.rgb(32, 39, 48)
    private val muted = Color.rgb(111, 120, 132)
    private val accent = Color.rgb(24, 119, 210)
    private val page = Color.rgb(246, 248, 251)

    private var address = ""
    private var replyTo: String = ""
    private var pipRequested = false
    private var pipEntered = false

    private var headerRow: LinearLayout? = null
    private var quickRow: LinearLayout? = null
    private var input: EditText? = null
    private var statusView: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        address = intent.getStringExtra(EXTRA_ADDRESS).orEmpty()
        if (address.isBlank()) {
            finish()
            return
        }
        pipRequested = intent.getBooleanExtra(EXTRA_ENTER_PIP, false)
        replyTo = SmsApi.normalizeNumber(address)
        buildUi()
        if (pipRequested) window.decorView.postDelayed({ enterPip() }, 400)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (pipRequested) enterPip()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        pipEntered = isInPictureInPictureMode
        // PiP中は入力欄と定型文だけを残してコンパクトに表示する
        headerRow?.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        statusView?.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(page)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

        val name = SmsApi.contactName(this, replyTo)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = name
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ink)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        header.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(TextView(this).apply {
            text = if (name == replyTo) "" else replyTo
            textSize = 12f
            setTextColor(muted)
            setPadding(dp(8), 0, dp(8), 0)
        })
        header.addView(textButton("×", 20) { finish() }, LinearLayout.LayoutParams(dp(34), dp(34)))
        headerRow = header
        root.addView(header, LinearLayout.LayoutParams(-1, -2))

        statusView = TextView(this).apply {
            text = "返信を入力してください"
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(2), 0, dp(6))
        }
        root.addView(statusView)

        val edit = EditText(this).apply {
            hint = "SMSを入力"
            textSize = 15f
            minLines = 2
            maxLines = 3
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rounded(Color.WHITE, 14)
        }
        input = edit
        root.addView(edit, LinearLayout.LayoutParams(-1, -2))

        val quick = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        QUICK_REPLIES.forEach { label ->
            val chip = TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(accent)
                gravity = Gravity.CENTER
                background = rounded(Color.WHITE, 16)
                setPadding(dp(10), dp(7), dp(10), dp(7))
                setOnClickListener { edit.setText(label); edit.setSelection(edit.text.length) }
            }
            quick.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
        }
        quickRow = quick
        root.addView(quick)

        root.addView(TextView(this).apply {
            text = "送信"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = rounded(accent, 20)
            setOnClickListener { send() }
        }, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(8) })

        setContentView(root)
    }

    private fun textButton(label: String, size: Int, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = size.toFloat()
            setTextColor(muted)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun send() {
        val body = input?.text?.toString()?.trim().orEmpty()
        if (body.isEmpty()) {
            statusView?.text = "本文を入力してください"
            return
        }
        statusView?.text = "送信中…"
        thread {
            try {
                SmsApi.sendSms(replyTo, body)
                runOnUiThread {
                    Toast.makeText(this, "SMSを送信しました", Toast.LENGTH_SHORT).show()
                    finish()
                }
            } catch (e: Exception) {
                runOnUiThread { statusView?.text = "送信エラー: ${e.message ?: "接続できません"}" }
            }
        }
    }

    private fun enterPip() {
        if (isInPictureInPictureMode || pipEntered) return
        if (!packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(input?.windowToken, 0)
        try {
            enterPictureInPictureMode(
                PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(4, 3))
                    .build()
            )
            pipEntered = true
        } catch (e: Exception) {
            // 端末がPiP開始を許可しない場合は通常の画面のまま返信できる
            statusView?.text = "この端末ではPiPを開始できません"
        }
    }
}
