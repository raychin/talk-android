/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH and Nextcloud contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.utils.avatar

import android.content.Context
import android.content.SharedPreferences
import com.nextcloud.talk.application.NextcloudTalkApplication
import com.nextcloud.talk.data.user.model.User
import com.nextcloud.talk.events.UserAvatarUpdatedEvent
import org.greenrobot.eventbus.EventBus
import kotlin.math.max

/**
 * Local replacement for the web avatar version: appending it to the avatar URL makes every
 * memory/disk cache key different after an avatar upload or removal.
 */
object UserAvatarVersionStore {
    private const val PREFERENCES_NAME = "user_avatar_versions"
    private const val AVATAR_VERSION_PREFIX = "avatar_version_"

    private val revisions = mutableMapOf<String, Long>()
    private val lock = Any()

    @Volatile
    private var loaded = false

    @JvmStatic
    fun getRevision(baseUrl: String?, avatarId: String?): Long {
        val appContext = NextcloudTalkApplication.sharedApplication?.applicationContext ?: return 0L
        ensureLoaded(appContext)
        return synchronized(lock) {
            revisions[versionKey(baseUrl, avatarId)] ?: 0L
        }
    }

    @JvmStatic
    fun bump(context: Context, baseUrl: String?, avatarId: String?): Long {
        if (baseUrl.isNullOrBlank() || avatarId.isNullOrBlank()) {
            return 0L
        }

        val appContext = context.applicationContext
        ensureLoaded(appContext)
        val key = versionKey(baseUrl, avatarId)
        val revision = synchronized(lock) {
            val previous = revisions[key] ?: preferences(appContext).getLong(key, 0L)
            val next = max(System.currentTimeMillis(), previous + 1L)
            revisions[key] = next
            preferences(appContext).edit().putLong(key, next).apply()
            next
        }
        EventBus.getDefault().post(UserAvatarUpdatedEvent(key))
        return revision
    }

    /**
     * Refreshes an avatar only when its last cache-busting revision is older than [ttlMs].
     * Used for other users' avatars, whose changes are not pushed to this device.
     */
    @JvmStatic
    fun refreshIfStale(context: Context, baseUrl: String?, avatarId: String?, ttlMs: Long): Boolean {
        val previous = getRevision(baseUrl, avatarId)
        if (previous > 0L && System.currentTimeMillis() - previous < ttlMs) {
            return false
        }
        bump(context, baseUrl, avatarId)
        return true
    }

    @JvmStatic
    fun avatarIdFor(user: User): String? =
        user.userId?.takeIf { it.isNotEmpty() } ?: user.username

    @JvmStatic
    fun avatarKeyFor(user: User): String = versionKey(user.baseUrl, avatarIdFor(user))

    private fun ensureLoaded(context: Context) {
        if (loaded) {
            return
        }
        synchronized(lock) {
            if (loaded) {
                return
            }
            for ((key, value) in preferences(context).all) {
                if (value is Long) {
                    revisions[key] = value
                }
            }
            loaded = true
        }
    }

    private fun preferences(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    private fun versionKey(baseUrl: String?, avatarId: String?): String =
        AVATAR_VERSION_PREFIX + baseUrl.orEmpty().trim().trimEnd('/') + "|" + avatarId.orEmpty()
}
