/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2026 Your Name <your@email.com>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.nextcloud.talk.chat.clps

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import autodagger.AutoInjector
import com.google.gson.Gson
import com.nextcloud.talk.R
import com.nextcloud.talk.activities.BaseActivity
import com.nextcloud.talk.adapters.items.clps.MessageMultiItem
import com.nextcloud.talk.api.NcApi
import com.nextcloud.talk.application.NextcloudTalkApplication
import com.nextcloud.talk.application.NextcloudTalkApplication.Companion.sharedApplication
import com.nextcloud.talk.chat.data.model.clps.MultiMessage
import com.nextcloud.talk.chat.data.model.clps.applyMergedForwardDownloadUser
import com.nextcloud.talk.data.user.model.User
import com.nextcloud.talk.databinding.ActivityMessageMultiBinding
import eu.davidea.flexibleadapter.FlexibleAdapter
import eu.davidea.flexibleadapter.items.AbstractFlexibleItem
import javax.inject.Inject

/**
 * MultiMessage 详情页面，显示完整的转发消息列表
 */
@AutoInjector(NextcloudTalkApplication::class)
class MultiMessageDetailActivity : BaseActivity() {

    @Inject
    lateinit var ncApi: NcApi
    private lateinit var binding: ActivityMessageMultiBinding
    private lateinit var adapter: FlexibleAdapter<AbstractFlexibleItem<*>>
    private val itemsList = mutableListOf<AbstractFlexibleItem<*>>()

    var roomToken: String? = null
    private var messageId: Int = 0
    private var multiMessageJson: String? = null
    private var title: String? = null
    private var messageCount: Int = 0

    // 外层合并消息的发送者（即转发者），用于附件 DAV URL 拼接
    private var forwardedById: String? = null
    private var forwardedByType: String? = null

    lateinit var user: User
    var rootView: View? = null

    // lateinit var chatViewModel: ChatViewModel
    // @Inject
    // lateinit var viewModelFactory: ViewModelProvider.Factory
    // var currentConversation: ConversationModel? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sharedApplication!!.componentApplication.inject(this)
        binding = ActivityMessageMultiBinding.inflate(layoutInflater)
        setSupportActionBar(binding.toolbar)
        setContentView(binding.root)
        rootView= binding.root

        user = currentUserProviderOld.currentUser.blockingGet()

        // chatViewModel = ViewModelProvider(this, viewModelFactory)[ChatViewModel::class.java]

        setupIntentData()
        setupToolbar()
        setupRecyclerView()
        loadMultiMessage()
    }

    private fun setupIntentData() {
        roomToken = intent.getStringExtra(KEY_ROOM_TOKEN)
        messageId = intent.getIntExtra(KEY_MESSAGE_ID, 0)
        multiMessageJson = intent.getStringExtra(KEY_MULTI_MESSAGE_JSON)
        title = intent.getStringExtra(KEY_TITLE)
        messageCount = intent.getIntExtra(KEY_MESSAGE_COUNT, 0)
        forwardedById = intent.getStringExtra(KEY_FORWARDED_BY_ID)
        forwardedByType = intent.getStringExtra(KEY_FORWARDED_BY_TYPE)
    }

    private fun setupToolbar() {
        binding.toolbar.setNavigationOnClickListener {
            finish()
        }

        // 设置标题
        val displayTitle = if (!title.isNullOrBlank()) {
            title
        } else {
            getString(R.string.clps_multi_message_detail_title, messageCount)
        }
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.title = displayTitle
    }

    private fun setupRecyclerView() {
        adapter = FlexibleAdapter(itemsList)
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.adapter = adapter
    }

    private fun loadMultiMessage() {
        if (multiMessageJson.isNullOrBlank()) {
            showErrorAndFinish()
            return
        }

        try {
            val gson = Gson()
            val multiMessage = gson.fromJson(multiMessageJson, MultiMessage::class.java)

            if (multiMessage == null || multiMessage.message.isNullOrEmpty()) {
                showErrorAndFinish()
                return
            }

            // 对齐 Web/iOS：内层附件的 DAV URL 使用转发者（回退原发送者）的 id 拼接
            applyMergedForwardDownloadUser(multiMessage.message, forwardedById, forwardedByType)

            // 添加消息列表项
            multiMessage.message?.forEach { chatMessage ->
                itemsList.add(MessageMultiItem(this, user, chatMessage, false, viewThemeUtils, ncApi))
            }

            if (adapter != null) {
                adapter.updateDataSet(itemsList)
            } else {
                setupRecyclerView()
            }

            // 更新消息数量提示
            binding.messageCountText.text = getString(
                R.string.clps_multi_message_total_count,
                multiMessage.message?.size ?: 0
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error loading MultiMessage", e)
            showErrorAndFinish()
        }
    }

    private fun showErrorAndFinish() {
        binding.errorText.visibility = View.VISIBLE
        binding.recyclerView.visibility = View.GONE
        binding.messageCountText.visibility = View.GONE

        Toast.makeText(this, R.string.clps_multi_message_load_error, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val TAG = "MultiMessageDetailAct"

        const val KEY_ROOM_TOKEN = "room_token"
        const val KEY_MESSAGE_ID = "message_id"
        const val KEY_MULTI_MESSAGE_JSON = "multi_message_json"
        const val KEY_TITLE = "title"
        const val KEY_MESSAGE_COUNT = "message_count"
        const val KEY_FORWARDED_BY_ID = "forwarded_by_id"
        const val KEY_FORWARDED_BY_TYPE = "forwarded_by_type"

        fun newIntent(
            context: Context,
            roomToken: String,
            messageId: Int,
            multiMessageJson: String,
            title: String?,
            messageCount: Int
        ): Intent {
            return Intent(context, MultiMessageDetailActivity::class.java).apply {
                putExtra(KEY_ROOM_TOKEN, roomToken)
                putExtra(KEY_MESSAGE_ID, messageId)
                putExtra(KEY_MULTI_MESSAGE_JSON, multiMessageJson)
                putExtra(KEY_TITLE, title)
                putExtra(KEY_MESSAGE_COUNT, messageCount)
            }
        }
    }
}

