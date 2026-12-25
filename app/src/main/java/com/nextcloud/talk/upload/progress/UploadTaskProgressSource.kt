/*
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.upload.progress

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Process-local source for stage one notification rendering.
 *
 * Stage two replaces the in-memory storage with a Room-backed source without changing
 * the uploaders. The source only carries task data; it never touches Android views or
 * notification APIs.
 */
object UploadTaskProgressSource {
    private val _tasks = MutableStateFlow<Map<String, UploadTaskSnapshot>>(emptyMap())
    val tasks: StateFlow<Map<String, UploadTaskSnapshot>> = _tasks.asStateFlow()

    fun publish(snapshot: UploadTaskSnapshot) {
        _tasks.update { current -> current + (snapshot.referenceId to snapshot) }
    }

    fun remove(referenceId: String) {
        _tasks.update { current -> current - referenceId }
    }
}
