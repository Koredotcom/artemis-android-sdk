package com.artemis.uisdk.chat

import android.content.Intent
import android.widget.LinearLayout
import android.widget.Button
import android.widget.TextView
import com.artemis.uisdk.*
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Native UI regression fixtures. No connection is started and no URL is fetched. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class NativeChatRegressionTest {
    private val context get() = android.view.ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_ArtemisUI)
    /** Template rows wrap controls in chip groups and nested columns; find views anywhere below [root]. */
    private fun descendants(root: android.view.View): Sequence<android.view.View> = sequence {
        yield(root)
        if (root is android.view.ViewGroup) for (i in 0 until root.childCount) yieldAll(descendants(root.getChildAt(i)))
    }
    private fun handle() = ArtemisUI.initialize(context, ArtemisUIConfig(ArtemisConnectionConfig(
        "https://runtime.example.com", "project", "pk", channelName = "mobile")))
    @Test fun minimizeRetainsConversationAndHandleCloseReleasesIt() {
        val handle=handle()
        val model=ArtemisChatViewModel(handle)
        handle.chatViewModel=model
        handle.createChatFragment()
        handle.minimizeChat()
        assertFalse(handle.isChatOpen); assertTrue(handle.isMinimized)
        handle.createChatFragment()
        assertSame(model,handle.chatViewModel);assertFalse(handle.isMinimized)
        handle.close(); assertNull(handle.chatViewModel)
    }
    @Test fun explicitConversationCloseAllowsFreshReopen() {
        val handle=handle();val model=ArtemisChatViewModel(handle);handle.chatViewModel=model
        model.closeSession("CLOSE");assertNull(handle.chatViewModel);assertFalse(handle.isChatOpen)
        assertNotNull(handle.createChatFragment());handle.close()
    }
    @Test fun urlButtonNavigatesWithoutSubmittingAnAction() {
        val callbacks=Callbacks();val parent=LinearLayout(context)
        val renderer=DefaultRichTemplateRenderer(ArtemisFeatureConfig(),ArtemisThemeConfig(),callbacks)
        val message=ChatMessage("a", "a", MessageRole.ASSISTANT, "")
        renderer.renderActions(context,message,parent,JsonParser.parseString("""{"elements":[{"type":"button","id":"link","label":"Open","url":"https://example.com"}]}""").asJsonObject)
        descendants(parent).filterIsInstance<Button>().single { it.text.toString() == "Open" }.performClick()
        assertEquals(0,callbacks.actions)
        val intent=shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW,intent.action);assertEquals("https://example.com",intent.dataString)
    }
    @Test fun carouselButtonPreservesSemanticValue() {
        val callbacks=Callbacks();val parent=LinearLayout(context)
        val renderer=DefaultRichTemplateRenderer(ArtemisFeatureConfig(),ArtemisThemeConfig(),callbacks)
        val message=ChatMessage("a", "a", MessageRole.ASSISTANT, "")
        val holder=ChatMessageAdapter.ChatMessageViewHolder(LinearLayout(context))
        renderer.renderRich(context,holder,message,parent,JsonParser.parseString("""{"carousel":{"cards":[{"title":"Item","buttons":[{"id":"buy","label":"Buy","value":"sku-42"}]}]}}""").asJsonObject)
        fun findButton(view: android.view.View): Button? = if(view is Button) view else if(view is android.view.ViewGroup) (0 until view.childCount).firstNotNullOfOrNull{findButton(view.getChildAt(it))} else null
        findButton(parent)!!.performClick();assertEquals("sku-42",callbacks.value)
    }
    @Test fun fileCardKeepsFilenameVisibleAndDoesNotExpandToScreenHeight() {
        val parent=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL }
        val renderer=DefaultRichTemplateRenderer(ArtemisFeatureConfig(),ArtemisThemeConfig(),Callbacks())
        val message=ChatMessage("file", "file", MessageRole.ASSISTANT, "")
        renderer.renderRich(context,ChatMessageAdapter.ChatMessageViewHolder(LinearLayout(context)),message,parent,
            JsonParser.parseString("""{"file":{"url":"https://example.com/ticket.pdf","filename":"TravelDesk-dev-ticket.pdf","size_bytes":245760}}""").asJsonObject)
        val width=(300*context.resources.displayMetrics.density).toInt()
        parent.measure(android.view.View.MeasureSpec.makeMeasureSpec(width,android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(0,android.view.View.MeasureSpec.UNSPECIFIED))
        val filename = descendants(parent).filterIsInstance<android.widget.TextView>()
            .single { it !is Button && it.text.toString() == "TravelDesk-dev-ticket.pdf" }
        assertTrue("Filename must have width next to Open", filename.measuredWidth > width/3)
        assertTrue("File card must remain compact", parent.measuredHeight < 180*context.resources.displayMetrics.density)
        renderer.clearCaches()
    }
    @Test fun legacyYamlAndHostedBootstrapConfigurationLoad() {
        val config=ArtemisConfigLoader.fromMap(mapOf("connection" to mapOf("endpoint" to "https://runtime.example.com", "project_id" to "p", "api_key" to "pk"), "channel" to mapOf("channel_name" to "mobile")))
        assertEquals("pk",config.connection.apiKey);assertEquals(5,config.reconnection.maxAttempts);assertEquals(0,config.session.idleDisconnectTimeoutMs)
        val hosted=ArtemisConfigLoader.fromMap(mapOf("connection" to mapOf("endpoint" to "https://runtime.example.com", "project_id" to "p", "bootstrap_token" to "bt")))
        assertEquals("bt",hosted.connection.bootstrapToken)
    }
    @Test fun yamlCanConfigureHostNavigationAndMinimizeVisibility() {
        val config = ArtemisConfigLoader.fromMap(mapOf(
            "connection" to mapOf("endpoint" to "https://runtime.example.com", "project_id" to "p", "api_key" to "pk"),
            "channel" to mapOf("channel_name" to "mobile"),
            "navigation" to mapOf("route_links_to_host" to true),
            "features" to mapOf("show_minimize_button" to false),
            "theme" to mapOf("message_timestamp_date_format" to "yyyy-MM-dd"),
        ))
        assertTrue(config.navigation.routeLinksToHost)
        assertFalse(config.features.showMinimizeButton)
        assertEquals("yyyy-MM-dd", config.theme.messageTimestampDateFormat)
    }
    @Test fun hostDatePatternTakesPrecedenceOverRuntimeWidgetTheme() {
        val handle = ArtemisUI.initialize(context, ArtemisUIConfig(
            ArtemisConnectionConfig("https://runtime.example.com", "project", "pk", channelName = "mobile"),
            theme = ArtemisThemeConfig(messageTimestampDateFormat = "dd MMM yyyy"),
        ))
        handle.applyRuntimeBranding(JsonParser.parseString("""{"widgetConfig":{"theme":{"messageTimestampDateFormat":"mm-dd-yy"}}}""").asJsonObject)
        assertEquals("dd MMM yyyy", handle.presentation.value.timestampSettings.datePattern)
        handle.close()
    }
    @Test fun routedDeepLinkAndWebLinkUseHostCallbackWithoutStartingBrowser() {
        val handle = ArtemisUI.initialize(context, ArtemisUIConfig(
            ArtemisConnectionConfig("https://runtime.example.com", "project", "pk", channelName = "mobile"),
            navigation = ArtemisNavigationConfig(routeLinksToHost = true),
        ))
        val callbacks = Callbacks()
        val renderer = DefaultRichTemplateRenderer(ArtemisFeatureConfig(), ArtemisThemeConfig(), callbacks, handle)
        val parent = LinearLayout(context)
        val message = ChatMessage("assistant", "assistant", MessageRole.ASSISTANT, "")
        renderer.renderRich(context, ChatMessageAdapter.ChatMessageViewHolder(LinearLayout(context)), message, parent,
            JsonParser.parseString("""{"deep_link":{"elements":[{"title":"Account","url":"/account","navigation_type":"internal"},{"title":"Help","url":"https://example.com/help","navigation_type":"external"}]}}""").asJsonObject)
        descendants(parent).filterIsInstance<TextView>().single { it.text == "Account" }.performClick()
        assertEquals("/account", callbacks.navigationUrl)
        assertTrue(callbacks.navigationIsInternal)
        descendants(parent).filterIsInstance<TextView>().single { it.text == "Help" }.performClick()
        assertEquals("https://example.com/help", callbacks.navigationUrl)
        assertFalse(callbacks.navigationIsInternal)
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
        renderer.clearCaches(); handle.close()
    }
    @Test fun markdownLinksUseHostCallbackWhenRoutingIsEnabled() {
        val handle = ArtemisUI.initialize(context, ArtemisUIConfig(
            ArtemisConnectionConfig("https://runtime.example.com", "project", "pk", channelName = "mobile"),
            navigation = ArtemisNavigationConfig(routeLinksToHost = true),
        ))
        val callbacks = Callbacks()
        val adapter = ChatMessageAdapter(ArtemisFeatureConfig(), ArtemisThemeConfig(), callbacks, handle)
        val message = ChatMessage("assistant", "assistant", MessageRole.ASSISTANT, "[Help](https://example.com/help)")
        adapter.submitList(listOf(message))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        val holder = adapter.onCreateViewHolder(LinearLayout(context), 0)
        adapter.onBindViewHolder(holder, 0)
        val link = (holder.textView.text as android.text.Spanned)
            .getSpans(0, holder.textView.text.length, android.text.style.URLSpan::class.java).single()
        link.onClick(holder.textView)
        assertEquals("https://example.com/help", callbacks.navigationUrl)
        assertFalse(callbacks.navigationIsInternal)
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
        handle.close()
    }
    @Test fun messageBubbleTextRemainsSelectableWhenLinksAreEnabledOrDisabled() {
        val messages = listOf(
            ArtemisFeatureConfig(linkifyPhoneNumbers = true) to ChatMessage("user", "user", MessageRole.USER, "User text"),
            ArtemisFeatureConfig(linkifyPhoneNumbers = false) to ChatMessage("assistant", "assistant", MessageRole.ASSISTANT, "Assistant text"),
        )
        messages.forEach { (features, message) ->
            val adapter = ChatMessageAdapter(features, ArtemisThemeConfig(), Callbacks())
            adapter.submitList(listOf(message))
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            val holder = adapter.onCreateViewHolder(LinearLayout(context), 0)
            adapter.onBindViewHolder(holder, 0)
            assertTrue("${message.role} bubble must support text selection", holder.textView.isTextSelectable)
        }
    }
    @Test fun actionButtonSubmitsOnceFromASingleTap() {
        val callbacks = Callbacks(); val parent = LinearLayout(context)
        val renderer = DefaultRichTemplateRenderer(ArtemisFeatureConfig(), ArtemisThemeConfig(), callbacks)
        val message = ChatMessage("assistant", "assistant", MessageRole.ASSISTANT, "")
        renderer.renderActions(context, message, parent,
            JsonParser.parseString("""{"elements":[{"type":"button","id":"confirm","label":"Confirm"}]}""").asJsonObject)
        descendants(parent).filterIsInstance<Button>().single { it.text.toString() == "Confirm" }.performClick()
        descendants(parent).filterIsInstance<Button>().single { it.text.toString() == "Confirm" }.performClick()
        assertEquals(1, callbacks.actions)
    }
    @Test fun optInSessionIdentitySurvivesHandleRecreationAndIsScoped() {
        fun persistent(channel:String)=ArtemisUI.initialize(context,ArtemisUIConfig(ArtemisConnectionConfig("https://runtime.example.com","project","pk",channelName=channel,clientSessionIdentifier=true)))
        val first=persistent("mobile");val id=first.clientSessionIdentifier;first.close()
        val second=persistent("mobile");assertEquals(id,second.clientSessionIdentifier)
        val other=persistent("other");assertNotEquals(id,other.clientSessionIdentifier)
        second.endSession();assertTrue(second.requestsNewSession);second.close()
        val reopened=persistent("mobile");assertTrue(reopened.requestsNewSession);reopened.confirmSession();assertFalse(reopened.requestsNewSession)
        reopened.close();other.close()
    }
    private class Callbacks:ChatMessageAdapter.Callbacks {
        var actions=0;var value:String?=null
        var navigationUrl:String?=null;var navigationIsInternal=false
        override fun onAction(message:ChatMessage,actionIdentifier:String,actionValue:String?,formData:Map<String,String>?,renderIdentifier:String?) { actions++;value=actionValue }
        override fun onFeedback(message:ChatMessage,feedbackType:String,rating:Int,feedbackText:String?) {}
        override fun onNavigationRequested(message:ChatMessage,url:String,title:String?,isInternal:Boolean) { navigationUrl=url;navigationIsInternal=isInternal }
        override fun isLocked(message:ChatMessage,actionIdentifier:String)=false
    }
}
