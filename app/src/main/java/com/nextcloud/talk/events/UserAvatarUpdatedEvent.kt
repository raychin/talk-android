/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH and Nextcloud contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.events

/**
 * Posted after the current user's avatar (or its generated fallback) has changed, so visible
 * avatar views can reload with the new cache-busting URL.
 */
data class UserAvatarUpdatedEvent(val avatarKey: String)
