package com.artemis.uisdk.chat

import java.net.URI
import com.google.gson.JsonObject

/** Presentation decisions kept independent of Android views for contract regression tests. */
internal object TemplateContracts {
    enum class DeepLinkNavigation { INTERNAL, EXTERNAL }
    data class DeepLinkElement(val title: String, val url: String, val navigation: DeepLinkNavigation)
    data class DeepLinkTemplate(val text: String?, val lang: String?, val elements: List<DeepLinkElement>)

    fun deepLink(value: JsonObject, base: String? = null): DeepLinkTemplate {
        val elements = value.array("elements")?.mapNotNull { raw ->
            val item = raw.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val title = item.string("title")?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
            if (item.string("navigation_type").equals("internal", true)) {
                // Internal targets are host-app routes (for example "/TermsAndCondition"). The SDK never opens
                // them; it hands the raw value to the host app, so only reject values no router should receive.
                val route = internalRoute(item.string("url")) ?: return@mapNotNull null
                return@mapNotNull DeepLinkElement(title, route, DeepLinkNavigation.INTERNAL)
            }
            val url = actionUrl(item.string("url"), base) ?: return@mapNotNull null
            // External deep links are HTTP(S) destinations; reject mailto/tel as navigation targets.
            val parsed = runCatching { URI(url) }.getOrNull() ?: return@mapNotNull null
            if (parsed.scheme?.lowercase() !in setOf("http", "https")) return@mapNotNull null
            DeepLinkElement(title, url, DeepLinkNavigation.EXTERNAL)
        }?.take(50).orEmpty()
        return DeepLinkTemplate(value.string("text")?.trim()?.takeIf(String::isNotEmpty), value.string("lang"), elements)
    }

    /** `richContent.otp_validation`: a one-time-code entry sheet. Key names match the web SDK and the runtime. */
    data class OtpValidationTemplate(
        val title: String,
        val description: String,
        val lang: String? = null,
        val mobileNumber: String? = null,
        val mobileDesc: String? = null,
        val errorMessage: String? = null,
        val countdownSeconds: Int = 0,
        val countdownTitle: String? = null,
        val resendTitle: String? = null,
        val resendPayload: String? = null,
        val sliderView: Boolean = false,
    )

    const val OTP_RESEND_ACTION_ID = "otp_resend"
    const val OTP_MAX_CODE_LENGTH = 16
    /** Seconds Resend stays disabled after a tap when the sheet has no countdown. */
    const val OTP_RESEND_COOLDOWN_SECONDS = 30

    /** Same limits as the web SDK and runtime, so anything Artemis can send is accepted and larger payloads are refused. */
    fun otpValidation(value: com.google.gson.JsonElement?): OtpValidationTemplate? {
        val data = value?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        var valid = true
        fun text(key: String, max: Int, required: Boolean = false, source: JsonObject = data): String? {
            val raw = source.get(key)
            if (raw == null || raw.isJsonNull) { if (required) valid = false; return null }
            val string = raw.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            if (string == null || string.length > max || "{{" in string || "}}" in string || (required && string.isBlank())) {
                valid = false; return null
            }
            return string
        }
        val title = text("title", 256, true)
        val description = text("description", 2048, true)
        val lang = text("lang", 64)
        val mobileNumber = text("mobileNumber", 64)
        val mobileDesc = text("mobileDesc", 256)
        val errorMessage = text("error_message", 1024)
        val resendTitle = text("resend_title", 64)
        val resendPayload = text("resend_payload", 256)
        text("piiSuffix", 8)
        if (!valid || title == null || description == null) return null
        if ((data.get("resend_title") == null) != (data.get("resend_payload") == null)) return null
        val slider = data.get("sliderView")
        if (slider != null && !(slider.isJsonPrimitive && slider.asJsonPrimitive.isBoolean)) return null
        var seconds = 0
        var countdownTitle: String? = null
        data.get("response_time")?.let { raw ->
            val time = raw.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            val amount = time.get("time")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble ?: return null
            if (amount % 1.0 != 0.0 || amount < 1 || amount > 3600) return null
            seconds = when (time.string("time_type")) { "sec" -> amount.toInt(); "min" -> amount.toInt() * 60; else -> return null }
            countdownTitle = text("title", 256, source = time)?.trim()?.takeIf(String::isNotEmpty)
            if (!valid) return null
        }
        return OtpValidationTemplate(
            title, description, lang, mobileNumber?.takeIf(String::isNotBlank), mobileDesc?.takeIf(String::isNotBlank),
            errorMessage?.takeIf(String::isNotBlank), seconds, countdownTitle, resendTitle, resendPayload,
            slider?.asBoolean == true,
        )
    }

    /** `m:ss` for the visible countdown. */
    fun otpCountdown(seconds: Int): String {
        val safe = seconds.coerceAtLeast(0)
        return "${safe / 60}:${(safe % 60).toString().padStart(2, '0')}"
    }

    /** The sheet shows its description, which is also the fallback text: do not draw it twice. */
    fun repeatsOtpDescription(message: ChatMessage): Boolean {
        val text = message.text.trim().takeIf(String::isNotEmpty) ?: return false
        return otpValidation(message.richContent?.get("otp_validation"))?.description?.trim() == text
    }

    private val blockedRouteSchemes = setOf("javascript", "data", "vbscript", "file")
    fun internalRoute(value: String?): String? {
        val route = value?.trim()?.takeIf { it.isNotEmpty() && it.length <= 2048 } ?: return null
        if (route.any { it.isISOControl() }) return null
        val scheme = route.substringBefore(':', "").takeIf { it.isNotEmpty() && ':' in route && it.none { c -> c == '/' || c == '?' || c == '#' } }
        return route.takeIf { scheme?.lowercase() !in blockedRouteSchemes }
    }
    fun actionValue(button: JsonObject): String? {
        val value = button.get("value") ?: button.get("payload")
        return if (value == null || value.isJsonNull) button.string("id") else if (value.isJsonPrimitive && value.asJsonPrimitive.isString) value.asString else value.toString()
    }
    fun actionUrl(value: String?, base: String? = null): String? {
        if (value.isNullOrBlank()) return null
        val uri = runCatching {
            val parsed = URI(value.trim())
            if (!parsed.isAbsolute && base != null) URI(base).resolve(parsed) else parsed
        }.getOrNull() ?: return null
        return when (uri.scheme?.lowercase()) {
            "http", "https" -> uri.toString().takeIf { !uri.host.isNullOrBlank() && uri.userInfo == null }
            "mailto", "tel" -> uri.toString().takeIf { !uri.schemeSpecificPart.isNullOrBlank() }
            else -> null
        }
    }
    fun hasPreferredText(message: ChatMessage): Boolean {
        fun text(value: com.google.gson.JsonElement?) = value?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.isNotBlank() == true
        return listOf("markdown", "html").any { name -> text(message.richContent?.get(name)) || message.renderables?.any {
            it.isJsonObject && it.asJsonObject.string("name") == name && text(it.asJsonObject.get("payload"))
        } == true }
    }
    fun date(value: String?): java.util.Date? {
        if (value == null || !value.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}"))) return null
        return runCatching { java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).apply { isLenient = false }.parse(value) }.getOrNull()
    }
    fun inputError(field: JsonObject, value: String): String? {
        if (field.flag("required") && value.isBlank()) return "required"
        if (value.isEmpty()) return null
        val valid = when (field.string("input_type") ?: field.string("type")) {
            "email" -> value.matches(Regex("[^\\s@]+@[^\\s@]+"))
            "number" -> value.toDoubleOrNull()?.isFinite() == true
            "date" -> date(value) != null
            "time" -> value.matches(Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9](?::[0-5][0-9](?:\\.[0-9]{1,3})?)?"))
            else -> true
        }
        return if (valid) null else "invalid"
    }
    fun draftKey(message: ChatMessage, renderId: String?, scope: String) = "${message.serverMessageId ?: message.messageId}\u0000${renderId.orEmpty()}\u0000$scope"
    fun pieSweeps(values: List<Double>): List<Float> {
        val positive = values.map { if (it.isFinite() && it > 0) it else 0.0 }
        val max = positive.maxOrNull() ?: return emptyList()
        if (max == 0.0) return positive.map { 0f }
        val scaled = positive.map { it / max }
        val total = scaled.sum()
        return scaled.map { (it / total * 360).toFloat() }
    }
}
