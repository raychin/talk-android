/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2022 Nextcloud GmbH
 * SPDX-FileCopyrightText: 2020 ownCloud GmbH
 * SPDX-License-Identifier: MIT
 */
package com.nextcloud.talk.upload.chunked

import okhttp3.MediaType
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * A Request body that represents a file chunk and reports the accumulated upload progress.
 *
 * [offset] locates the chunk in the file. [alreadyTransferredBytes] is the number of bytes
 * completed in the whole upload before this chunk starts. They must never be used
 * interchangeably.
 *
 * @author David González Verdugo
 */
@Suppress("Detekt.LongParameterList")
class ChunkFromFileRequestBody(
    file: File,
    contentType: MediaType?,
    channel: FileChannel?,
    chunkSize: Long,
    offset: Long,
    alreadyTransferredBytes: Long,
    listener: OnDataTransferProgressListener
) : RequestBody() {
    private val mContentType: MediaType? = contentType
    private val mChannel: FileChannel = requireNotNull(channel) { "File channel may not be null" }
    private val mChunkSize: Long = chunkSize
    private val mOffset: Long = offset
    private val mTotalSize: Long = file.length()
    private val mDataTransferListener: OnDataTransferProgressListener = listener
    private val mBuffer: ByteBuffer = ByteBuffer.allocate(BUFFER_CAPACITY)
    private var mTransferred: Long = alreadyTransferredBytes.coerceIn(0L, mTotalSize)

    init {
        require(chunkSize > 0) { "Chunk size must be greater than zero" }
    }

    override fun contentLength(): Long =
        try {
            mChunkSize.coerceAtMost((mChannel.size() - mOffset).coerceAtLeast(0L))
        } catch (e: IOException) {
            mChunkSize
        }

    @Suppress("MagicNumber")
    @Throws(IOException::class)
    override fun writeTo(sink: BufferedSink) {
        var lastReportedPercentage = -1
        try {
            mChannel.position(mOffset)
            val endExclusive = (mOffset + mChunkSize).coerceAtMost(mTotalSize)

            while (mChannel.position() < endExclusive) {
                val remaining = (endExclusive - mChannel.position())
                    .coerceAtMost(BUFFER_CAPACITY.toLong())
                    .toInt()

                mBuffer.clear()
                mBuffer.limit(remaining)

                val readCount = mChannel.read(mBuffer)
                if (readCount <= 0) {
                    break
                }

                sink.write(mBuffer.array(), 0, readCount)
                mTransferred = (mTransferred + readCount).coerceAtMost(mTotalSize)

                val percentage = if (mTotalSize > 0L) {
                    ((mTransferred * HUNDRED_PERCENT) / mTotalSize)
                        .toInt()
                        .coerceIn(0, HUNDRED_PERCENT)
                } else {
                    0
                }

                if (percentage > lastReportedPercentage) {
                    lastReportedPercentage = percentage
                    mDataTransferListener.onTransferProgress(mTransferred, mTotalSize)
                }

                mBuffer.clear()
            }
        } catch (io: IOException) {
            val fnf = java.io.FileNotFoundException("Exception reading source file")
            fnf.initCause(io)
            throw fnf
        }
    }

    override fun contentType(): MediaType? = mContentType

    companion object {
        private const val BUFFER_CAPACITY = 4096
        private const val HUNDRED_PERCENT = 100
    }
}
