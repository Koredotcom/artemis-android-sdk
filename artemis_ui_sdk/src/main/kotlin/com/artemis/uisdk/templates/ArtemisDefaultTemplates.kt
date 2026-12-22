package com.artemis.uisdk.templates

/** Built-in richContent keys, in rendering order. Channel-specific payloads use text fallbacks. */
object ArtemisDefaultTemplates {
    @JvmField
    val types: List<String> = listOf(
        "markdown", "carousel", "image", "html", "video", "audio", "file",
        "list", "kpi", "table", "chart", "form", "progress", "feedback", "otp_validation",
        "quick_replies", "adaptive_card", "deep_link", "slack", "ag_ui", "whatsapp",
    )
}
