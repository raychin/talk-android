/*
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.upload.progress

enum class UploadPhase {
    PREPARING,
    QUEUED,
    UPLOADING,
    UPLOADED,
    SHARING,
    WAITING_ECHO,
    SUCCEEDED,
    FAILED,
    CANCELLED
}
