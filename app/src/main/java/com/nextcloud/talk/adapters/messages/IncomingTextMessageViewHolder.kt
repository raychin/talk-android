/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2021-2023 Marcel Hibbe <dev@mhibbe.de>
 * SPDX-FileCopyrightText: 2021 Andy Scherzinger <info@andy-scherzinger.de>
 * SPDX-FileCopyrightText: 2021 Tim Krüger <t@timkrueger.me>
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
import androidx.core.text.toSpanned
import autodagger.AutoInjector
import coil.load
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
import com.nextcloud.talk.data.user.model.User
import com.nextcloud.talk.databinding.ItemCustomIncomingTextMessageBinding
import com.nextcloud.talk.extensions.configureQuotedMessageImageSize
import com.nextcloud.talk.extensions.loadMessageImage
import com.nextcloud.talk.models.json.chat.ChatUtils
import com.nextcloud.talk.ui.theme.ViewThemeUtils
import com.nextcloud.talk.utils.ApiUtils
import com.nextcloud.talk.utils.CapabilitiesUtil.hasSpreedFeatureCapability
import com.nextcloud.talk.utils.ChatMessageUtils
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
import com.nextcloud.talk.utils.preferences.AppPreferences
import com.stfalcon.chatkit.messages.MessageHolders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date
import javax.inject.Inject

@AutoInjector(NextcloudTalkApplication::class)
class IncomingTextMessageViewHolder(itemView: View, payload: Any) :
    MessageHolders.IncomingTextMessageViewHolder<ChatMessage>(itemView, payload) {

    private val binding: ItemCustomIncomingTextMessageBinding = ItemCustomIncomingTextMessageBinding.bind(itemView)

    @Inject
    lateinit var context: Context

    @Inject
    lateinit var viewThemeUtils: ViewThemeUtils

    @Inject
    lateinit var messageUtils: MessageUtils

    @Inject
    lateinit var appPreferences: AppPreferences

    @Inject
    lateinit var dateUtils: DateUtils

    @Inject
    lateinit var currentUserProvider: CurrentUserProviderOld

    lateinit var commonMessageInterface: CommonMessageInterface

    @Inject
    lateinit var chatRepository: ChatMessageRepository

    private var job: Job? = null

    override fun onBind(message: ChatMessage) {
        super.onBind(message)
        sharedApplication!!.componentApplication.inject(this)
        setAvatarAndAuthorOnMessageItem(message)
        colorizeMessageBubble(message)
        itemView.isSelected = false
        val user = currentUserProvider.currentUser.blockingGet()
        val hasCheckboxes = processCheckboxes(
            message,
            user
        )
        processMessage(message, hasCheckboxes)
    }

    @SuppressLint("ClickableViewAccessibility")
    @Suppress("LongMethod")
    /**
     * CheckBox逻辑处理
     * TODO RAY 抽象到MessageHolders，公用
     */
    private fun initMessageCheckbox(message: ChatMessage) {
        val chatActivity = commonMessageInterface as ChatActivity
        val adapter = chatActivity.adapter
        if (adapter is TalkMessagesListAdapter<*>) {
            val isInSelectionMode = adapter.isSelectionMode
            // val isSelected = adapter.isMessageSelected(message.id.toString())

            // 根据选择模式显示或隐藏复选框
            binding.messageCheckbox.visibility = if (isInSelectionMode) {
                View.VISIBLE
            } else {
                View.GONE
            }

            binding.root.setOnClickListener {
                if (!isInSelectionMode) {
                    return@setOnClickListener
                }
                commonMessageInterface.onSelectMessage(message)

                // 获取消息ID并检查选中状态，然后设置checkbox为相应状态
                val messageId = message.jsonMessageId.toString()
                val isSelected = adapter.isMessageSelected(messageId)
                binding.messageCheckbox.isChecked = isSelected

                // 根据选择状态调整透明度
                val alpha = if (isSelected) 0.6f else 1.0f
                itemView.setAlpha(alpha)
            }
        }
    }
    private fun processMessage(message: ChatMessage, hasCheckboxes: Boolean) {

        // 消息多选功能
        MessageCheckboxHelper.initMessageCheckbox(
            messageCheckbox = binding.messageCheckbox,
            rootView = itemView,
            message = message,
            commonMessageInterface = commonMessageInterface
        )

        var textSize = context.resources!!.getDimension(R.dimen.chat_text_size)
        if (!hasCheckboxes) {
            binding.messageText.visibility = View.VISIBLE
            binding.checkboxContainer.visibility = View.GONE
            var processedMessageText = messageUtils.enrichChatMessageText(
                binding.messageText.context,
                message,
                true,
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
                Log.e("Ray", "message in json ${message.message}")
                processedMessageText = message.parseAndDisplayMultiMessage().toSpanned()
                addClickToNavigateToMultiMessageDetail(processedMessageText, message, message.multiMessage())
            }

            // 原始逻辑：处理普通消息
            processedMessageText = messageUtils.processMessageParameters(
                binding.messageText.context,
                viewThemeUtils,
                processedMessageText,
                message,
                itemView
            )
            Log.e("Ray", "inComing || $processedMessageText")

            val messageParameters = message.messageParameters
            if (
                (messageParameters == null || messageParameters.size <= 0) &&
                TextMatchers.isMessageWithSingleEmoticonOnly(message.text)
            ) {
                textSize = (textSize * TEXT_SIZE_MULTIPLIER).toFloat()
                itemView.isSelected = true
                binding.messageAuthor.visibility = View.GONE
            }
            binding.messageText.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize)
            binding.messageText.text = processedMessageText
            // just for debugging:
            // binding.messageText.text =
            //     SpannableStringBuilder(processedMessageText).append(" (" + message.jsonMessageId + ")")
        } else {
            binding.checkboxContainer.visibility = View.VISIBLE
            binding.messageText.visibility = View.GONE
        }

        if (message.lastEditTimestamp != 0L && !message.isDeleted) {
            binding.messageEditIndicator.visibility = View.VISIBLE
            binding.messageTime.text = dateUtils.getLocalTimeStringFromTimestamp(message.lastEditTimestamp!!)
        } else {
            binding.messageEditIndicator.visibility = View.GONE
            binding.messageTime.text = dateUtils.getLocalTimeStringFromTimestamp(message.timestamp)
        }
        viewThemeUtils.platform.colorTextView(binding.messageTime, ColorRole.ON_SURFACE_VARIANT)

        // parent message handling
        val chatActivity = commonMessageInterface as ChatActivity
        binding.messageQuote.quotedChatMessageView.visibility =
            if (!message.isDeleted &&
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

        itemView.setTag(R.string.replyable_message_view_tag, message.replyable)

        Thread().showThreadPreview(
            chatActivity,
            message,
            threadBinding = binding.threadTitleWrapper,
            reactionsBinding = binding.reactions,
            openThread = { openThread(message) }
        )

        Reaction().showReactions(
            message,
            ::clickOnReaction,
            ::longClickOnReaction,
            binding.reactions,
            binding.messageText.context,
            false,
            viewThemeUtils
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
        checkBoxContainer.removeAllViews()

        val isEditable = hasSpreedFeatureCapability(
            user.capabilities?.spreedCapability!!,
            SpreedFeatures.EDIT_MESSAGES
        ) &&
            !chatMessage.createdAt.before(Date(System.currentTimeMillis() - AGE_THRESHOLD_FOR_EDIT_MESSAGE))

        val checkboxList = mutableListOf<CheckBox>()
        val spaceInPx = getBottomPaddingPx()
        var hasCheckbox = false

        message.lines().forEach { line ->
            if (addCheckboxOrTextView(
                    line.trimEnd(),
                    chatMessage,
                    user,
                    isEditable,
                    checkBoxContainer,
                    checkboxList,
                    spaceInPx,
                    chatActivity
                )
            ) {
                hasCheckbox = true
            }
        }
        return hasCheckbox
    }

    fun getBottomPaddingPx(): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            PADDING_FOUR.toFloat(),
            context.resources.displayMetrics
        ).toInt()

    @Suppress("LongParameterList")
    private fun addCheckboxOrTextView(
        line: String,
        chatMessage: ChatMessage,
        user: User,
        isEditable: Boolean,
        container: ViewGroup,
        checkboxList: MutableList<CheckBox>,
        spaceInPx: Int,
        chatActivity: ChatActivity
    ): Boolean {
        val match = matchCheckbox(line)
        return if (match != null) {
            val isChecked = match.groupValues[CHECKED_GROUP_INDEX].equals("X", true)
            val taskText = match.groupValues[TASK_TEXT_GROUP_INDEX].trim()
            val checkBox = addCheckboxLine(
                context = chatActivity,
                container = container,
                chatMessage = chatMessage,
                taskText = taskText,
                isChecked = isChecked,
                isEnabled = (
                    chatMessage.actorType == "bots" ||
                        chatActivity.userAllowedByPrivilages(chatMessage)
                    ) &&
                    isEditable,
                isIncomingMessage = true,
                messageUtils = messageUtils,
                viewThemeUtils = viewThemeUtils,
                linkColorRes = R.color.no_emphasis_text,
                paddingPx = spaceInPx
            ) { _, _ ->
                updateCheckboxStates(chatMessage, user, checkboxList)
            }
            checkboxList.add(checkBox)
            true
        } else if (line.isNotBlank()) {
            addPlainTextLine(
                context = container.context,
                container = container,
                chatMessage = chatMessage,
                text = line,
                isIncomingMessage = true,
                messageUtils = messageUtils,
                viewThemeUtils = viewThemeUtils,
                linkColorRes = R.color.no_emphasis_text,
                paddingPx = spaceInPx
            )
            false
        } else {
            false
        }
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

    private fun longClickOnReaction(chatMessage: ChatMessage) {
        commonMessageInterface.onLongClickReactions(chatMessage)
    }

    private fun clickOnReaction(chatMessage: ChatMessage, emoji: String) {
        commonMessageInterface.onClickReaction(chatMessage, emoji)
    }

    private fun openThread(chatMessage: ChatMessage) {
        commonMessageInterface.openThread(chatMessage)
    }

    private fun setAvatarAndAuthorOnMessageItem(message: ChatMessage) {
        val actorName = message.actorDisplayName
        if (!actorName.isNullOrBlank()) {
            binding.messageAuthor.visibility = View.VISIBLE
            binding.messageAuthor.text = actorName
            binding.messageUserAvatar.setOnClickListener {
                (payload as? MessagePayload)?.profileBottomSheet?.showFor(message, itemView.context)
            }
        } else {
            binding.messageAuthor.setText(R.string.nc_nick_guest)
        }

        if (!message.isGrouped && !message.isOneToOneConversation && !message.isFormerOneToOneConversation) {
            ChatMessageUtils().setAvatarOnMessage(binding.messageUserAvatar, message, viewThemeUtils)
        } else {
            if (message.isOneToOneConversation || message.isFormerOneToOneConversation) {
                binding.messageUserAvatar.visibility = View.GONE
            } else {
                binding.messageUserAvatar.visibility = View.INVISIBLE
            }
            binding.messageAuthor.visibility = View.GONE
        }
    }

    private fun colorizeMessageBubble(message: ChatMessage) {
        viewThemeUtils.talk.themeIncomingMessageBubble(bubble, message.isGrouped, message.isDeleted)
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
                    binding.messageQuote.quotedMessageAuthor.text =
                        if (parentChatMessage.actorDisplayName.isNullOrEmpty()) {
                            context.getText(R.string.nc_nick_guest)
                        } else {
                            parentChatMessage.actorDisplayName
                        }

                    binding.messageQuote.quotedMessage.text = messageUtils
                        .enrichChatReplyMessageText(
                            binding.messageQuote.quotedMessage.context,
                            parentChatMessage,
                            true,
                            viewThemeUtils
                        )

                    viewThemeUtils.talk.themeParentMessage(
                        parentChatMessage,
                        message,
                        binding.messageQuote.quotedChatMessageView,
                        R.color.high_emphasis_text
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

    fun assignCommonMessageInterface(commonMessageInterface: CommonMessageInterface) {
        this.commonMessageInterface = commonMessageInterface
    }

    override fun viewDetached() {
        super.viewDetached()
        job?.cancel()
    }

    companion object {
        const val TEXT_SIZE_MULTIPLIER = 2.5
        private val TAG = IncomingTextMessageViewHolder::class.java.simpleName
        private const val AGE_THRESHOLD_FOR_EDIT_MESSAGE: Long = 86400000
        private const val CHECKED_GROUP_INDEX = 1
        private const val TASK_TEXT_GROUP_INDEX = 2
        private const val PADDING_FOUR = 4
    }
}
