package com.artemis.uisdk.chat

import android.graphics.Color
import android.app.AlertDialog
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.artemis.uisdk.ArtemisUI
import com.artemis.uisdk.ArtemisUiEvent
import com.artemis.uisdk.ArtemisUiHandle
import com.artemis.uisdk.ArtemisTaskRemovalService
import com.artemis.uisdk.R
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import com.artemis.uisdk.ArtemisPresentation
import com.artemis.uisdk.ArtemisChatHeaderContext
import com.artemis.uisdk.ArtemisChatFooterContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class ArtemisChatFragment : Fragment() {
    companion object {
        private const val ARG_HANDLE_IDENTIFIER = "handle"
        private const val ARG_CHAT_TITLE = "title"
        fun create(handleIdentifier: String, chatTitle: String) = ArtemisChatFragment().apply {
            arguments = Bundle().apply {
                putString(ARG_HANDLE_IDENTIFIER, handleIdentifier)
                putString(ARG_CHAT_TITLE, chatTitle)
            }
        }
    }

    private lateinit var artemisUiHandle: ArtemisUiHandle
    private lateinit var artemisChatViewModel: ArtemisChatViewModel
    private lateinit var chatMessagesRecyclerView: RecyclerView
    private lateinit var connectionStatusTextView: TextView
    private lateinit var typingIndicatorTextView: TextView
    private lateinit var messageInputEditText: EditText
    private lateinit var attachButton: android.widget.ImageButton
    private lateinit var attachmentStrip: AttachmentComposerStrip
    private lateinit var errorView: TextView
    private val filePicker = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty() && ::artemisChatViewModel.isInitialized) artemisChatViewModel.uploadAttachments(uris)
    }
    private val contactCenterCallLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val endpoint = activeMediaEndpoint
        val remoteEnded = result.resultCode == ArtemisContactCenterCallActivity.RESULT_REMOTE_TERMINATED ||
            result.data?.getStringExtra(ArtemisContactCenterCallActivity.EXTRA_END_REASON) == "remote_ended"
        if (endpoint != null && !remoteEnded && ::artemisChatViewModel.isInitialized) {
            val reason = result.data?.getStringExtra(ArtemisContactCenterCallActivity.EXTRA_END_REASON)
                ?.takeIf(String::isNotBlank) ?: "user_ended"
            artemisChatViewModel.terminateAgentMediaCall(endpoint, reason)
        }
        activeMediaEndpoint = null
        acceptedMediaCallId = null
        pendingMediaInvite = null
    }
    private lateinit var sendMessageButton: android.widget.ImageButton
    private lateinit var retryConnectionButton: Button
    private lateinit var chatMessageAdapter: ChatMessageAdapter
    private var isConfigurationUnavailable = false
    private var artemisUiHandleListenerRegistration: AutoCloseable? = null
    private val scrollFollow = ChatScrollFollow()
    private var submittedMessages: List<ChatMessage>? = null
    private var wasMinimized = false
    private var appliedPresentation: ArtemisPresentation? = null
    private var defaultHeaderView: View? = null
    private var defaultFooterView: View? = null
    private var customHeaderView: View? = null
    /** Status bar height, applied to whichever header is installed so its color fills the bar (edge-to-edge). */
    private var statusBarInsetTop = 0
    private var headerInsetTarget: View? = null
    private var headerBasePaddingTop = 0
    private var customHeaderTitle: String? = null
    private val customFooterEnabled = MutableStateFlow(false)
    private var incomingCallDialog: AlertDialog? = null
    private var closePromptDialog: AlertDialog? = null
    private var displayedMediaInviteKey: String? = null
    private val handledMediaInviteKeys = linkedSetOf<String>()
    private var pendingMediaInvite: ArtemisUiEvent.AgentMediaInvite? = null
    private var acceptedMediaCallId: String? = null
    private var activeMediaEndpoint: AgentMediaEndpoint? = null
    private val chatTitle: String get() = arguments?.getString(ARG_CHAT_TITLE) ?: "Chat"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val handleIdentifier = requireArguments().getString(ARG_HANDLE_IDENTIFIER).orEmpty()
        val resolvedUiHandle = ArtemisUI.resolveHandle(handleIdentifier)
        if (resolvedUiHandle == null) {
            isConfigurationUnavailable = true
            return
        }
        artemisUiHandle = resolvedUiHandle
        artemisChatViewModel = artemisUiHandle.chatViewModel ?: ArtemisChatViewModel(artemisUiHandle).also {
            artemisUiHandle.chatViewModel = it
        }
    }

    override fun onCreateView(inflater: android.view.LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val context = requireContext()
        if (isConfigurationUnavailable) return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(
                convertDpToPixels(24), convertDpToPixels(24),
                convertDpToPixels(24), convertDpToPixels(24),
            )
            addView(TextView(context).apply {
                text = context.getString(R.string.configuration_unavailable_reopen_chat)
                textSize = 16f
                gravity = Gravity.CENTER
            })
            addView(Button(context).apply {
                text = context.getString(R.string.close)
                setOnClickListener {
                    if (activity is ArtemisChatActivity) (activity as ArtemisChatActivity).closeChat()
                    else parentFragmentManager.popBackStack()
                }
            })
        }
        val primaryColor = color(artemisUiHandle.config.theme.primary, Color.rgb(37, 99, 235))
        val chatRootView = inflater.inflate(R.layout.artemis_fragment_chat, container, false)
        chatRootView.findViewById<View>(R.id.artemis_empty).visibility = View.GONE
        // Until Runtime branding arrives, show only a neutral page with the connection status
        // (artemis_loading); the themed surface stays hidden so no default theme flashes.
        artemisUiHandle.config.theme.background?.let { chatRootView.setBackgroundColor(color(it, Color.WHITE)) }
        // Keep system chrome neutral, matching the loading page behind it.
        updateStatusBarColor((chatRootView.background as? android.graphics.drawable.ColorDrawable)?.color
            ?: requireContext().getColor(R.color.artemis_background))
        defaultHeaderView = chatRootView.findViewById(R.id.artemis_header)
        defaultFooterView = chatRootView.findViewById(R.id.artemis_composer)
        chatRootView.findViewById<View>(R.id.artemis_header).setBackgroundColor(Color.WHITE)
        chatRootView.findViewById<TextView>(R.id.artemis_title).text = chatTitle
        chatRootView.findViewById<TextView>(R.id.artemis_avatar).text =
            chatTitle.trim().take(1).uppercase().ifBlank { "A" }
        chatRootView.findViewById<View>(R.id.artemis_minimize).setOnClickListener {
            wasMinimized = true
            artemisUiHandle.minimizeChat()
            dismissChat()
        }
        chatRootView.findViewById<View>(R.id.artemis_close).setOnClickListener { showCloseAlert() }
        connectionStatusTextView = chatRootView.findViewById(R.id.artemis_status)
        typingIndicatorTextView = chatRootView.findViewById(R.id.artemis_typing)
        retryConnectionButton = chatRootView.findViewById<Button>(R.id.artemis_retry).apply {
            setOnClickListener { artemisChatViewModel.retry() }
        }
        errorView = chatRootView.findViewById(R.id.artemis_error)
        // Capture references to the SDK header's status view before replacing that header.
        installCustomHeader(chatTitle)
        attachmentStrip = AttachmentComposerStrip(chatRootView, primaryColor,
            artemisChatViewModel::cancelAttachmentUpload, artemisChatViewModel::retryAttachment, artemisChatViewModel::removePendingAttachment)
        attachButton = chatRootView.findViewById<android.widget.ImageButton>(R.id.artemis_attach).apply {
            visibility = if (artemisChatViewModel.attachmentsEnabled) View.VISIBLE else View.GONE
            setOnClickListener { filePicker.launch(artemisUiHandle.config.attachment.allowedMimeTypes.toTypedArray()) }
        }
        messageInputEditText = chatRootView.findViewById<EditText>(R.id.artemis_input).apply {
            setText(artemisChatViewModel.composerDraft); setSelection(text.length)
        }
        sendMessageButton = chatRootView.findViewById<android.widget.ImageButton>(R.id.artemis_send).apply {
            backgroundTintList = android.content.res.ColorStateList.valueOf(primaryColor)
            imageTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            setOnClickListener { sendCurrentMessage() }
        }
        messageInputEditText.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {
                artemisChatViewModel.updateComposerDraft(text?.toString().orEmpty())
                updateSendState()
                artemisChatViewModel.sendPresence(!text.isNullOrBlank())
                artemisChatViewModel.markActivity()
            }
            override fun afterTextChanged(editableText: android.text.Editable?) = Unit
        })
        messageInputEditText.setOnEditorActionListener { _, editorActionIdentifier, _ ->
            if (editorActionIdentifier == EditorInfo.IME_ACTION_SEND) { sendCurrentMessage(); true } else false
        }
        installCustomFooter()
        chatMessagesRecyclerView = chatRootView.findViewById<RecyclerView>(R.id.artemis_messages).apply {
            layoutManager = LinearLayoutManager(context).also { it.stackFromEnd = true }
            itemAnimator = null
            setItemViewCacheSize(6)
            setHasFixedSize(true)
        }
        chatMessageAdapter = ChatMessageAdapter(
            features = artemisUiHandle.config.features,
            theme = artemisUiHandle.branding.theme,
            handle = artemisUiHandle,
            callbacks = object : ChatMessageAdapter.Callbacks {
                override fun onAuthorize(message: ChatMessage, rowId: String) = openAuthorization(message.messageId, rowId)
                override fun onCheckAuthorization(message: ChatMessage, rowId: String) = artemisChatViewModel.verifyAuthorization(message.messageId, rowId)
                override fun onCancelAuthorization(message: ChatMessage, rowId: String) = artemisChatViewModel.cancelAuthorization(message.messageId, rowId)
                override fun onAction(message: ChatMessage, actionIdentifier: String, actionValue: String?, formData: Map<String, String>?, renderIdentifier: String?) =
                    artemisChatViewModel.submitAction(message.messageId, actionIdentifier, actionValue, formData, renderIdentifier)
                override fun onFeedback(message: ChatMessage, feedbackType: String, rating: Int, feedbackText: String?) {
                    message.serverMessageId?.let { serverMessageId ->
                        artemisChatViewModel.submitFeedback(serverMessageId, feedbackType, rating, feedbackText)
                    }
                }
                override fun onSubmitText(message: ChatMessage, text: String) = artemisChatViewModel.sendSensitiveText(text)
                override fun isLatestMessage(message: ChatMessage) =
                    artemisChatViewModel.state.value.messages.lastOrNull()?.messageId == message.messageId
                override fun onInternalDeepLink(message: ChatMessage, url: String, title: String) = openInternalDeepLink(message, url, title)
                override fun onNavigationRequested(message: ChatMessage, url: String, title: String?, isInternal: Boolean) =
                    openHostNavigation(message, url, title, isInternal)
                override fun isTemplateLocked(message: ChatMessage, actionIdentifier: String, renderId: String?) = artemisChatViewModel.isTemplateActionLocked(message.messageId, actionIdentifier, renderId)
                override fun templateDraft(message: ChatMessage, renderId: String?, scope: String, signature: com.google.gson.JsonObject) = artemisChatViewModel.templateDraft(message, renderId, scope, signature)
                override fun onTemplateDraft(message: ChatMessage, renderId: String?, scope: String, signature: com.google.gson.JsonObject, values: Map<String, String>) = artemisChatViewModel.updateTemplateDraft(message, renderId, scope, signature, values)
                override fun feedbackState(message: ChatMessage, data: com.google.gson.JsonObject) = artemisChatViewModel.feedbackState(message, data)
                override fun onFeedbackDraft(message: ChatMessage, data: com.google.gson.JsonObject, draft: FeedbackDraft) = artemisChatViewModel.updateFeedbackDraft(message, data, draft)
                override fun onFeedbackResponse(message: ChatMessage, data: com.google.gson.JsonObject, draft: FeedbackDraft) =
                    artemisChatViewModel.submitFeedbackResponse(message.messageId, draft, FeedbackContracts.renderId(message, data))
                override fun onAttachment(message: ChatMessage, attachment: AttachmentRef) {
                    artemisChatViewModel.openAttachment(attachment) { url ->
                        this@ArtemisChatFragment.context?.takeIf { view != null }?.let { ctx -> runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
                            .onFailure { artemisChatViewModel.contactCenterError(label(R.string.artemis_no_attachment_app)) } }
                    }
                }
                override fun onTransferSurvey(message: ChatMessage, score: Int, comments: String?) = artemisChatViewModel.submitTransferSurvey(message.messageId, score, comments)
                override fun surveyDraft(message: ChatMessage) = artemisChatViewModel.surveyDraft(message.messageId)
                override fun onSurveyDraft(message: ChatMessage, draft: SurveyDraft) = artemisChatViewModel.updateSurveyDraft(message.messageId, draft)
                override fun onContactCenterError(message: String) = artemisChatViewModel.contactCenterError(message)
                override fun isLocked(message: ChatMessage, actionIdentifier: String) =
                    artemisChatViewModel.isActionLocked(message.messageId, actionIdentifier)
            },
        )
        chatMessagesRecyclerView.adapter = chatMessageAdapter
        chatMessagesRecyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                scrollFollow.scrollStateChanged(newState == RecyclerView.SCROLL_STATE_IDLE, !recyclerView.canScrollVertically(1))
            }
        })
        return chatRootView
    }

    private fun installCustomHeader(title: String) {
        val builder = artemisUiHandle.activeChatOptions.headerBuilder ?: return
        if (customHeaderTitle == title && customHeaderView != null) return
        val current = customHeaderView ?: defaultHeaderView ?: return
        val parent = current.parent as? ViewGroup ?: return
        val replacement = builder.build(requireContext(), ArtemisChatHeaderContext(
            title = title,
            showMinimizeButton = artemisUiHandle.config.features.showMinimizeButton,
            onMinimize = {
                wasMinimized = true
                artemisUiHandle.minimizeChat()
                dismissChat()
            },
            onClose = { showCloseAlert() },
        ))
        require(replacement.parent == null) { "Custom chat header must be an unattached view" }
        replaceChild(parent, current, replacement)
        customHeaderView = replacement
        customHeaderTitle = title
        applyHeaderStatusBarInset()
    }

    private fun installCustomFooter() {
        val builder = artemisUiHandle.activeChatOptions.footerBuilder ?: return
        val old = defaultFooterView ?: return
        val parent = old.parent as? ViewGroup ?: return
        val input = messageInputEditText
        val preview = old.findViewById<View>(R.id.artemis_attachment_preview)
        (input.parent as? ViewGroup)?.removeView(input)
        (preview.parent as? ViewGroup)?.removeView(preview)
        // Outside the SDK pill the input needs its own field outline, as before.
        input.background = androidx.core.content.ContextCompat.getDrawable(requireContext(), R.drawable.artemis_composer_background)
        input.setPaddingRelative(convertDpToPixels(14), input.paddingTop, convertDpToPixels(14), input.paddingBottom)
        val replacement = builder.build(requireContext(), ArtemisChatFooterContext(
            input = input,
            enabled = customFooterEnabled.asStateFlow(),
            attachmentPreview = preview,
            onSend = ::sendCurrentMessage,
            onAttach = if (artemisChatViewModel.attachmentsEnabled) {
                { filePicker.launch(artemisUiHandle.config.attachment.allowedMimeTypes.toTypedArray()) }
            } else null,
        ))
        require(replacement.parent == null) { "Custom chat footer must be an unattached view" }
        replaceChild(parent, old, replacement)
        defaultFooterView = null
    }

    private fun replaceChild(parent: ViewGroup, old: View, replacement: View) {
        val index = parent.indexOfChild(old)
        val params = old.layoutParams
        parent.removeViewAt(index)
        parent.addView(replacement, index, params)
    }

    override fun onStart() {
        super.onStart()
        if (::artemisChatViewModel.isInitialized) {
            artemisChatViewModel.start()
            artemisChatViewModel.returnedToForeground(
                agentCallActive = activeMediaEndpoint != null || acceptedMediaCallId != null || pendingMediaInvite != null,
            )
            pendingMediaInvite?.takeIf { acceptedMediaCallId == null }?.let(::showIncomingMediaInvite)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (isConfigurationUnavailable) return
        ArtemisTaskRemovalService.start(requireContext())
        if (activity is ArtemisChatActivity) installSystemBarInsets(view)
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = showCloseAlert()
        })
        artemisUiHandleListenerRegistration = artemisUiHandle.addListener { event ->
            activity?.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                when (event) {
                    is ArtemisUiEvent.AgentMediaInvite -> {
                        pendingMediaInvite = event
                        showIncomingMediaInvite(event)
                    }
                    is ArtemisUiEvent.AgentMediaEndpointReleased -> launchContactCenterCall(event.endpoint)
                    is ArtemisUiEvent.AgentMediaCallTerminated -> {
                        val callId = event.call.callId
                        if (callId == null || callId == activeMediaEndpoint?.callId || callId == pendingMediaInvite?.callId) {
                            incomingCallDialog?.dismiss()
                            incomingCallDialog = null
                            ArtemisContactCenterCallActivity.finishActiveAsRemote()
                            if (activeMediaEndpoint == null) {
                                pendingMediaInvite = null
                                acceptedMediaCallId = null
                            }
                        }
                    }
                    is ArtemisUiEvent.Closed -> if (event.reason in setOf("HANDLE_CLOSED", "END_SESSION")) dismissChat()
                    else -> Unit
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(artemisChatViewModel.state, artemisUiHandle.presentation, artemisChatViewModel.initializationComplete) { state, presentation, initialized ->
                    Triple(state, presentation, initialized)
                }.collect { (chatUiState, presentation, initialized) ->
                    // Closing resets the handle's branding and state for the next chat while this
                    // screen is still animating out; keep showing what the user last saw.
                    if (artemisChatViewModel.isSessionClosed) return@collect
                    applyPresentation(view, presentation)
                    if (initialized) {
                        val theme = presentation.branding.theme
                        updateStatusBarColor(color(theme.headerBackground ?: theme.primary, requireContext().getColor(R.color.artemis_primary)))
                    }
                    view.findViewById<View>(R.id.artemis_chat_surface).visibility = if (initialized) View.VISIBLE else View.INVISIBLE
                    view.findViewById<View>(R.id.artemis_loading).visibility = if (initialized) View.GONE else View.VISIBLE
                    connectionStatusTextView.text = when {
                        chatUiState.isOffline -> label(R.string.artemis_offline)
                        chatUiState.connectionStatus == ConnectionStatus.CONNECTED -> when (chatUiState.agentTransferStatus) {
                            AgentTransferStatus.QUEUED -> label(R.string.artemis_agent_waiting)
                            AgentTransferStatus.CONNECTED -> label(R.string.artemis_agent_connected)
                            else -> label(R.string.artemis_connected)
                        }
                        chatUiState.connectionStatus == ConnectionStatus.CONNECTING -> presentation.branding.connectingStatusText ?: label(R.string.artemis_connecting)
                        chatUiState.connectionStatus == ConnectionStatus.RECONNECTING -> label(R.string.artemis_reconnecting)
                        chatUiState.connectionStatus == ConnectionStatus.FAILED -> chatUiState.errorMessage ?: label(R.string.artemis_connection_failed)
                        else -> chatUiState.errorMessage ?: label(R.string.artemis_disconnected)
                    }
                    if (!initialized) {
                        // Branding text is not known yet, so the loading page uses SDK strings only.
                        view.findViewById<TextView>(R.id.artemis_loading_status).text = when {
                            chatUiState.isOffline -> label(R.string.artemis_offline)
                            chatUiState.connectionStatus == ConnectionStatus.RECONNECTING -> label(R.string.artemis_reconnecting)
                            else -> label(R.string.artemis_connecting)
                        }
                    }
                    typingIndicatorTextView.text = chatUiState.activityText ?: if (chatUiState.agentTransferStatus == AgentTransferStatus.CONNECTED) label(R.string.artemis_agent_typing) else label(R.string.artemis_typing)
                    typingIndicatorTextView.visibility = if (artemisUiHandle.config.features.typingIndicator && (chatUiState.isTyping || chatUiState.initialAssistantMessagePending)) View.VISIBLE else View.GONE
                    retryConnectionButton.visibility = if (chatUiState.connectionStatus in setOf(ConnectionStatus.DISCONNECTED, ConnectionStatus.FAILED)) View.VISIBLE else View.GONE
                    val canSendMessages = chatUiState.connectionStatus == ConnectionStatus.CONNECTED && !chatUiState.isOffline
                    customFooterEnabled.value = canSendMessages
                    messageInputEditText.isEnabled = canSendMessages
                    attachButton.visibility = if (artemisChatViewModel.attachmentsEnabled) View.VISIBLE else View.GONE
                    attachButton.isEnabled = canSendMessages && chatUiState.attachmentDrafts.size < artemisChatViewModel.maxAttachmentsPerMessage
                    attachButton.alpha = if (attachButton.isEnabled) 1f else .45f
                    attachButton.contentDescription = if (chatUiState.attachmentDrafts.size >= artemisChatViewModel.maxAttachmentsPerMessage)
                        label(R.string.artemis_attachment_limit_reached, artemisChatViewModel.maxAttachmentsPerMessage) else label(R.string.artemis_attach_file)
                    attachmentStrip.render(chatUiState.attachmentDrafts, canSendMessages && artemisChatViewModel.attachmentsEnabled)
                    errorView.text = chatUiState.errorMessage.orEmpty()
                    errorView.visibility = if (chatUiState.errorMessage.isNullOrBlank()) View.GONE else View.VISIBLE
                    updateSendState()
                    // Connection/status changes must not submit the same list or snap the user's scroll position.
                    if (submittedMessages != chatUiState.messages) {
                        submittedMessages = chatUiState.messages
                        chatMessageAdapter.submitList(chatUiState.messages) {
                            if (this@ArtemisChatFragment.view != null &&
                                viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                                scrollFollow.shouldFollow && chatMessageAdapter.itemCount > 0) {
                                chatMessagesRecyclerView.scrollToPosition(chatMessageAdapter.itemCount - 1)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun label(id: Int, vararg args: Any) = artemisUiHandle.presentation.value.strings.text(requireContext(), id, *args)

    private fun showIncomingMediaInvite(event: ArtemisUiEvent.AgentMediaInvite) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val inviteKey = event.idempotencyKey ?: event.mediaSessionId ?: listOf(
            event.conversationId,
            event.providerConversationId,
            event.callType,
        ).joinToString("|")
        if (inviteKey in handledMediaInviteKeys || displayedMediaInviteKey == inviteKey && incomingCallDialog?.isShowing == true) return
        displayedMediaInviteKey = inviteKey
        incomingCallDialog?.dismiss()
        val titleId = if (event.callType == "video") R.string.artemis_incoming_video_call_title
        else R.string.artemis_incoming_audio_call_title
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(label(titleId))
            .setMessage(label(R.string.artemis_incoming_call_message))
            .setNegativeButton(label(R.string.artemis_reject_call)) { _, _ ->
                if (artemisChatViewModel.respondToAgentMediaInvite(event.toAgentMediaInvite(), accepted = false)) {
                    handledMediaInviteKeys.add(inviteKey)
                    pendingMediaInvite = null
                }
            }
            .setPositiveButton(label(R.string.artemis_accept_call)) { _, _ ->
                if (artemisChatViewModel.respondToAgentMediaInvite(event.toAgentMediaInvite(), accepted = true)) {
                    handledMediaInviteKeys.add(inviteKey)
                    acceptedMediaCallId = event.callId ?: event.mediaSessionId ?: event.conversationId
                    pendingMediaInvite = event
                }
            }
            .create()
        incomingCallDialog = dialog
        dialog.setCanceledOnTouchOutside(false)
        dialog.setCancelable(false)
        dialog.setOnDismissListener {
            if (incomingCallDialog === dialog) incomingCallDialog = null
        }
        dialog.show()
    }

    private fun ArtemisUiEvent.AgentMediaInvite.toAgentMediaInvite() = AgentMediaInvite(
        callType = callType,
        conversationId = conversationId,
        providerConversationId = providerConversationId,
        providerAccountId = providerAccountId,
        mediaSessionId = mediaSessionId,
        idempotencyKey = idempotencyKey,
        callId = callId,
        displayName = displayName,
    )

    private fun launchContactCenterCall(endpoint: AgentMediaEndpoint) {
        if (!::artemisChatViewModel.isInitialized || acceptedMediaCallId != endpoint.callId || activeMediaEndpoint != null) return
        if (!isAdded || activity == null) return
        activeMediaEndpoint = endpoint
        incomingCallDialog?.dismiss()
        val intent = ArtemisContactCenterCallActivity.intent(
            requireContext(),
            endpoint,
            artemisChatViewModel.currentContactCenterSbcDetails(),
            artemisUiHandle.config.connection.endpoint,
            artemisUiHandle.config.contactCenter,
            artemisUiHandle.handleIdentifier,
        )
        runCatching { contactCenterCallLauncher.launch(intent) }
            .onFailure {
                activeMediaEndpoint = null
                acceptedMediaCallId = null
                artemisChatViewModel.terminateAgentMediaCall(endpoint, "call_ui_unavailable")
                artemisChatViewModel.contactCenterError(label(R.string.artemis_call_response_failed))
            }
    }

    private fun applyPresentation(root: View, value: ArtemisPresentation) {
        if (appliedPresentation == value) return
        val theme = value.branding.theme
        val primary = color(theme.primary, requireContext().getColor(R.color.artemis_primary))
        val headerBackground = color(theme.headerBackground, primary)
        val headerText = color(theme.headerText, if (androidx.core.graphics.ColorUtils.calculateLuminance(headerBackground) > .5) Color.BLACK else Color.WHITE)
        root.setBackgroundColor(color(theme.background, requireContext().getColor(R.color.artemis_background)))
        val title = value.branding.assistantName ?: chatTitle
        installCustomHeader(title)
        defaultHeaderView?.let { header ->
            header.setBackgroundColor(headerBackground)
            header.findViewById<TextView>(R.id.artemis_title).apply { text = title; setTextColor(headerText) }
            connectionStatusTextView.setTextColor(headerText)
            val avatar = header.findViewById<TextView>(R.id.artemis_avatar)
            avatar.text = title.trim().take(1).uppercase().ifBlank { "A" }
            avatar.setTextColor(headerText)
            val logo = header.findViewById<android.widget.ImageView>(R.id.artemis_logo)
            // Resolvers are host-controlled local asset lookup. No image HTTP request is made here.
            if (appliedPresentation == null || appliedPresentation?.branding?.logoUrl != value.branding.logoUrl || appliedPresentation?.logoResolver !== value.logoResolver) {
                val drawable = value.branding.logoUrl?.let { url -> runCatching { value.logoResolver?.resolve(requireContext(), url) }.getOrNull() }
                logo.setImageDrawable(drawable)
                logo.visibility = if (drawable == null) View.GONE else View.VISIBLE
                avatar.visibility = if (drawable == null) View.VISIBLE else View.GONE
            }
            listOf(R.id.artemis_close to R.string.artemis_close, R.id.artemis_minimize to R.string.artemis_minimize).forEach { (id, text) ->
                header.findViewById<android.widget.ImageButton>(id).apply {
                    imageTintList = android.content.res.ColorStateList.valueOf(headerText); contentDescription = label(text)
                }
            }
            header.findViewById<View>(R.id.artemis_minimize).visibility =
                if (artemisUiHandle.config.features.showMinimizeButton) View.VISIBLE else View.GONE
        }
        val border = color(theme.border, requireContext().getColor(R.color.artemis_border))
        val widgetBackground = color(theme.background, requireContext().getColor(R.color.artemis_background))
        // Web parity: --compose-bg falls back to the widget background, not the surface color.
        val composeBackground = color(theme.composerBackground, widgetBackground)
        // The chat background fills the navigation bar area; pick icons that stay readable on it.
        activity?.takeIf { it is ArtemisChatActivity }?.window?.let { window ->
            WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightNavigationBars =
                androidx.core.graphics.ColorUtils.calculateLuminance(widgetBackground) > 0.5
        }
        defaultFooterView?.apply {
            // The composer shell sits on the widget background; only the pill carries the compose color.
            setBackgroundColor(widgetBackground)
            findViewById<View>(R.id.artemis_composer_divider).setBackgroundColor(border)
            (findViewById<View>(R.id.artemis_composer_bar).background.mutate() as? android.graphics.drawable.GradientDrawable)?.apply {
                setColor(composeBackground)
                setStroke(convertDpToPixels(1).coerceAtLeast(1), border)
                // Web: --composer-radius = borderRadius + 6.
                cornerRadius = (theme.bubbleRadiusDp + 6f) * resources.displayMetrics.density
            }
        }
        // A host footer receives the SDK input on its own, so it keeps a bordered field.
        (messageInputEditText.background?.mutate() as? android.graphics.drawable.GradientDrawable)?.apply {
            setColor(color(theme.surface, widgetBackground))
            setStroke(convertDpToPixels(1).coerceAtLeast(1), border)
        }
        messageInputEditText.setTextColor(color(theme.composerText ?: theme.text, requireContext().getColor(R.color.artemis_text)))
        messageInputEditText.setHintTextColor(color(theme.composerPlaceholder ?: theme.mutedText, requireContext().getColor(R.color.artemis_muted)))
        messageInputEditText.hint = value.branding.placeholderText ?: label(R.string.artemis_hint)
        // Web parity: --send-bg is the header background, with a readable foreground on it.
        sendMessageButton.backgroundTintList = android.content.res.ColorStateList.valueOf(headerBackground)
        sendMessageButton.imageTintList = android.content.res.ColorStateList.valueOf(
            if (androidx.core.graphics.ColorUtils.calculateLuminance(headerBackground) > .5) Color.BLACK else Color.WHITE)
        sendMessageButton.contentDescription = label(R.string.artemis_send)
        // Web parity: the attach button is transparent with the secondary text color.
        attachButton.imageTintList = android.content.res.ColorStateList.valueOf(color(theme.mutedText, requireContext().getColor(R.color.artemis_muted)))
        val welcome = value.branding.welcomeMessage?.trim()?.takeIf(String::isNotEmpty)
        root.findViewById<TextView>(R.id.artemis_empty_title).apply {
            text = welcome ?: label(R.string.artemis_empty_title)
            setTextColor(color(theme.text, requireContext().getColor(R.color.artemis_text)))
        }
        root.findViewById<TextView>(R.id.artemis_empty_body).apply {
            text = label(R.string.artemis_empty_body)
            visibility = if (welcome == null) View.VISIBLE else View.GONE
            setTextColor(color(theme.mutedText, requireContext().getColor(R.color.artemis_muted)))
        }
        typingIndicatorTextView.setTextColor(color(theme.mutedText, requireContext().getColor(R.color.artemis_muted)))
        retryConnectionButton.text = label(R.string.artemis_retry)
        retryConnectionButton.setTextColor(primary)
        errorView.setTextColor(color(theme.text, requireContext().getColor(R.color.artemis_text)))
        attachmentStrip.updatePresentation(primary, value.strings)
        chatMessageAdapter.updatePresentation(value)
        value.typography.applyTo(root)
        appliedPresentation = value
    }

    private fun updateSendState() {
        val state = artemisChatViewModel.state.value
        val hasAttachments = state.attachmentDrafts.isNotEmpty()
        sendMessageButton.isEnabled = messageInputEditText.isEnabled && !state.attachmentUploading && !state.attachmentUploadFailed &&
            (!hasAttachments || artemisChatViewModel.attachmentsEnabled) && !messageInputEditText.text.isNullOrBlank()
        // Web parity: the whole send button is at 50% opacity while disabled.
        sendMessageButton.alpha = if (sendMessageButton.isEnabled) 1f else .5f
    }

    private fun sendCurrentMessage() {
        if (!sendMessageButton.isEnabled) return
        val messageText = messageInputEditText.text?.toString().orEmpty()
        if (messageText.isBlank()) return
        scrollFollow.userSentMessage()
        if (artemisChatViewModel.sendComposedMessage(messageText)) messageInputEditText.text?.clear()
    }

    private fun closeChat(reason: String) {
        pendingMediaInvite?.takeIf { activeMediaEndpoint == null }?.let { invite ->
            artemisChatViewModel.respondToAgentMediaInvite(invite.toAgentMediaInvite(), accepted = false)
            pendingMediaInvite = null
        }
        activeMediaEndpoint?.let { endpoint ->
            artemisChatViewModel.terminateAgentMediaCall(endpoint, "user_ended")
        }
        artemisChatViewModel.closeSession(if (activeMediaEndpoint != null) "END_SESSION" else reason)
        dismissChat()
    }

    private fun showCloseAlert() {
        if (!isAdded || isRemoving || parentFragmentManager.isStateSaved || closePromptDialog?.isShowing == true) return
        closePromptDialog = AlertDialog.Builder(requireContext())
            .setMessage(label(R.string.artemis_close_or_minimize))
            .setCancelable(false)
            .setPositiveButton(label(R.string.artemis_minimize_action)) { _, _ ->
                wasMinimized = true
                artemisUiHandle.minimizeChat()
                dismissChat()
            }
            .setNegativeButton(label(R.string.artemis_close_action)) { _, _ -> closeChat("CLOSE") }
            .setNeutralButton(label(R.string.artemis_cancel)) { dialog, _ -> dialog.dismiss() }
            .create()
            .also { it.setOnDismissListener { closePromptDialog = null } }
        closePromptDialog?.show()
    }

    private fun openInternalDeepLink(message: ChatMessage, url: String, title: String) {
        if (wasMinimized || artemisUiHandle.isClosed()) return
        // Minimize (not close) so the session survives while the host app shows its own screen.
        wasMinimized = true
        artemisUiHandle.minimizeChat()
        dismissChat()
        artemisUiHandle.emit(ArtemisUiEvent.InternalDeepLink(url, title, message.serverMessageId ?: message.messageId))
    }

    private fun openHostNavigation(message: ChatMessage, url: String, title: String?, isInternal: Boolean) {
        if (wasMinimized || artemisUiHandle.isClosed()) return
        wasMinimized = true
        artemisUiHandle.minimizeChat()
        dismissChat()
        artemisUiHandle.emit(ArtemisUiEvent.NavigationRequested(
            url = url,
            messageId = message.serverMessageId ?: message.messageId,
            title = title,
            isInternal = isInternal,
        ))
    }

    private fun dismissChat() {
        if (activity is ArtemisChatActivity) (activity as ArtemisChatActivity).closeChat()
        else if (isAdded && !parentFragmentManager.isStateSaved) {
            parentFragmentManager.beginTransaction().remove(this).commit()
        }
    }

    override fun onDestroy() {
        if (::artemisUiHandle.isInitialized && !wasMinimized && activity?.isChangingConfigurations != true) {
            artemisChatViewModel.closeSession("VIEW_DESTROYED")
        }
        super.onDestroy()
    }

    private fun openAuthorization(messageId: String, rowId: String) {
        val request = artemisChatViewModel.beginAuthorization(messageId, rowId) ?: return
        runCatching {
            val launcher = artemisUiHandle.authorizationLauncher
            if (launcher != null) launcher.launch(request)
            else {
                artemisChatViewModel.trackAuthorizationBrowser(request)
                startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(request.authorizationUrl)).apply {
                    addCategory(android.content.Intent.CATEGORY_BROWSABLE)
                })
            }
        }.onFailure {
            artemisChatViewModel.completeAuthorization(request, com.artemis.uisdk.ArtemisAuthorizationResult.FAILED)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::artemisChatViewModel.isInitialized) artemisChatViewModel.authorizationBrowserReturned()
    }

    override fun onStop() {
        if (::artemisChatViewModel.isInitialized) artemisChatViewModel.authorizationBrowserDeparted()
        if (::artemisChatViewModel.isInitialized) artemisChatViewModel.sendPresence(false)
        if (::artemisChatViewModel.isInitialized) artemisChatViewModel.enteredBackground()
        super.onStop()
    }

    override fun onDestroyView() {
        artemisUiHandleListenerRegistration?.close()
        artemisUiHandleListenerRegistration = null
        incomingCallDialog?.dismiss()
        incomingCallDialog = null
        handledMediaInviteKeys.clear()
        displayedMediaInviteKey = null
        activeMediaEndpoint?.let { endpoint ->
            artemisChatViewModel.terminateAgentMediaCall(endpoint, "user_ended")
            ArtemisContactCenterCallActivity.finishActiveAsRemote()
        }
        pendingMediaInvite = null
        acceptedMediaCallId = null
        activeMediaEndpoint = null
        if (::chatMessagesRecyclerView.isInitialized) chatMessagesRecyclerView.adapter = null
        submittedMessages = null
        appliedPresentation = null
        super.onDestroyView()
    }

    private fun convertDpToPixels(densityIndependentPixels: Int) =
        (densityIndependentPixels * resources.displayMetrics.density).toInt()

    /**
     * Android 15+ draws apps edge-to-edge and ignores status/navigation bar colors. In the SDK's
     * own activity, the header grows by the status bar height so its color fills the bar, and the
     * chat root pads the navigation bar and keyboard so the chat background fills the bottom.
     * An embedded fragment leaves insets to its host activity.
     */
    private fun installSystemBarInsets(root: View) {
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, windowInsets ->
            val bars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val keyboard = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, 0, bars.right, maxOf(bars.bottom, keyboard.bottom))
            statusBarInsetTop = bars.top
            applyHeaderStatusBarInset()
            windowInsets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun applyHeaderStatusBarInset() {
        val header = customHeaderView ?: defaultHeaderView ?: return
        if (headerInsetTarget !== header) {
            headerInsetTarget = header
            headerBasePaddingTop = header.paddingTop
        }
        header.setPadding(header.paddingLeft, headerBasePaddingTop + statusBarInsetTop, header.paddingRight, header.paddingBottom)
    }

    private fun updateStatusBarColor(color: Int) {
        activity?.window?.let { window ->
            // In the SDK activity the bar stays transparent on every API level and the header,
            // padded by the status bar height, supplies the color. An embedded fragment keeps
            // coloring its host's bar (ignored by Android 15+ when the host is edge-to-edge).
            @Suppress("DEPRECATION")
            window.statusBarColor = if (activity is ArtemisChatActivity) Color.TRANSPARENT else color
            WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars =
                androidx.core.graphics.ColorUtils.calculateLuminance(color) > 0.5
        }
    }

    private fun color(colorValue: String?, fallbackColor: Int) =
        runCatching { Color.parseColor(colorValue) }.getOrDefault(fallbackColor)
}
