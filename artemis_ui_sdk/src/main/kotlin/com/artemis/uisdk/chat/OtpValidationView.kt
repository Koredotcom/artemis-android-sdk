package com.artemis.uisdk.chat

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import com.artemis.uisdk.ArtemisStrings
import com.artemis.uisdk.ArtemisThemeConfig
import com.artemis.uisdk.R
import com.artemis.uisdk.artemisColor
import com.google.android.material.button.MaterialButton
import com.google.gson.JsonObject
import android.os.SystemClock
import java.lang.ref.WeakReference

/**
 * The chat card for `richContent.otp_validation` (ABLP-8300). The code itself is entered in
 * [OtpValidationSheet], which opens by itself for the newest message and again from this card
 * until the code is sent. Shared state (sent, resend time, opened) lives in the view model's
 * template draft, so it survives RecyclerView rebinds.
 */
@SuppressLint("ViewConstructor") // Programmatic card: needs a message and callbacks, never inflated from XML.
internal class OtpValidationView(
    context: Context,
    private val message: ChatMessage,
    private val data: JsonObject,
    private val template: TemplateContracts.OtpValidationTemplate,
    private val theme: ArtemisThemeConfig,
    private val strings: ArtemisStrings,
    private val callbacks: ChatMessageAdapter.Callbacks,
) : LinearLayout(context) {
    private val state = OtpValidationState(message, data, callbacks)
    private val primary = context.artemisColor(theme, R.color.artemis_primary)
    private val subtitle = TextView(context).apply {
        textSize = 12f; setTextColor(context.artemisColor(theme, R.color.artemis_muted))
    }
    private val open = MaterialButton(context)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val texts = LinearLayout(context).apply { orientation = VERTICAL }
        texts.addView(TextView(context).apply {
            text = template.title
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(context.artemisColor(theme, R.color.artemis_text))
        })
        texts.addView(subtitle)
        addView(texts, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        open.apply {
            text = strings.text(context, R.string.artemis_otp_enter)
            isAllCaps = false
            textSize = 13f
            insetTop = 0; insetBottom = 0
            cornerRadius = dp(18)
            backgroundTintList = android.content.res.ColorStateList.valueOf(primary)
            setTextColor(runCatching { Color.parseColor(theme.primaryForeground) }.getOrDefault(
                if (androidx.core.graphics.ColorUtils.calculateLuminance(primary) > .5) Color.BLACK else Color.WHITE))
            setPadding(dp(14), dp(6), dp(14), dp(6))
            setOnClickListener { openSheet() }
        }
        addView(open, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(12) })
        refresh()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        live.add(WeakReference(this))
        refresh()
        // Open once, by itself, for the newest message only: history and older sheets wait for a tap.
        if (!state.submitted && !state.autoOpened && callbacks.isLatestMessage(message)) {
            // Wait for the chat to draw and scroll to the new message, so the sheet does not open over a half-drawn list.
            // Mark it opened only when it really opens: a card redrawn during the wait must still be able to open it,
            // and once one card has opened it, no other copy opens it again.
            postDelayed({
                if (!isAttachedToWindow || state.submitted || state.autoOpened) return@postDelayed
                state.autoOpened = true
                openSheet()
            }, AUTO_OPEN_DELAY_MS)
        }
    }

    override fun onDetachedFromWindow() {
        live.removeAll { it.get() == null || it.get() === this }
        super.onDetachedFromWindow()
    }

    private fun openSheet() {
        if (state.submitted) return
        OtpValidationSheet.show(context, message, data, template, theme, strings, callbacks) { refreshAll() }
    }

    private fun refresh() {
        val sent = state.submitted
        subtitle.text = strings.text(context, if (sent) R.string.artemis_otp_sent else R.string.artemis_otp_pending)
        open.visibility = if (sent) GONE else VISIBLE
        alpha = if (sent) .7f else 1f
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val AUTO_OPEN_DELAY_MS = 350L
        private val live = mutableListOf<WeakReference<OtpValidationView>>()
        /** The sheet may outlive the card that opened it, so every attached card re-reads its state. */
        fun refreshAll() {
            live.removeAll { it.get() == null }
            live.mapNotNull { it.get() }.forEach { it.refresh() }
        }
    }
}

/** Device-only state for one OTP sheet, kept in the view model's template draft. */
internal class OtpValidationState(
    private val message: ChatMessage,
    private val data: JsonObject,
    private val callbacks: ChatMessageAdapter.Callbacks,
) {
    private fun read() = callbacks.templateDraft(message, null, SCOPE, data)
    private fun write(key: String, value: String) =
        callbacks.onTemplateDraft(message, null, SCOPE, data, read() + (key to value))

    // The draft can miss after the chat redraws a message (history reload, list animation), because it is
    // keyed to the exact payload. These registries keep "opened" and "sent" by message id, and "opened" also
    // by content for a short time, so a redrawn card never opens the sheet a second time.
    private val ids = listOfNotNull(message.messageId, message.serverMessageId)
    private val content = contentKey(data)

    var submitted: Boolean
        get() = read()["submitted"] == "1" || ids.any { it in sentIds }
        set(value) {
            write("submitted", if (value) "1" else "0")
            if (value) remember(sentIds, ids)
        }
    var autoOpened: Boolean
        get() = read()["opened"] == "1" || ids.any { it in openedIds } ||
            openedContent[content]?.let { SystemClock.elapsedRealtime() - it < CONTENT_WINDOW_MS } == true
        set(value) {
            write("opened", if (value) "1" else "0")
            if (value) {
                remember(openedIds, ids)
                openedContent[content] = SystemClock.elapsedRealtime()
                while (openedContent.size > 20) openedContent.remove(openedContent.keys.first())
            }
        }
    /** `SystemClock.elapsedRealtime()` when Resend is offered; null before the sheet first opens. */
    var resendAt: Long?
        get() = read()["resendAt"]?.toLongOrNull()
        set(value) = write("resendAt", value?.toString().orEmpty())

    companion object {
        private const val SCOPE = "otp_validation"
        private const val CONTENT_WINDOW_MS = 15_000L
        private val sentIds = linkedSetOf<String>()
        private val openedIds = linkedSetOf<String>()
        private val openedContent = linkedMapOf<String, Long>()
        private fun remember(set: LinkedHashSet<String>, values: List<String>) {
            set.addAll(values)
            while (set.size > 100) set.remove(set.first())
        }
        /** The visible OTP fields: the same sheet whatever ids or extra keys a redrawn copy carries. */
        fun contentKey(data: JsonObject) = listOf("title", "description", "mobileNumber", "resend_payload")
            .joinToString("\u0000") { data.string(it).orEmpty() }
    }
}
