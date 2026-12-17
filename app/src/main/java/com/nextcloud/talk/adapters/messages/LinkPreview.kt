/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2022 Marcel Hibbe <dev@mhibbe.de>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.adapters.messages

import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import coil.load
import com.nextcloud.talk.R
import com.nextcloud.talk.api.NcApi
import com.nextcloud.talk.chat.data.model.ChatMessage
import com.nextcloud.talk.databinding.ReferenceInsideMessageBinding
import com.nextcloud.talk.models.json.opengraph.OpenGraphOverall
import com.nextcloud.talk.utils.ApiUtils
import io.reactivex.Observer
import io.reactivex.android.schedulers.AndroidSchedulers
import io.reactivex.disposables.Disposable
import io.reactivex.schedulers.Schedulers

class LinkPreview {

    fun showLink(message: ChatMessage, ncApi: NcApi, binding: ReferenceInsideMessageBinding, context: Context) {
        if (message.extractedUrlToPreview.isNullOrEmpty()) {
            clearPreview(binding)
            return
        }

        // 命中缓存：同步填充，避免清空 + 异步回包造成的 item 高度跳变闪烁
        val cached = message.cachedLinkPreviewReference
        if (cached != null) {
            bindReference(cached, binding, context)
            return
        }

        // 首次：清空后异步请求，回包写入缓存并填充
        clearPreview(binding)
        val credentials: String = ApiUtils.getCredentials(message.activeUser?.username, message.activeUser?.token)!!
        val openGraphLink = ApiUtils.getUrlForOpenGraph(message.activeUser?.baseUrl!!)
        ncApi.getOpenGraph(
            credentials,
            openGraphLink,
            message.extractedUrlToPreview
        )
            .subscribeOn(Schedulers.io())
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe(object : Observer<OpenGraphOverall> {
                override fun onSubscribe(d: Disposable) {
                    // unused atm
                }

                override fun onNext(openGraphOverall: OpenGraphOverall) {
                    val reference = openGraphOverall.ocs?.data?.references?.entries?.iterator()?.next()?.value
                    if (reference != null) {
                        message.cachedLinkPreviewReference = reference
                        bindReference(reference, binding, context)
                    }
                }

                override fun onError(e: Throwable) {
                    Log.e(TAG, "failed to get openGraph data", e)
                    clearPreview(binding)
                }

                override fun onComplete() {
                    // unused atm
                }
            })
    }

    private fun clearPreview(binding: ReferenceInsideMessageBinding) {
        binding.referenceName.visibility = View.GONE
        binding.referenceDescription.visibility = View.GONE
        binding.referenceLink.visibility = View.GONE
        binding.referenceThumbImage.visibility = View.GONE
    }

    private fun bindReference(
        reference: com.nextcloud.talk.models.json.opengraph.Reference,
        binding: ReferenceInsideMessageBinding,
        context: Context
    ) {
        val referenceName = reference.openGraphObject?.name
        if (!referenceName.isNullOrEmpty()) {
            binding.referenceName.visibility = View.VISIBLE
            binding.referenceName.text = referenceName
        } else {
            binding.referenceName.visibility = View.GONE
        }

        val referenceDescription = reference.openGraphObject?.description
        if (!referenceDescription.isNullOrEmpty()) {
            binding.referenceDescription.visibility = View.VISIBLE
            binding.referenceDescription.text = referenceDescription
        } else {
            binding.referenceDescription.visibility = View.GONE
        }

        val referenceLink = reference.openGraphObject?.link
        if (!referenceLink.isNullOrEmpty()) {
            binding.referenceLink.visibility = View.VISIBLE
            binding.referenceLink.text = referenceLink.replace(HTTPS_PROTOCOL, "")
        } else {
            binding.referenceLink.visibility = View.GONE
        }

        val referenceThumbUrl = reference.openGraphObject?.thumb
        var backgroundId = R.drawable.link_text_background
        if (!referenceThumbUrl.isNullOrEmpty()) {
            binding.referenceThumbImage.visibility = View.VISIBLE
            binding.referenceThumbImage.load(referenceThumbUrl)
        } else {
            backgroundId = R.drawable.link_text_no_preview_background
            binding.referenceThumbImage.visibility = View.GONE
        }
        binding.referenceMetadataContainer.background = ContextCompat.getDrawable(
            binding.referenceMetadataContainer.context,
            backgroundId
        )

        binding.referenceWrapper.setOnClickListener {
            val link = referenceLink ?: return@setOnClickListener
            val browserIntent = Intent(Intent.ACTION_VIEW, link.toUri())
            browserIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(browserIntent)
        }
    }

    companion object {
        private val TAG = LinkPreview::class.java.simpleName
        private const val HTTPS_PROTOCOL = "https://"
    }
}
