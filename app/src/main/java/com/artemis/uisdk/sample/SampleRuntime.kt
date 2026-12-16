package com.artemis.uisdk.sample

import artemis.socket.ArtemisSocketConfiguration
import com.google.gson.JsonParseException
import com.google.gson.JsonParser

/** Runtime settings from sample-runtime.local.properties or environment variables. */
object SampleRuntime {
    private val channelId get() = BuildConfig.ARTEMIS_SAMPLE_CHANNEL_ID.trim().ifEmpty { null }
    private val channelName get() = BuildConfig.ARTEMIS_SAMPLE_CHANNEL_NAME.trim().ifEmpty { "Support" }

    fun customerSessionProvider(): CustomerSessionBootstrapProvider {
        val customAttributes = BuildConfig.ARTEMIS_SAMPLE_CUSTOM_ATTRIBUTES_JSON.trim().takeIf { it.isNotEmpty() }?.let {
            val parsed = try {
                JsonParser.parseString(it)
            } catch (error: JsonParseException) {
                throw IllegalArgumentException("CUSTOM_ATTRIBUTES_JSON must be a JSON object")
            }
            require(parsed.isJsonObject) { "CUSTOM_ATTRIBUTES_JSON must be a JSON object" }
            parsed.asJsonObject
        }
        return CustomerSessionBootstrapProvider(
            endpoint = BuildConfig.ARTEMIS_SAMPLE_ENDPOINT,
            channelSecret = BuildConfig.ARTEMIS_SAMPLE_CHANNEL_SECRET.trim(),
            tenantId = BuildConfig.ARTEMIS_SAMPLE_TENANT_ID.trim(),
            projectId = BuildConfig.ARTEMIS_SAMPLE_PROJECT_ID.trim(),
            channelId = channelId,
            channelName = if (channelId == null) channelName else null,
            verifiedUserId = BuildConfig.ARTEMIS_SAMPLE_VERIFIED_USER_ID.trim(),
            customAttributes = customAttributes,
        )
    }

    /** Live calls need a verified customer, so this uses the hosted bootstrap and not the API key. */
    fun socketConfiguration(): ArtemisSocketConfiguration = ArtemisSocketConfiguration.builder()
        .endpoint(BuildConfig.ARTEMIS_SAMPLE_ENDPOINT.trim())
        .projectId(BuildConfig.ARTEMIS_SAMPLE_PROJECT_ID.trim())
        .bootstrapTokenProvider(customerSessionProvider())
        .build()
}
