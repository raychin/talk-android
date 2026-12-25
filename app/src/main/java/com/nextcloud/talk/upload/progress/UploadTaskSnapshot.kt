/*
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.upload.progress

data class UploadTaskSnapshot(
    val referenceId: String,
    val fileName: String,
    val phase: UploadPhase,
    val uploadedBytes: Long,
    val totalBytes: Long,
    val progressPercent: Int?,
    val failedPhase: UploadPhase? = null,
    val errorCode: String? = null
)
