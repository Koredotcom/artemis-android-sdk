package com.artemis.uisdk.chat

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.text.method.DigitsKeyListener
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.artemis.uisdk.ArtemisStrings
import com.artemis.uisdk.ArtemisThemeConfig
import com.artemis.uisdk.R
import com.artemis.uisdk.artemisColor
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDragHandleView
import com.google.android.material.button.MaterialButton
import com.google.gson.JsonObject
import java.lang.ref.WeakReference

/**
 * Bottom sheet for `richContent.otp_validation`: six numeric boxes, SMS autofill and paste,
 * auto-submit on the sixth digit, a countdown before Resend, and Verify.
 *
 * - The code is sent as an ordinary user reply, so the SENSITIVE gather field that collects it redacts it.
 * - Resend sends `resend_payload` as the `otp_resend` action with `resend_title` as the visible text.
 *   The sheet stays open and the countdown restarts.
 * - A sent code closes the sheet. A failed send keeps the code and shows why.
 */
internal class OtpValidationSheet private constructor(
    context: Context,
    private val message: ChatMessage,
    private val template: TemplateContracts.OtpValidationTemplate,
    private val theme: ArtemisThemeConfig,
    private val strings: ArtemisStrings,
    private val callbacks: ChatMessageAdapter.Callbacks,
    private val state: OtpValidationState,
    private val contentKey: String,
    private val onChanged: () -> Unit,
) : BottomSheetDialog(context) {
    private val primary = context.artemisColor(theme, R.color.artemis_primary)
    private val textColor = context.artemisColor(theme, R.color.artemis_text)
    private val muted = context.artemisColor(theme, R.color.artemis_muted)
    private val border = context.artemisColor(theme, R.color.artemis_border)
    private val surface = context.artemisColor(theme, R.color.artemis_background)
    private val input = EditText(context)
    private val boxes = List(CODE_LENGTH) { TextView(context) }
    private val verify = MaterialButton(context)
    private val countdown = TextView(context)
    private val resend = MaterialButton(context, null, com.google.android.material.R.attr.borderlessButtonStyle)
    private val status = TextView(context)
    private val root = LinearLayout(context)
    private val tick = object : Runnable {
        override fun run() { paintCountdown(); if (remainingSeconds() > 0) countdown.postDelayed(this, 1000) }
    }

    init {
        // The first opening starts the authored countdown; reopening keeps the time already running.
        if (state.resendAt == null) {
            state.resendAt = if (template.countdownSeconds > 0) SystemClock.elapsedRealtime() + template.countdownSeconds * 1000L else 0L
        }
        setContentView(content())
        // No STATE_VISIBLE: a keyboard that opens while the sheet slides in makes the window resize mid-animation.
        window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        behavior.skipCollapsed = true
        setOnShowListener {
            // No focus and no keyboard until the user taps the boxes: an automatic keyboard reads as a flicker.
            root.requestFocus()
            countdown.removeCallbacks(tick)
            if (remainingSeconds() > 0) countdown.postDelayed(tick, 1000)
        }
        setOnDismissListener {
            countdown.removeCallbacks(tick)
            if (current?.get() === this) current = null
        }
        paintBoxes(); paintCountdown()
    }

    private fun content(): View {
        val locale = template.lang?.let { runCatching { java.util.Locale.forLanguageTag(it) }.getOrNull() }?.takeIf { it.language.isNotBlank() }
        fun text(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
            text = value; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            locale?.let { textLocale = it }
        }
        root.apply {
            orientation = LinearLayout.VERTICAL
            // Holds the first focus, so the code field starts without focus.
            isFocusableInTouchMode = true
            descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            setBackgroundColor(surface)
            setPadding(dp(20), 0, dp(20), dp(20))
        }
        root.addView(BottomSheetDragHandleView(context), LinearLayout.LayoutParams(-1, -2))

        val header = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(text(template.title, 18f, textColor, bold = true).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(ImageButton(context).apply {
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            setColorFilter(muted)
            background = null
            contentDescription = strings.text(context, R.string.artemis_otp_close)
            setOnClickListener { dismiss() }
        }, LinearLayout.LayoutParams(dp(40), dp(40)))
        root.addView(header)
        root.addView(text(template.description, 14f, muted), params(4))
        template.mobileNumber?.let { root.addView(text(it, 15f, textColor, bold = true).apply { textDirection = View.TEXT_DIRECTION_LTR }, params(8)) }
        template.mobileDesc?.let { root.addView(text(it, 12f, muted), params(4)) }

        root.addView(codeBoxes(), params(20))
        template.errorMessage?.let { error ->
            root.addView(text(error, 13f, ERROR_COLOR).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }, params(10))
        }
        status.apply {
            textSize = 13f; setTextColor(ERROR_COLOR); visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        root.addView(status, params(8))

        if (template.countdownSeconds > 0 || template.resendPayload != null) {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            countdown.apply { textSize = 13f; setTextColor(muted) }
            row.addView(countdown, LinearLayout.LayoutParams(0, -2, 1f))
            if (template.resendPayload != null) {
                resend.apply {
                    text = template.resendTitle
                    isAllCaps = false
                    textSize = 14f
                    setTextColor(primary)
                    setOnClickListener { resendCode() }
                }
                row.addView(resend, LinearLayout.LayoutParams(-2, -2))
            }
            root.addView(row, params(12))
        }

        verify.apply {
            text = strings.text(context, R.string.artemis_otp_submit)
            isAllCaps = false
            textSize = 15f
            insetTop = 0; insetBottom = 0
            minHeight = dp(48)
            cornerRadius = dp(24)
            backgroundTintList = android.content.res.ColorStateList.valueOf(primary)
            setTextColor(runCatching { Color.parseColor(theme.primaryForeground) }.getOrDefault(
                if (androidx.core.graphics.ColorUtils.calculateLuminance(primary) > .5) Color.BLACK else Color.WHITE))
            setOnClickListener { submitCode() }
        }
        root.addView(verify, params(16))
        return root
    }

    /** Six boxes drawn over one hidden field, so autofill, paste and delete behave like a normal input. */
    private fun codeBoxes(): View {
        val frame = FrameLayout(context)
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        boxes.forEachIndexed { index, box ->
            box.apply {
                gravity = Gravity.CENTER
                textSize = 22f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(textColor)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            row.addView(box, LinearLayout.LayoutParams(0, dp(52), 1f).apply { if (index > 0) marginStart = dp(8) })
        }
        frame.addView(row, FrameLayout.LayoutParams(-1, -2))
        input.apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            // Pasting "Your code is 123456" keeps the digits only.
            filters = arrayOf(DigitsKeyListener.getInstance("0123456789"), InputFilter.LengthFilter(CODE_LENGTH))
            imeOptions = EditorInfo.IME_ACTION_DONE
            isCursorVisible = false
            setTextColor(Color.TRANSPARENT)
            highlightColor = Color.TRANSPARENT
            background = null
            contentDescription = strings.text(context, R.string.artemis_otp_code_label)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                setAutofillHints("smsOTPCode") // androidx HintConstants.AUTOFILL_HINT_SMS_OTP
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    status.visibility = View.GONE
                    paintBoxes()
                    if (s?.length == CODE_LENGTH) submitCode()
                }
            })
            setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_DONE) { submitCode(); true } else false }
            setOnFocusChangeListener { _, _ -> paintBoxes() }
        }
        frame.addView(input, FrameLayout.LayoutParams(-1, dp(52)))
        return frame
    }

    private fun submitCode() {
        val code = input.text.toString()
        if (code.length != CODE_LENGTH || state.submitted) return
        if (callbacks.onSubmitText(message, code)) {
            state.submitted = true
            onChanged()
            dismiss()
        } else {
            status.text = strings.text(context, R.string.artemis_otp_unavailable)
            status.visibility = View.VISIBLE
        }
    }

    private fun resendCode() {
        val payload = template.resendPayload ?: return
        if (remainingSeconds() > 0) return
        callbacks.onAction(message, TemplateContracts.OTP_RESEND_ACTION_ID, payload, null, null)
        val wait = template.countdownSeconds.takeIf { it > 0 } ?: TemplateContracts.OTP_RESEND_COOLDOWN_SECONDS
        state.resendAt = SystemClock.elapsedRealtime() + wait * 1000L
        input.setText("")
        paintCountdown()
        countdown.removeCallbacks(tick)
        countdown.postDelayed(tick, 1000)
    }

    private fun remainingSeconds(): Int {
        val left = (state.resendAt ?: 0L) - SystemClock.elapsedRealtime()
        return if (left <= 0) 0 else ((left + 999) / 1000).toInt()
    }

    private fun paintBoxes() {
        val code = input.text.toString()
        val focused = input.hasFocus()
        boxes.forEachIndexed { index, box ->
            box.text = code.getOrNull(index)?.toString().orEmpty()
            val active = focused && (index == code.length || (code.length == CODE_LENGTH && index == CODE_LENGTH - 1))
            box.background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(surface)
                setStroke(dp(if (active) 2 else 1), if (active) primary else border)
            }
        }
        verify.isEnabled = code.length == CODE_LENGTH && !state.submitted
        verify.alpha = if (verify.isEnabled) 1f else .5f
    }

    private fun paintCountdown() {
        val left = remainingSeconds()
        val showTimer = template.countdownSeconds > 0 && left > 0
        countdown.text = if (showTimer) listOfNotNull(template.countdownTitle, TemplateContracts.otpCountdown(left)).joinToString(" ") else ""
        resend.isEnabled = left <= 0
        resend.alpha = if (resend.isEnabled) 1f else .4f
    }

    private fun params(top: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()

    companion object {
        const val CODE_LENGTH = 6
        private val ERROR_COLOR = Color.parseColor("#D92D20")
        private var current: WeakReference<OtpValidationSheet>? = null

        /** Opens one sheet at a time. It closes when the activity is destroyed, so it never leaks a window. */
        fun show(
            context: Context,
            message: ChatMessage,
            data: JsonObject,
            template: TemplateContracts.OtpValidationTemplate,
            theme: ArtemisThemeConfig,
            strings: ArtemisStrings,
            callbacks: ChatMessageAdapter.Callbacks,
            onChanged: () -> Unit,
        ) {
            val activity = context.activity() ?: return
            if (activity.isFinishing || activity.isDestroyed) return
            val open = current?.get()?.takeIf { it.isShowing }
            // The same OTP is already on screen: keep it instead of sliding in a second sheet.
            if (open != null && open.contentKey == OtpValidationState.contentKey(data)) return
            open?.dismiss()
            // The host activity may not use a Material theme; the sheet always does.
            val themed = android.view.ContextThemeWrapper(activity, R.style.Theme_ArtemisUI)
            val sheet = OtpValidationSheet(themed, message, template, theme, strings, callbacks,
                OtpValidationState(message, data, callbacks), OtpValidationState.contentKey(data), onChanged)
            current = WeakReference(sheet)
            (activity as? LifecycleOwner)?.lifecycle?.addObserver(object : DefaultLifecycleObserver {
                override fun onDestroy(owner: LifecycleOwner) { if (sheet.isShowing) sheet.dismiss() }
            })
            sheet.show()
        }

        private tailrec fun Context.activity(): Activity? = when (this) {
            is Activity -> this
            is ContextWrapper -> baseContext.activity()
            else -> null
        }
    }
}
