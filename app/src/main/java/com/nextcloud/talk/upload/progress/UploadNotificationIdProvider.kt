/*
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.upload.progress

/**
 * Allocates notification ids used by file uploads.
 *
 * The ranges are reserved for uploads so they cannot collide with the group summary (-1)
 * or the negative incoming-call foreground notification id. Ids are stable for a given
 * referenceId and unique among concurrent uploads in this process.
 */
object UploadNotificationIdProvider {
    private const val PROGRESS_RANGE_START = 0x55000000
    private const val FAILURE_RANGE_START = 0x55010000
    private const val RANGE_SIZE = 0x00010000

    private val progressIds = HashMap<String, Int>()
    private val failureIds = HashMap<String, Int>()

    @Synchronized
    fun progressIdFor(referenceId: String): Int = allocate(referenceId, progressIds, PROGRESS_RANGE_START)

    @Synchronized
    fun failureIdFor(referenceId: String): Int = allocate(referenceId, failureIds, FAILURE_RANGE_START)

    @Synchronized
    fun releaseProgressId(referenceId: String) {
        progressIds.remove(referenceId)
    }

    @Synchronized
    fun releaseFailureId(referenceId: String) {
        failureIds.remove(referenceId)
    }

    private fun allocate(referenceId: String, allocatedIds: MutableMap<String, Int>, rangeStart: Int): Int {
        allocatedIds[referenceId]?.let { return it }

        val takenIds = allocatedIds.values.toHashSet()
        var offset = referenceId.hashCode() and (RANGE_SIZE - 1)
        repeat(RANGE_SIZE) {
            val candidate = rangeStart + offset
            if (candidate !in takenIds) {
                allocatedIds[referenceId] = candidate
                return candidate
            }
            offset = (offset + 1) and (RANGE_SIZE - 1)
        }
        error("No upload notification id available in reserved range")
    }
}
