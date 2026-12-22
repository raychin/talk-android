/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2024 Christian Reiner <foss@christian-reiner.info>
 * SPDX-FileCopyrightText: 2021 Andy Scherzinger <info@andy-scherzinger.de>
 * SPDX-FileCopyrightText: 2021 Marcel Hibbe <dev@mhibbe.de>
 * SPDX-FileCopyrightText: 2017-2018 Mario Danic <mario@lovelyhq.com>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.adapters.messages

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.util.Log
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.text.toSpanned
import androidx.lifecycle.lifecycleScope
import autodagger.AutoInjector
import com.google.android.flexbox.FlexboxLayout
import com.google.android.material.snackbar.Snackbar
import com.nextcloud.android.common.ui.theme.utils.ColorRole
import com.nextcloud.talk.R
import com.nextcloud.talk.adapters.messages.clps.MessageCheckboxHelper
import com.nextcloud.talk.application.NextcloudTalkApplication
import com.nextcloud.talk.application.NextcloudTalkApplication.Companion.sharedApplication
import com.nextcloud.talk.chat.ChatActivity
import com.nextcloud.talk.chat.clps.MultiMessageDetailActivity
import com.nextcloud.talk.chat.clps.MultiMessageDetailActivity.Companion.KEY_FORWARDED_BY_ID
import com.nextcloud.talk.chat.clps.MultiMessageDetailActivity.Companion.KEY_FORWARDED_BY_TYPE
import com.nextcloud.talk.chat.clps.MultiMessageDetailActivity.Companion.KEY_MESSAGE_COUNT
import com.nextcloud.talk.chat.clps.MultiMessageDetailActivity.Companion.KEY_MESSAGE_ID
import com.nextcloud.talk.chat.clps.MultiMessageDetailActivity.Companion.KEY_MULTI_MESSAGE_JSON
import com.nextcloud.talk.chat.clps.MultiMessageDetailActivity.Companion.KEY_ROOM_TOKEN
import com.nextcloud.talk.chat.clps.MultiMessageDetailActivity.Companion.KEY_TITLE
import com.nextcloud.talk.chat.data.ChatMessageRepository
import com.nextcloud.talk.chat.data.model.ChatMessage
import com.nextcloud.talk.chat.data.model.clps.MultiMessage
import com.nextcloud.talk.chat.data.model.clps.isMultiMessage
import com.nextcloud.talk.chat.data.model.clps.multiMessage
import com.nextcloud.talk.chat.data.model.clps.parseAndDisplayMultiMessage
import com.nextcloud.talk.data.database.model.SendStatus
import com.nextcloud.talk.data.network.NetworkMonitor
import com.nextcloud.talk.data.user.model.User
import com.nextcloud.talk.databinding.ItemCustomOutcomingTextMessageBinding
import com.nextcloud.talk.extensions.configureQuotedMessageImageSize
import com.nextcloud.talk.extensions.loadMessageImage
import com.nextcloud.talk.models.json.chat.ChatUtils
import com.nextcloud.talk.models.json.chat.ReadStatus
import com.nextcloud.talk.models.json.conversations.ConversationEnums
import com.nextcloud.talk.ui.theme.ViewThemeUtils
import com.nextcloud.talk.utils.ApiUtils
import com.nextcloud.talk.utils.CapabilitiesUtil.hasSpreedFeatureCapability
import com.nextcloud.talk.utils.DateUtils
import com.nextcloud.talk.utils.SpreedFeatures
import com.nextcloud.talk.utils.TextMatchers
import com.nextcloud.talk.utils.database.user.CurrentUserProviderOld
import com.nextcloud.talk.utils.message.MessageCheckboxUtils.addCheckboxLine
import com.nextcloud.talk.utils.message.MessageCheckboxUtils.addPlainTextLine
import com.nextcloud.talk.utils.message.MessageCheckboxUtils.matchCheckbox
import com.nextcloud.talk.utils.message.MessageCheckboxUtils.updateMessageWithCheckboxStates
import com.nextcloud.talk.utils.bundle.BundleKeys
import com.nextcloud.talk.utils.message.MessageUtils
import com.stfalcon.chatkit.messages.MessageHolders.OutcomingTextMessageViewHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date
import javax.inject.Inject

@AutoInjector(NextcloudTalkApplication::class)
class OutcomingTextMessageViewHolder(itemView: View) :
    OutcomingTextMessageViewHolder<ChatMessage>(itemView),
    AdjustableMessageHolderInterface {

    override val binding: ItemCustomOutcomingTextMessageBinding = ItemCustomOutcomingTextMessageBinding.bind(itemView)
    private val realView: View = itemView

    @Inject
    lateinit var context: Context

    @Inject
    lateinit var viewThemeUtils: ViewThemeUtils

    @Inject
    lateinit var messageUtils: MessageUtils

    @Inject
    lateinit var dateUtils: DateUtils

    @Inject
    lateinit var networkMonitor: NetworkMonitor

    lateinit var commonMessageInterface: CommonMessageInterface

    @Inject
    lateinit var chatRepository: ChatMessageRepository

    @Inject
    lateinit var currentUserProvider: CurrentUserProviderOld

    private var job: Job? = null

    @Suppress("Detekt.LongMethod")
    override fun onBind(message: ChatMessage) {
        super.onBind(message)
        sharedApplication!!.componentApplication.inject(this)
        val user = currentUserProvider.currentUser.blockingGet()
        val hasCheckboxes = processCheckboxes(
            message,
            user
        )
        processMessage(message, hasCheckboxes)
    }

    @SuppressLint("ClickableViewAccessibility")
    @Suppress("Detekt.LongMethod")
    private fun processMessage(message: ChatMessage, hasCheckboxes: Boolean) {

        // 消息多选功能
        MessageCheckboxHelper.initMessageCheckbox(
            messageCheckbox = binding.messageCheckbox,
            rootView = itemView,
            message = message,
            commonMessageInterface = commonMessageInterface
        )

        var isBubbled = true
        val layoutParams = binding.messageTime.layoutParams as FlexboxLayout.LayoutParams
        var textSize = context.resources.getDimension(R.dimen.chat_text_size)
        if (!hasCheckboxes) {
            realView.isSelected = false
            layoutParams.isWrapBefore = false

            binding.messageText.visibility = View.VISIBLE
            binding.checkboxContainer.visibility = View.GONE

            var processedMessageText = messageUtils.enrichChatMessageText(
                binding.messageText.context,
                message,
                false,
                viewThemeUtils
            )

            val spansFromString: Array<Any> = processedMessageText!!.getSpans(
                0,
                processedMessageText.length,
                Any::class.java
            )

            if (spansFromString.isNotEmpty()) {
                binding.bubble.layoutParams.apply {
                    width = FlexboxLayout.LayoutParams.MATCH_PARENT
                }
                binding.messageText.layoutParams.apply {
                    width = FlexboxLayout.LayoutParams.MATCH_PARENT
                }
            } else {
                binding.bubble.layoutParams.apply {
                    width = FlexboxLayout.LayoutParams.WRAP_CONTENT
                }
                binding.messageText.layoutParams.apply {
                    width = FlexboxLayout.LayoutParams.WRAP_CONTENT
                }
            }

            /**
             * 判断 message.message 是否可以转为 MultiMessage 消息
             * 如果 message.message 是 JSON 格式且包含 title 和 message 数组字段，则尝试解析为 MultiMessage
             */
            Log.e("Ray", "1111------messageType ${message.getCalculateMessageType()}")
            if (message.isMultiMessage()) {
                Log.e("Ray", "message out json ${message.message}")
                processedMessageText = message.parseAndDisplayMultiMessage().toSpanned()
                addClickToNavigateToMultiMessageDetail(processedMessageText, message, message.multiMessage())
            }

            processedMessageText = messageUtils.processMessageParameters(
                binding.messageText.context,
                viewThemeUtils,
                processedMessageText,
                message,
                itemView
            )
            Log.e("Ray", "outComing || $processedMessageText")

            if (
                (message.messageParameters == null || message.messageParameters!!.size <= 0) &&
                TextMatchers.isMessageWithSingleEmoticonOnly(message.text)
            ) {
                textSize = (textSize * TEXT_SIZE_MULTIPLIER).toFloat()
                layoutParams.isWrapBefore = true
                realView.isSelected = true
                isBubbled = false
            }

            binding.messageTime.layoutParams = layoutParams
            viewThemeUtils.platform.colorTextView(binding.messageText, ColorRole.ON_SURFACE_VARIANT)
            binding.messageText.text = processedMessageText
            // just for debugging:
            // binding.messageText.text =
            //     SpannableStringBuilder(processedMessageText).append(" (" + message.jsonMessageId + ")")
        } else {
            binding.messageText.visibility = View.GONE
            binding.checkboxContainer.visibility = View.VISIBLE
        }
        binding.messageText.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize)
        if (message.lastEditTimestamp != 0L && !message.isDeleted) {
            binding.messageEditIndicator.visibility = View.VISIBLE
            binding.messageTime.text = dateUtils.getLocalTimeStringFromTimestamp(message.lastEditTimestamp!!)
        } else {
            binding.messageEditIndicator.visibility = View.GONE
            binding.messageTime.text = dateUtils.getLocalTimeStringFromTimestamp(message.timestamp)
        }
        viewThemeUtils.platform.colorTextView(binding.messageTime, ColorRole.ON_SURFACE_VARIANT)
        setBubbleOnChatMessage(message)

        // parent message handling
        val chatActivity = commonMessageInterface as? ChatActivity
        binding.messageQuote.quotedChatMessageView.visibility =
            if (chatActivity != null &&
                !message.isDeleted &&
                message.parentMessageId != null &&
                message.parentMessageId != chatActivity.conversationThreadId
            ) {
                processParentMessage(message)
                View.VISIBLE
            } else {
                View.GONE
            }

        binding.messageQuote.quotedChatMessageView.isLongClickable = true
        val quotedChatMessageViewGestureDetector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onLongPress(e: MotionEvent) {
                    commonMessageInterface.onOpenMessageActionsDialog(message)
                }
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    commonMessageInterface.onOpenMessageActionsDialog(message)
                    return true
                }
            }
        )
        binding.messageQuote.quotedChatMessageView.setOnTouchListener { _, event ->
            quotedChatMessageViewGestureDetector.onTouchEvent(event)
            false
        }

        binding.checkMark.visibility = View.INVISIBLE
        binding.sendingProgress.visibility = View.GONE

        if (message.sendStatus == SendStatus.FAILED) {
            updateStatus(R.drawable.baseline_error_outline_24, context.resources?.getString(R.string.nc_message_failed))
        } else if (message.isTemporary) {
            updateStatus(R.drawable.baseline_schedule_24, context.resources?.getString(R.string.nc_message_sending))
        } else if (message.readStatus == ReadStatus.READ) {
            // fix: 设置已读图标颜色为绿色 modify by ray on 2026/06/04
            updateStatus(R.drawable.ic_check_all, context.resources?.getString(R.string
                .nc_message_read), ContextCompat.getColor(chatActivity!!.context, R.color.green_read))
        } else if (message.readStatus == ReadStatus.SENT) {
            updateStatus(R.drawable.ic_check, context.resources?.getString(R.string.nc_message_sent))
        }

        chatActivity?.lifecycleScope?.launch {
            if (message.isTemporary && !networkMonitor.isOnline.value) {
                updateStatus(
                    R.drawable.ic_signal_wifi_off_white_24dp,
                    context.resources?.getString(R.string.nc_message_offline)
                )
            }
        }

        itemView.setTag(R.string.replyable_message_view_tag, message.replyable)

        if (chatActivity != null) {
            Thread().showThreadPreview(
                chatActivity,
                message,
                threadBinding = binding.threadTitleWrapper,
                reactionsBinding = binding.reactions,
                openThread = { openThread(message) }
            )
        }

        Reaction().showReactions(
            message,
            ::clickOnReaction,
            ::longClickOnReaction,
            binding.reactions,
            context,
            true,
            viewThemeUtils,
            isBubbled
        )
    }

    // ... existing code ...

    /**
     * 为 MultiMessage 文本添加点击事件，跳转到消息详情页面
     *
     * @param text 已处理的文本
     * @param chatMessage 当前聊天消息
     * @param multiMessage 解析后的多消息对象
     * @return 带点击事件的文本
     */
    private fun addClickToNavigateToMultiMessageDetail(
        text: CharSequence,
        chatMessage: ChatMessage,
        multiMessage: MultiMessage
    ): CharSequence {
        // 将整个消息项设置为可点击，跳转到消息列表查看完整内容
        binding.messageText.setOnClickListener {
            navigateToMultiMessageDetail(chatMessage, multiMessage)
        }

        return text
    }

    /**
     * 跳转到 MultiMessage 详情页面，显示完整的消息列表
     *
     * @param chatMessage 当前聊天消息
     * @param multiMessage 多消息对象
     */
    private fun navigateToMultiMessageDetail(chatMessage: ChatMessage, multiMessage: MultiMessage) {
        try {
            val chatActivity = commonMessageInterface as? ChatActivity
            if (chatActivity == null) {
                Log.w(TAG, "commonMessageInterface is not a ChatActivity, cannot navigate")
                return
            }

            // MultiMessageDetailActivity 来显示完整的消息列表
            val intent = Intent(binding.messageText.context, MultiMessageDetailActivity::class.java).apply {
                putExtra(KEY_ROOM_TOKEN, chatActivity.roomToken)
                putExtra(KEY_MESSAGE_ID, chatMessage.jsonMessageId)
                // putParcelableArrayListExtra(KEY_MULTI_MESSAGE_JSON, multiMessage.message as ArrayList<out Parcelable?>?)
                putExtra(KEY_MULTI_MESSAGE_JSON, chatMessage.message)
                putExtra(KEY_TITLE, multiMessage.title ?: "")
                putExtra(KEY_MESSAGE_COUNT, multiMessage.message?.size ?: 0)
                // 转发者信息，用于附件 DAV URL 拼接
                putExtra(KEY_FORWARDED_BY_ID, chatMessage.actorId)
                putExtra(KEY_FORWARDED_BY_TYPE, chatMessage.actorType)
                putExtra(BundleKeys.KEY_CHAT_API_VERSION, chatActivity.chatApiVersion)
            }

            binding.messageText.context.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Error navigating to MultiMessage detail", e)
            Snackbar.make(
                binding.root,
                R.string.nc_common_error_sorry,
                Snackbar.LENGTH_LONG
            ).show()
        }
    }

    // ... existing code ...

    private fun processCheckboxes(chatMessage: ChatMessage, user: User): Boolean {
        val chatActivity = commonMessageInterface as ChatActivity
        val message = chatMessage.message ?: return false
        val checkBoxContainer = binding.checkboxContainer

        val isOlderThanTwentyFourHours = chatMessage
            .createdAt
            .before(
                Date(System.currentTimeMillis() - AGE_THRESHOLD_FOR_EDIT_MESSAGE)
            )
        val messageIsEditable = hasSpreedFeatureCapability(
            user.capabilities?.spreedCapability!!,
            SpreedFeatures.EDIT_MESSAGES
        ) &&
            !isOlderThanTwentyFourHours

        val isNoLimitOnNoteToSelf = hasSpreedFeatureCapability(
            user.capabilities?.spreedCapability!!,
            SpreedFeatures.EDIT_MESSAGES_NOTE_TO_SELF
        ) &&
            chatActivity.currentConversation?.type == ConversationEnums.ConversationType.NOTE_TO_SELF

        checkBoxContainer.removeAllViews()
        return renderCheckboxLines(
            chatMessage,
            user,
            message,
            messageIsEditable || isNoLimitOnNoteToSelf,
            checkBoxContainer
        )
    }

    private fun renderCheckboxLines(
        chatMessage: ChatMessage,
        user: User,
        message: String,
        editable: Boolean,
        checkBoxContainer: ViewGroup
    ): Boolean {
        val checkboxList = mutableListOf<CheckBox>()
        val chatActivity = commonMessageInterface as ChatActivity
        var hasCheckbox = false
        val marginPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            PADDING_FOUR_FLOAT,
            context.resources.displayMetrics
        ).toInt()

        message.lines().forEach { line ->
            val trimmed = line.trimEnd()
            val match = matchCheckbox(trimmed)
            if (match != null) {
                hasCheckbox = true
                val isChecked = match.groupValues[CHECKED_GROUP_INDEX].equals("X", true)
                val taskText = match.groupValues[TASK_TEXT_GROUP_INDEX].trim()
                val checkBox = addCheckboxLine(
                    context = chatActivity,
                    container = checkBoxContainer,
                    chatMessage = chatMessage,
                    taskText = taskText,
                    isChecked = isChecked,
                    isEnabled = editable,
                    isIncomingMessage = false,
                    messageUtils = messageUtils,
                    viewThemeUtils = viewThemeUtils,
                    linkColorRes = R.color.no_emphasis_text,
                    paddingPx = marginPx
                ) { _, _ ->
                    updateCheckboxStates(chatMessage, user, checkboxList)
                }
                checkboxList.add(checkBox)
            } else if (trimmed.isNotBlank()) {
                addPlainTextLine(
                    context = checkBoxContainer.context,
                    container = checkBoxContainer,
                    chatMessage = chatMessage,
                    text = trimmed,
                    isIncomingMessage = false,
                    messageUtils = messageUtils,
                    viewThemeUtils = viewThemeUtils,
                    linkColorRes = R.color.no_emphasis_text,
                    paddingPx = marginPx
                )
            }
        }
        return hasCheckbox
    }

    private fun updateCheckboxStates(chatMessage: ChatMessage, user: User, checkboxes: List<CheckBox>) {
        job = CoroutineScope(Dispatchers.Main).launch {
            withContext(Dispatchers.IO) {
                val apiVersion: Int = ApiUtils.getChatApiVersion(
                    user.capabilities?.spreedCapability!!,
                    intArrayOf(1)
                )
                val updatedMessage = updateMessageWithCheckboxStates(chatMessage.message!!, checkboxes)
                val messageParameters = chatMessage.messageParameters
                val messageToSend = if (!messageParameters.isNullOrEmpty()) {
                    val parsedMessage = ChatUtils.getParsedMessage(updatedMessage, messageParameters) ?: updatedMessage
                    messageUtils.processEditMessageParameters(
                        messageParameters,
                        chatMessage,
                        parsedMessage
                    ).toString()
                } else {
                    updatedMessage
                }

                chatRepository.editChatMessage(
                    user.getCredentials(),
                    ApiUtils.getUrlForChatMessage(apiVersion, user.baseUrl!!, chatMessage.token!!, chatMessage.id),
                    messageToSend
                ).collect { result ->
                    withContext(Dispatchers.Main) {
                        if (result.isSuccess) {
                            val editedMessage = result.getOrNull()?.ocs?.data!!.parentMessage!!
                            Log.d(TAG, "EditedMessage: $editedMessage")
                            binding.messageEditIndicator.apply {
                                visibility = View.VISIBLE
                            }
                            binding.messageTime.text =
                                dateUtils.getLocalTimeStringFromTimestamp(editedMessage.lastEditTimestamp!!)
                        } else {
                            Snackbar.make(binding.root, R.string.nc_common_error_sorry, Snackbar.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
    }

    private fun updateStatus(readStatusDrawableInt: Int, description: String?) {
        binding.sendingProgress.visibility = View.GONE
        binding.checkMark.visibility = View.VISIBLE
        readStatusDrawableInt.let { drawableInt ->
            ResourcesCompat.getDrawable(context.resources, drawableInt, null)?.let {
                binding.checkMark.setImageDrawable(it)
                viewThemeUtils.talk.themeMessageCheckMark(binding.checkMark)
            }
        }
        binding.checkMark.contentDescription = description
    }

    /**
     * fix: 设置已读图标颜色为绿色 add by ray on 2026/06/04
     */
    private fun updateStatus(readStatusDrawableInt: Int, description: String?, color: Int) {
        binding.sendingProgress.visibility = View.GONE
        binding.checkMark.visibility = View.VISIBLE
        readStatusDrawableInt.let { drawableInt ->
            ResourcesCompat.getDrawable(context.resources, drawableInt, null)?.let {
                binding.checkMark.setImageDrawable(it)
                viewThemeUtils.talk.themeMessageCheckMark(binding.checkMark, color)
            }
        }
        binding.checkMark.contentDescription = description
    }

    private fun longClickOnReaction(chatMessage: ChatMessage) {
        commonMessageInterface.onLongClickReactions(chatMessage)
    }

    private fun clickOnReaction(chatMessage: ChatMessage, emoji: String) {
        commonMessageInterface.onClickReaction(chatMessage, emoji)
    }

    private fun openThread(chatMessage: ChatMessage) {
        commonMessageInterface.openThread(chatMessage)
    }

    @Suppress("Detekt.TooGenericExceptionCaught")
    private fun processParentMessage(message: ChatMessage) {
        if (message.parentMessageId != null && !message.isDeleted) {
            CoroutineScope(Dispatchers.Main).launch {
                try {
                    val chatActivity = commonMessageInterface as ChatActivity
                    val urlForChatting = ApiUtils.getUrlForChat(
                        chatActivity.chatApiVersion,
                        chatActivity.conversationUser?.baseUrl,
                        chatActivity.roomToken
                    )

                    val parentChatMessage = withContext(Dispatchers.IO) {
                        chatActivity.chatViewModel.getMessageById(
                            urlForChatting,
                            chatActivity.currentConversation!!,
                            message.parentMessageId!!
                        ).first()
                    }

                    parentChatMessage.activeUser = message.activeUser

                    Log.e("Ray", "parentChatMessage = ${parentChatMessage.toString()}")
                    // 修复引用消息显示问题
                    message.parentMessage = parentChatMessage

                    parentChatMessage.imageUrl?.let {
                        binding.messageQuote.quotedMessageImage.visibility = View.VISIBLE
                        binding.messageQuote.quotedMessageImage.configureQuotedMessageImageSize(context)
                        binding.messageQuote.quotedMessageImage.loadMessageImage(
                            parentChatMessage,
                            it,
                            message.activeUser
                        ) {
                            addHeader(
                                "Authorization",
                                ApiUtils.getCredentials(message.activeUser!!.username, message.activeUser!!.token)!!
                            )
                        }
                    } ?: run {
                        binding.messageQuote.quotedMessageImage.visibility = View.GONE
                    }
                    binding.messageQuote.quotedMessageAuthor.text = parentChatMessage.actorDisplayName
                        ?: context.getText(R.string.nc_nick_guest)
                    binding.messageQuote.quotedMessage.text = messageUtils
                        .enrichChatReplyMessageText(
                            binding.messageQuote.quotedMessage.context,
                            parentChatMessage,
                            false,
                            viewThemeUtils
                        )

                    viewThemeUtils.talk.colorOutgoingQuoteText(binding.messageQuote.quotedMessage)
                    viewThemeUtils.talk.colorOutgoingQuoteAuthorText(binding.messageQuote.quotedMessageAuthor)
                    viewThemeUtils.talk.themeParentMessage(
                        parentChatMessage,
                        message,
                        binding.messageQuote.quotedChatMessageView
                    )

                    binding.messageQuote.quotedChatMessageView.setOnClickListener {
                        chatActivity.jumpToQuotedMessage(parentChatMessage)
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "Error when processing parent message in view holder", e)
                }
            }
        }
    }

    private fun setBubbleOnChatMessage(message: ChatMessage) {
        viewThemeUtils.talk.themeOutgoingMessageBubble(bubble, message.isGrouped, message.isDeleted)
    }

    fun assignCommonMessageInterface(commonMessageInterface: CommonMessageInterface) {
        this.commonMessageInterface = commonMessageInterface
    }

    override fun viewDetached() {
        super.viewDetached()
        job?.cancel()
    }

    companion object {
        const val TEXT_SIZE_MULTIPLIER = 2.5
        private val TAG = OutcomingTextMessageViewHolder::class.java.simpleName
        private const val AGE_THRESHOLD_FOR_EDIT_MESSAGE: Long = 86400000
        private const val CHECKED_GROUP_INDEX = 1
        private const val TASK_TEXT_GROUP_INDEX = 2
        private const val PADDING_FOUR_FLOAT = 4f
    }
}
