/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2024 Christian Reiner <foss@christian-reiner.info>
 * SPDX-FileCopyrightText: 2023 Julius Linus <julius.linus@nextcloud.com>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.utils.preferences

import android.content.Context
import android.content.SharedPreferences
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.nextcloud.talk.R
import com.nextcloud.talk.ui.PlaybackSpeed
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

@ExperimentalCoroutinesApi
@Suppress("TooManyFunctions", "DeferredResultUnused", "EmptyFunctionBlock")
class AppPreferencesImpl(val context: Context) : AppPreferences {

    override fun getProxyType(): String =
        runBlocking {
            normalizeProxyType(readString(PROXY_TYPE, PROXY_TYPE_NONE).first())
        }

    override fun setProxyType(proxyType: String?) =
        runBlocking<Unit> {
            if (proxyType != null) {
                writeString(PROXY_TYPE, normalizeProxyType(proxyType))
            }
        }

    override fun removeProxyType() {
        proxyType = PROXY_TYPE_NONE
    }

    override fun getProxyHost(): String = runBlocking { async { readString(PROXY_HOST).first() } }.getCompleted()

    override fun setProxyHost(proxyHost: String?) =
        runBlocking<Unit> {
            async {
                if (proxyHost != null) {
                    writeString(PROXY_HOST, proxyHost)
                }
            }
        }

    override fun removeProxyHost() {
        proxyHost = ""
    }

    override fun getProxyPort(): String = runBlocking { async { readString(PROXY_PORT).first() } }.getCompleted()

    override fun setProxyPort(proxyPort: String?) =
        runBlocking<Unit> {
            async {
                if (proxyPort != null) {
                    writeString(PROXY_PORT, proxyPort)
                }
            }
        }

    override fun removeProxyPort() {
        proxyPort = ""
    }

    override fun getProxyCredentials(): Boolean =
        runBlocking {
            async { readBoolean(PROXY_CRED).first() }
        }.getCompleted()

    override fun setProxyNeedsCredentials(proxyNeedsCredentials: Boolean) =
        runBlocking<Unit> {
            async {
                writeBoolean(PROXY_CRED, proxyNeedsCredentials)
            }
        }

    override fun removeProxyCredentials() {
        setProxyNeedsCredentials(false)
    }

    override fun getProxyUsername(): String =
        runBlocking {
            async { readString(PROXY_USERNAME).first() }
        }.getCompleted()

    override fun setProxyUsername(proxyUsername: String?) =
        runBlocking<Unit> {
            async {
                if (proxyUsername != null) {
                    writeString(PROXY_USERNAME, proxyUsername)
                }
            }
        }

    override fun removeProxyUsername() {
        proxyUsername = ""
    }

    override fun getProxyPassword(): String =
        runBlocking {
            async { readString(PROXY_PASSWORD).first() }
        }.getCompleted()

    override fun setProxyPassword(proxyPassword: String?) =
        runBlocking<Unit> {
            async {
                if (proxyPassword != null) {
                    writeString(PROXY_PASSWORD, proxyPassword)
                }
            }
        }

    override fun removeProxyPassword() {
        proxyPassword = ""
    }

    override fun getPushToken(): String = runBlocking { async { readString(PUSH_TOKEN).first() } }.getCompleted()

    override fun setPushToken(pushToken: String?) =
        runBlocking<Unit> {
            async {
                if (pushToken != null) {
                    writeString(PUSH_TOKEN, pushToken)
                }
            }
        }

    override fun removePushToken() {
        pushToken = ""
    }

    override fun getPushTokenLatestGeneration(): Long =
        runBlocking {
            async { readLong(PUSH_TOKEN_LATEST_GENERATION).first() }
        }.getCompleted()

    override fun setPushTokenLatestGeneration(date: Long) =
        runBlocking<Unit> {
            async {
                writeLong(PUSH_TOKEN_LATEST_GENERATION, date)
            }
        }

    override fun getPushTokenLatestFetch(): Long =
        runBlocking {
            async { readLong(PUSH_TOKEN_LATEST_FETCH).first() }
        }.getCompleted()

    override fun setPushTokenLatestFetch(date: Long) =
        runBlocking<Unit> {
            async {
                writeLong(PUSH_TOKEN_LATEST_FETCH, date)
            }
        }

    override fun getTemporaryClientCertAlias(): String =
        runBlocking {
            async { readString(TEMP_CLIENT_CERT_ALIAS).first() }
        }.getCompleted()

    override fun setTemporaryClientCertAlias(alias: String?) =
        runBlocking<Unit> {
            async {
                if (alias != null) {
                    writeString(TEMP_CLIENT_CERT_ALIAS, alias)
                }
            }
        }

    override fun removeTemporaryClientCertAlias() {
        temporaryClientCertAlias = ""
    }

    override fun getCallRingtoneUri(): String =
        runBlocking {
            async { readString(CALL_RINGTONE).first() }
        }.getCompleted()

    override fun setCallRingtoneUri(value: String?) =
        runBlocking<Unit> {
            async {
                if (value != null) {
                    writeString(CALL_RINGTONE, value)
                }
            }
        }

    override fun removeCallRingtoneUri() {
        callRingtoneUri = ""
    }

    override fun getMessageRingtoneUri(): String =
        runBlocking {
            async { readString(MESSAGE_RINGTONE).first() }
        }.getCompleted()

    override fun setMessageRingtoneUri(value: String?) =
        runBlocking<Unit> {
            async {
                if (value != null) {
                    writeString(MESSAGE_RINGTONE, value)
                }
            }
        }

    override fun removeMessageRingtoneUri() {
        messageRingtoneUri = ""
    }

    override fun getIsNotificationChannelUpgradedToV2(): Boolean =
        runBlocking {
            async { readBoolean(NOTIFY_UPGRADE_V2).first() }
        }.getCompleted()

    override fun setNotificationChannelIsUpgradedToV2(value: Boolean) =
        runBlocking<Unit> {
            async {
                writeBoolean(NOTIFY_UPGRADE_V2, value)
            }
        }

    override fun removeNotificationChannelUpgradeToV2() {
        setNotificationChannelIsUpgradedToV2(false)
    }

    override fun getIsNotificationChannelUpgradedToV3(): Boolean =
        runBlocking {
            async { readBoolean(NOTIFY_UPGRADE_V3).first() }
        }.getCompleted()

    override fun setNotificationChannelIsUpgradedToV3(value: Boolean) =
        runBlocking<Unit> {
            async {
                writeBoolean(NOTIFY_UPGRADE_V3, value)
            }
        }

    override fun removeNotificationChannelUpgradeToV3() {
        setNotificationChannelIsUpgradedToV3(false)
    }

    override fun getIsScreenSecured(): Boolean =
        runBlocking {
            async { readBoolean(SCREEN_SECURITY).first() }
        }.getCompleted()

    override fun setScreenSecurity(value: Boolean) =
        runBlocking<Unit> {
            async {
                writeBoolean(SCREEN_SECURITY, value)
            }
        }

    override fun removeScreenSecurity() {
        setScreenSecurity(false)
    }

    override fun getIsScreenLocked(): Boolean =
        runBlocking {
            async { readBoolean(SCREEN_LOCK).first() }
        }.getCompleted()

    override fun setScreenLock(value: Boolean) =
        runBlocking<Unit> {
            async {
                writeBoolean(SCREEN_LOCK, value)
            }
        }

    override fun removeScreenLock() {
        setScreenLock(false)
    }

    override fun getIsKeyboardIncognito(): Boolean {
        val read = runBlocking { async { readBoolean(INCOGNITO_KEYBOARD).first() } }.getCompleted()
        return read
    }

    override fun setIncognitoKeyboard(value: Boolean) =
        runBlocking<Unit> {
            async {
                writeBoolean(INCOGNITO_KEYBOARD, value)
            }
        }

    override fun removeIncognitoKeyboard() {
        setIncognitoKeyboard(false)
    }

    override fun getIsShowEcosystem(): Boolean {
        val read = runBlocking { async { readBoolean(SHOW_ECOSYSTEM, true).first() } }.getCompleted()
        return read
    }

    override fun setShowEcosystem(value: Boolean) =
        runBlocking<Unit> {
            async {
                writeBoolean(SHOW_ECOSYSTEM, value)
            }
        }

    override fun removeShowEcosystem() {
        setShowEcosystem(false)
    }

    override fun isPhoneBookIntegrationEnabled(): Boolean =
        runBlocking {
            async { readBoolean(PHONE_BOOK_INTEGRATION).first() }
        }.getCompleted()

    override fun setPhoneBookIntegration(value: Boolean) =
        runBlocking<Unit> {
            async {
                writeBoolean(PHONE_BOOK_INTEGRATION, value)
            }
        }

    override fun removeLinkPreviews() =
        runBlocking<Unit> {
            async {
                writeBoolean(LINK_PREVIEWS, false)
            }
        }

    override fun getScreenLockTimeout(): String {
        return runBlocking {
            val stored = readString(SCREEN_LOCK_TIMEOUT).first()
            val normalized = normalizeScreenLockTimeout(stored)
            if (stored.isNotEmpty() && stored != normalized) {
                writeString(SCREEN_LOCK_TIMEOUT, normalized)
            }
            normalized
        }
    }

    override fun setScreenLockTimeout(value: String?) =
        runBlocking<Unit> {
            if (value != null) {
                writeString(SCREEN_LOCK_TIMEOUT, normalizeScreenLockTimeout(value))
            }
        }

    override fun removeScreenLockTimeout() {
        screenLockTimeout = ""
    }

    override fun getTheme(): String {
        return runBlocking {
            val stored = readString(THEME_PREFERENCE_KEY).first()
            if (stored.isNotEmpty()) {
                return@runBlocking stored
            }

            // 旧版本将主题 key 放在可翻译资源里；当前语言仍匹配时迁移到固定 key。
            val legacyKey = context.resources.getString(R.string.nc_settings_theme_key)
            val legacyValue = if (legacyKey != THEME_PREFERENCE_KEY) {
                readString(legacyKey).first()
            } else {
                ""
            }
            if (legacyValue.isNotEmpty()) {
                writeString(THEME_PREFERENCE_KEY, legacyValue)
                legacyValue
            } else {
                context.resources.getString(R.string.nc_default_theme)
            }
        }
    }

    override fun setTheme(value: String?) =
        runBlocking<Unit> {
            if (value != null) {
                writeString(THEME_PREFERENCE_KEY, value)
            }
        }

    override fun removeTheme() {
        theme = ""
    }

    override fun isDbCypherToUpgrade(): Boolean {
        val read = runBlocking { async { readBoolean(DB_CYPHER_V4_UPGRADE).first() } }.getCompleted()
        return read
    }

    override fun setDbCypherToUpgrade(value: Boolean) =
        runBlocking<Unit> {
            async {
                writeBoolean(DB_CYPHER_V4_UPGRADE, value)
            }
        }

    override fun getShowRegularNotificationWarning(): Boolean =
        runBlocking {
            async { readBoolean(SHOW_REGULAR_NOTIFICATION_WARNING, true).first() }
        }.getCompleted()

    override fun setShowRegularNotificationWarning(value: Boolean) =
        runBlocking<Unit> {
            async {
                writeBoolean(SHOW_REGULAR_NOTIFICATION_WARNING, value)
            }
        }

    override fun setConversationListPositionAndOffset(position: Int, offset: Int) {
        runBlocking<Unit> {
            async {
                writeString(CONVERSATION_LIST_POSITION_OFFSET, "$position,$offset")
            }
        }
    }

    override fun getConversationListPositionAndOffset(): Pair<Int, Int> {
        val pairString = runBlocking {
            async { readString(CONVERSATION_LIST_POSITION_OFFSET).first() }
        }.getCompleted()

        if (pairString.isEmpty()) return Pair(0, 0)

        val pairArr = pairString.split(',')
        val position = pairArr[0].toInt()
        val offset = pairArr[1].toInt()

        return Pair(position, offset)
    }

    override fun setPhoneBookIntegrationLastRun(currentTimeMillis: Long) =
        runBlocking<Unit> {
            async {
                writeLong(PHONE_BOOK_INTEGRATION_LAST_RUN, currentTimeMillis)
            }
        }

    override fun getPhoneBookIntegrationLastRun(defaultValue: Long?): Long {
        val result = if (defaultValue != null) {
            runBlocking { async { readLong(PHONE_BOOK_INTEGRATION_LAST_RUN, defaultValue = defaultValue).first() } }
                .getCompleted()
        } else {
            runBlocking { async { readLong(PHONE_BOOK_INTEGRATION_LAST_RUN).first() } }.getCompleted()
        }
        return result
    }

    override fun setReadPrivacy(value: Boolean) =
        runBlocking<Unit> {
            val key = context.resources.getString(R.string.nc_settings_read_privacy_key)
            async {
                writeBoolean(key, value)
            }
        }

    override fun getReadPrivacy(): Boolean {
        val key = context.resources.getString(R.string.nc_settings_read_privacy_key)
        return runBlocking { async { readBoolean(key).first() } }.getCompleted()
    }

    override fun setTypingStatus(value: Boolean) =
        runBlocking<Unit> {
            async {
                writeBoolean(TYPING_STATUS, value)
            }
        }

    override fun getTypingStatus(): Boolean =
        runBlocking {
            async { readBoolean(TYPING_STATUS).first() }
        }.getCompleted()

    override fun setSorting(value: String?) =
        runBlocking<Unit> {
            val key = context.resources.getString(R.string.nc_file_browser_sort_by_key)
            async {
                if (value != null) {
                    writeString(key, value)
                }
            }
        }

    override fun getSorting(): String {
        val key = context.resources.getString(R.string.nc_file_browser_sort_by_key)
        val default = context.resources.getString(R.string.nc_file_browser_sort_by_default)
        val read = runBlocking { async { readString(key).first() } }.getCompleted()
        return read.ifEmpty { default }
    }

    override fun saveWaveFormForFile(filename: String, array: Array<Float>) =
        runBlocking<Unit> {
            async {
                writeString(filename, array.contentToString())
            }
        }

    override fun getWaveFormFromFile(filename: String): Array<Float> {
        val string = runBlocking { async { readString(filename).first() } }.getCompleted()
        return if (string.isNotEmpty()) string.convertStringToArray() else floatArrayOf().toTypedArray()
    }

    override fun saveLastKnownId(internalConversationId: String, lastReadId: Int) {
        runBlocking<Unit> {
            async {
                writeString(internalConversationId, lastReadId.toString())
            }
        }
    }

    override fun getLastKnownId(internalConversationId: String, defaultValue: Int): Int {
        val lastReadId = runBlocking { async { readString(internalConversationId).first() } }.getCompleted()
        return if (lastReadId.isNotEmpty()) lastReadId.toInt() else defaultValue
    }

    override fun deleteAllMessageQueuesFor(userId: String) {
        runBlocking {
            async {
                val keyList = mutableListOf<Preferences.Key<*>>()
                val preferencesMap = context.dataStore.data.first().asMap()
                for (preference in preferencesMap) {
                    if (preference.key.name.contains("$userId@")) {
                        keyList.add(preference.key)
                    }
                }

                for (key in keyList) {
                    context.dataStore.edit {
                        it.remove(key)
                    }
                }
            }
        }
    }

    override fun savePreferredPlayback(userId: String, speed: PlaybackSpeed) {
        runBlocking<Unit> {
            async {
                writeString(userId + PLAY_BACK, speed.name)
            }
        }
    }

    override fun getPreferredPlayback(userId: String): PlaybackSpeed =
        runBlocking {
            async {
                val name = readString(userId + PLAY_BACK).first()
                return@async if (name == "") PlaybackSpeed.NORMAL else PlaybackSpeed.byName(name)
            }
        }.getCompleted()

    override fun getNotificationWarningLastPostponedDate(): Long =
        runBlocking {
            async { readLong(LAST_NOTIFICATION_WARNING).first() }
        }.getCompleted()

    override fun setNotificationWarningLastPostponedDate(showNotificationWarning: Long) =
        runBlocking<Unit> {
            async {
                writeLong(LAST_NOTIFICATION_WARNING, showNotificationWarning)
            }
        }

    override fun clear() {}

    private suspend fun writeString(key: String, value: String) =
        context.dataStore.edit { settings ->
            settings[
                stringPreferencesKey(
                    key
                )
            ] = value
        }

    /**
     * Returns a Flow of type String
     * @param key the key of the persisted data to be observed
     */
    fun readString(key: String, defaultValue: String = ""): Flow<String> =
        context.dataStore.data.map { preferences ->
            preferences[stringPreferencesKey(key)] ?: defaultValue
        }

    private suspend fun writeBoolean(key: String, value: Boolean) =
        context.dataStore.edit { settings ->
            settings[
                booleanPreferencesKey(
                    key
                )
            ] = value
        }

    /**
     * Returns a Flow of type Boolean
     * @param key the key of the persisted data to be observed
     */
    fun readBoolean(key: String, defaultValue: Boolean = false): Flow<Boolean> =
        context.dataStore.data.map { preferences ->
            preferences[booleanPreferencesKey(key)] ?: defaultValue
        }

    private suspend fun writeLong(key: String, value: Long) =
        context.dataStore.edit { settings ->
            settings[longPreferencesKey(key)] = value
        }

    private fun readLong(key: String, defaultValue: Long = 0): Flow<Long> =
        context.dataStore.data.map { preferences ->
            preferences[longPreferencesKey(key)] ?: defaultValue
        }

    override fun getNotificationCountAsync(): Int {
        return runBlocking {
            async { readString(NOTIFICATION_COUNT, "0").first() }.await().toInt()
        }
    }

    override fun setNotificationCountAsync(count: Int) {
        runBlocking<Unit> {
            async {
                writeString(NOTIFICATION_COUNT, count.toString())
            }
        }
    }

    override fun clearNotificationCountAsync() {
        setNotificationCountAsync(0)
    }

    // 在类开头添加 SharedPreferences 属性
    private val sharedPreferences: SharedPreferences by lazy {
        context.getSharedPreferences(NOTIFICATION_COUNT, Context.MODE_PRIVATE)
    }

    private val notificationPrefs: SharedPreferences by lazy {
        context.getSharedPreferences(NOTIFICATION_COUNT, Context.MODE_PRIVATE)
    }

    // 修改通知计数相关方法
    override fun getNotificationCount(): Int {
        return notificationPrefs.getInt(NOTIFICATION_COUNT, 0)
    }

    override fun setNotificationCount(count: Int) {
        notificationPrefs.edit()
            .putInt(NOTIFICATION_COUNT, count)
            // .apply() // 异步提交，性能更好
            .commit()
    }

    override fun clearNotificationCount() {
        notificationPrefs.edit()
            .remove(NOTIFICATION_COUNT)
            .apply()
    }

    override fun getAppLanguage(): String =
        runBlocking { async { readString(APP_LANGUAGE).first() } }.getCompleted()

    override fun setAppLanguage(language: String) =
        runBlocking<Unit> {
            async { writeString(APP_LANGUAGE, language) }
        }

    override fun getIsKeepAliveEnabled(): Boolean =
        runBlocking {
            async { readBoolean(KEEP_ALIVE_ENABLED).first() }
        }.getCompleted()

    override fun setKeepAliveEnabled(value: Boolean) =
        runBlocking<Unit> {
            async {
                writeBoolean(KEEP_ALIVE_ENABLED, value)
            }
        }

    override fun removeKeepAliveEnabled() {
        setKeepAliveEnabled(false)
    }

    // ====== 撤回消息缓存（重新编辑功能）======
    private val recalledMessagesPrefs: SharedPreferences by lazy {
        context.getSharedPreferences("recalled_messages_cache", Context.MODE_PRIVATE)
    }

    override fun addRecalledMessage(messageId: String, timestamp: Long, content: String, messageParameters:
    HashMap<String?, HashMap<String?, String?>>?, parentMessageJson: String) {
        val entry = JSONObject().apply {
            put("timestamp", timestamp)
            put("content", content)
            if (messageParameters != null) {
                val paramsJson = JSONObject()
                for ((key, valueMap) in messageParameters) {
                    if (key != null && valueMap != null) {
                        val valueJson = JSONObject()
                        for ((k, v) in valueMap) {
                            if (k != null && v != null) valueJson.put(k, v)
                        }
                        paramsJson.put(key, valueJson)
                    }
                }
                put("messageParameters", paramsJson)
            }
            put("parentMessageJson", parentMessageJson)
        }
        recalledMessagesPrefs.edit().putString(messageId, entry.toString()).apply()
    }

    override fun getRecalledMessage(messageId: String): JSONObject? {
        val json = recalledMessagesPrefs.getString(messageId, null) ?: return null
        return try {
            JSONObject(json)
        } catch (_: Exception) {
            null
        }
    }

    override fun removeRecalledMessage(messageId: String) {
        recalledMessagesPrefs.edit().remove(messageId).apply()
    }

    // 修改通知计数相关方法
    override fun getSyncLatestMessage(): Long {
        // 返回 Any
        return when (val value = notificationPrefs.all[NOTIFICATION_SYNC_LATEST_MESSAGE]) {
            is Long -> value
            is Int -> value.toLong()
            else -> 0
        }
        // return notificationPrefs.getLong(NOTIFICATION_SYNC_LATEST_MESSAGE, 0)
    }

    override fun setSyncLatestMessage(count: Long) {
        notificationPrefs.edit()
            .putLong(NOTIFICATION_SYNC_LATEST_MESSAGE, count)
            // .apply() // 异步提交，性能更好
            .commit()
    }

    private fun normalizeScreenLockTimeout(value: String?): String {
        if (value.isNullOrEmpty()) {
            return SCREEN_LOCK_TIMEOUT_DEFAULT
        }
        if (value in SCREEN_LOCK_TIMEOUT_VALUES) {
            return value
        }

        // 旧版本把当前语言的显示文案直接存成值；在当前语言仍匹配时迁移成稳定值。
        val legacyStringIds = listOf(
            R.string.nc_screen_lock_timeout_immediate,
            R.string.nc_screen_lock_timeout_thirty,
            R.string.nc_screen_lock_timeout_sixty,
            R.string.nc_screen_lock_timeout_three_hundred,
            R.string.nc_screen_lock_timeout_six_hundred
        )
        val legacyIndex = legacyStringIds.indexOfFirst { context.getString(it) == value }
        if (legacyIndex in SCREEN_LOCK_TIMEOUT_VALUES.indices) {
            return SCREEN_LOCK_TIMEOUT_VALUES[legacyIndex]
        }

        // 其他语言的数字可能使用本地数字字符（如波斯语），统一转成 ASCII 数字再匹配。
        val asciiDigits = buildString {
            value.forEach { character ->
                val digit = Character.digit(character, 10)
                append(if (digit >= 0) digit.toString() else character.toString())
            }
        }
        if (asciiDigits in SCREEN_LOCK_TIMEOUT_VALUES) {
            return asciiDigits
        }

        // 旧选项里唯一非数字的值就是各语言中的“立即”，切换语言后也应保留立即锁定语义。
        return "immediate"
    }

    companion object {
        @Suppress("UnusedPrivateProperty")
        private val TAG = AppPreferencesImpl::class.simpleName
        private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")
        const val PROXY_TYPE_NONE = "No proxy"
        const val PROXY_TYPE = "proxy_type"
        const val PROXY_HOST = "proxy_host"
        const val PROXY_PORT = "proxy_port"
        const val PROXY_CRED = "proxy_credentials"
        const val PROXY_USERNAME = "proxy_username"
        const val PROXY_PASSWORD = "proxy_password"
        const val PUSH_TOKEN = "push_token"
        const val PUSH_TOKEN_LATEST_GENERATION = "push_token_latest_generation"
        const val PUSH_TOKEN_LATEST_FETCH = "push_token_latest_fetch"
        const val TEMP_CLIENT_CERT_ALIAS = "tempClientCertAlias"
        const val CALL_RINGTONE = "call_ringtone"
        const val MESSAGE_RINGTONE = "message_ringtone"
        const val NOTIFY_UPGRADE_V2 = "notification_channels_upgrade_to_v2"
        const val NOTIFY_UPGRADE_V3 = "notification_channels_upgrade_to_v3"
        const val SCREEN_SECURITY = "screen_security"
        const val SCREEN_LOCK = "screen_lock"
        const val INCOGNITO_KEYBOARD = "incognito_keyboard"
        const val SHOW_ECOSYSTEM = "SHOW_ECOSYSTEM"
        const val PHONE_BOOK_INTEGRATION = "phone_book_integration"
        const val LINK_PREVIEWS = "link_previews"
        const val SCREEN_LOCK_TIMEOUT = "screen_lock_timeout"
        const val SCREEN_LOCK_TIMEOUT_DEFAULT = "60"
        const val THEME_PREFERENCE_KEY = "theme"
        private val PROXY_TYPE_VALUES = listOf(PROXY_TYPE_NONE, "HTTP", "DIRECT", "SOCKS")
        private val SCREEN_LOCK_TIMEOUT_VALUES = listOf("immediate", "30", "60", "300", "600")
        const val DB_CYPHER_V4_UPGRADE = "db_cypher_v4_upgrade"
        const val DB_ROOM_MIGRATED = "db_room_migrated"
        const val PHONE_BOOK_INTEGRATION_LAST_RUN = "phone_book_integration_last_run"
        const val TYPING_STATUS = "typing_status"
        const val MESSAGE_QUEUE = "@message_queue"
        const val PLAY_BACK = "_playback"
        const val VOICE_MESSAGE_PLAYBACK_SPEEDS = "voice_message_playback_speeds"
        const val SHOW_REGULAR_NOTIFICATION_WARNING = "show_regular_notification_warning"
        const val LAST_NOTIFICATION_WARNING = "last_notification_warning"
        const val CONVERSATION_LIST_POSITION_OFFSET = "CONVERSATION_LIST_POSITION_OFFSET"

        const val NOTIFICATION_COUNT = "notification_count"
        const val NOTIFICATION_SYNC_LATEST_MESSAGE = "notification_sync_latest_message"

        const val APP_LANGUAGE = "app_language"
        const val KEEP_ALIVE_ENABLED = "keep_alive_enabled"

        @JvmStatic
        fun normalizeProxyType(value: String?): String =
            if (value in PROXY_TYPE_VALUES) value!! else PROXY_TYPE_NONE

        @JvmStatic
        fun screenLockTimeoutValues(): List<String> = SCREEN_LOCK_TIMEOUT_VALUES

        @JvmStatic
        fun screenLockTimeoutValueAt(position: Int): String? = SCREEN_LOCK_TIMEOUT_VALUES.getOrNull(position)

        @JvmStatic
        fun proxyTypeValues(): List<String> = PROXY_TYPE_VALUES

        @JvmStatic
        fun proxyTypeValueAt(position: Int): String? = PROXY_TYPE_VALUES.getOrNull(position)

        private fun String.convertStringToArray(): Array<Float> {
            var varString = this
            val floatList = mutableListOf<Float>()
            varString = varString.replace("\\[".toRegex(), "")
            varString = varString.replace("]".toRegex(), "")
            varString.split(",").forEach { floatList.add(it.toFloat()) }
            return floatList.toTypedArray()
        }
    }
}
