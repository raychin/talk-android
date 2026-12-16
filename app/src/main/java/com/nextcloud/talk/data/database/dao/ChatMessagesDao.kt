/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2024 Marcel Hibbe <dev@mhibbe.de>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.nextcloud.talk.data.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.nextcloud.talk.data.database.model.ChatMessageEntity
import kotlinx.coroutines.flow.Flow

@Dao
@Suppress("Detekt.TooManyFunctions")
interface ChatMessagesDao {
    @Query(
        """
        SELECT *
        FROM ChatMessages
        WHERE internalConversationId = :internalConversationId
        AND isTemporary = 0
        ORDER BY timestamp DESC, id DESC
        """
    )
    fun getMessagesForConversation(internalConversationId: String): Flow<List<ChatMessageEntity>>

    @Query(
        """
        SELECT *
        FROM ChatMessages
        WHERE internalConversationId = :internalConversationId
        AND isTemporary = 1
        ORDER BY timestamp DESC, id DESC
        """
    )
    fun getTempMessagesForConversation(internalConversationId: String): Flow<List<ChatMessageEntity>>

    @Query(
        """
        SELECT *
        FROM ChatMessages
        WHERE internalConversationId = :internalConversationId
        AND isTemporary = 1 
        AND sendStatus != 'SENT_PENDING_ACK'
        AND sendStatus != 'SENDING'
        AND (:threadId IS NULL OR threadId = :threadId)
        ORDER BY timestamp DESC, id DESC
        """
    )
    fun getTempUnsentMessagesForConversation(
        internalConversationId: String,
        threadId: Long?
    ): Flow<List<ChatMessageEntity>>

    /**
     * 原子认领消息：仅当消息处于 PENDING/FAILED 时，将其置为 SENDING。
     * 返回受影响行数，>0 表示当前调用成功认领，可以发送；0 表示已被认领或已发送。
     * 单条 UPDATE 在 SQLite 中是原子的，可保证并发/串行下同一消息只有一次发送。
     */
    @Query(
        """
        UPDATE ChatMessages
        SET sendStatus = 'SENDING'
        WHERE internalConversationId = :internalConversationId
        AND referenceId = :referenceId
        AND isTemporary = 1
        AND sendStatus IN ('PENDING', 'FAILED')
        """
    )
    suspend fun claimMessageForSending(
        internalConversationId: String,
        referenceId: String
    ): Int

    /**
     * 重置进程残留的 SENDING 消息为 FAILED，避免 App 被杀死后消息永久卡在 SENDING。
     */
    @Query(
        """
        UPDATE ChatMessages
        SET sendStatus = 'FAILED'
        WHERE isTemporary = 1
        AND sendStatus = 'SENDING'
        """
    )
    suspend fun resetStuckSendingMessages(): Int

    @Query(
        """
        SELECT *
        FROM ChatMessages
        WHERE internalConversationId = :internalConversationId
        AND referenceId = :referenceId
        AND isTemporary = 1
        AND (:threadId IS NULL OR threadId = :threadId)
        ORDER BY timestamp DESC, id DESC
        """
    )
    fun getTempMessageForConversation(
        internalConversationId: String,
        referenceId: String,
        threadId: Long?
    ): Flow<ChatMessageEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertChatMessages(chatMessages: List<ChatMessageEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertChatMessage(chatMessage: ChatMessageEntity)

    @Query(
        """
        SELECT * 
        FROM ChatMessages
        WHERE internalConversationId = :internalConversationId 
        AND id = :messageId
        """
    )
    fun getChatMessageForConversation(internalConversationId: String, messageId: Long): Flow<ChatMessageEntity>

    @Query(
        """
        SELECT * 
        FROM ChatMessages
        WHERE internalConversationId = :internalConversationId 
        AND id = :messageId
        """
    )
    suspend fun getChatMessageEntity(internalConversationId: String, messageId: Long): ChatMessageEntity?

    @Query(
        """
        SELECT * 
        FROM ChatMessages
        WHERE internalConversationId = :internalConversationId 
        AND id = :messageId
        AND (:threadId IS NULL OR threadId = :threadId)
        """
    )
    suspend fun getChatMessageEntity(internalConversationId: String, messageId: Long, threadId: Long?): ChatMessageEntity?

    @Query(
        value = """
            DELETE FROM ChatMessages
            WHERE internalId in (:internalIds)
        """
    )
    fun deleteChatMessages(internalIds: List<String>)

    @Query(
        value = """
            DELETE FROM ChatMessages
            WHERE internalConversationId = :internalConversationId
            AND referenceId in (:referenceIds)
            AND isTemporary = 1
        """
    )
    fun deleteTempChatMessages(internalConversationId: String, referenceIds: List<String>)

    @Query(
        value = """
            DELETE FROM ChatMessages
            WHERE internalConversationId = :internalConversationId
            AND id = :messageId
        """
    )
    suspend fun deleteChatMessageById(internalConversationId: String, messageId: Long)

    @Update
    fun updateChatMessage(message: ChatMessageEntity)

    @Query(
        """
        SELECT *
        FROM ChatMessages
        WHERE id in (:messageIds)
        ORDER BY timestamp ASC, id ASC
        """
    )
    fun getMessagesFromIds(messageIds: List<Long>): Flow<List<ChatMessageEntity>>

    @Query(
        """
        SELECT * 
        FROM ChatMessages 
        WHERE internalConversationId = :internalConversationId AND id >= :messageId 
        AND isTemporary = 0
        AND (:threadId IS NULL OR threadId = :threadId)
        ORDER BY timestamp ASC, id ASC
        """
    )
    fun getMessagesForConversationSince(
        internalConversationId: String,
        messageId: Long,
        threadId: Long?
    ): Flow<List<ChatMessageEntity>>

    @Query(
        """
        SELECT *
        FROM ChatMessages
        WHERE internalConversationId = :internalConversationId 
        AND isTemporary = 0
        AND id < :messageId
        AND (:threadId IS NULL OR threadId = :threadId)
        ORDER BY timestamp DESC, id DESC
        LIMIT :limit
        """
    )
    fun getMessagesForConversationBefore(
        internalConversationId: String,
        messageId: Long,
        limit: Int,
        threadId: Long?
    ): Flow<List<ChatMessageEntity>>

    @Query(
        """
        SELECT *
        FROM ChatMessages
        WHERE internalConversationId = :internalConversationId 
        AND isTemporary = 0
        AND id <= :messageId
        AND (:threadId IS NULL OR threadId = :threadId)
        ORDER BY timestamp DESC, id DESC
        LIMIT :limit
        """
    )
    fun getMessagesForConversationBeforeAndEqual(
        internalConversationId: String,
        messageId: Long,
        limit: Int,
        threadId: Long?
    ): Flow<List<ChatMessageEntity>>

    @Query(
        """
        SELECT COUNT(*) 
        FROM ChatMessages 
        WHERE internalConversationId = :internalConversationId 
        AND isTemporary = 0
        AND (:threadId IS NULL OR threadId = :threadId)
        AND id BETWEEN :newestMessageId AND :oldestMessageId
        """
    )
    fun getCountBetweenMessageIds(
        internalConversationId: String,
        oldestMessageId: Long,
        newestMessageId: Long,
        threadId: Long?
    ): Int

    @Query(
        """
        DELETE FROM chatmessages
        WHERE internalId LIKE :pattern
        """
    )
    fun clearAllMessagesForUser(pattern: String)

    @Query(
        """
        DELETE FROM chatmessages
        WHERE internalConversationId = :internalConversationId 
        AND id < :messageId
        """
    )
    fun deleteMessagesOlderThan(internalConversationId: String, messageId: Long)

    @Query(
        """
        SELECT COUNT(*)
        FROM ChatMessages AS child
        INNER JOIN ChatMessages AS parent
        ON child.parent = parent.id
        WHERE child.internalConversationId = :internalConversationId
        AND child.isTemporary = 0
        AND child.messageType = 'comment'
        AND parent.threadId = :threadId
    """
    )
    fun getNumberOfThreadReplies(internalConversationId: String, threadId: Long): Int

    @Query(
        """
        DELETE FROM ChatMessages
        WHERE messageType = 'system'
        AND (expirationTimestamp IS NULL OR expirationTimestamp = 0 OR expirationTimestamp < :currentTimestamp)
    """
    )
    fun deleteExpiredSystemMessages(currentTimestamp: Int): Int

    @Query(
        """
        SELECT p.id FROM ChatMessages m
        INNER JOIN ChatMessages p ON p.id = m.parent
        WHERE m.messageType = 'system'
        AND m.parent IS NOT NULL
        AND (m.expirationTimestamp IS NULL OR m.expirationTimestamp = 0 OR m.expirationTimestamp < :currentTimestamp)
        AND p.messageType = 'comment_deleted'
        AND p.deleted = 1
        AND (p.expirationTimestamp IS NULL OR p.expirationTimestamp = 0 OR p.expirationTimestamp < :currentTimestamp)
        
        UNION
    
        SELECT id FROM ChatMessages
        WHERE messageType = 'comment_deleted'
        AND deleted = 1
        AND timestamp < (:currentTimestamp - 86400)
    """)
    fun getDeletableExpiredMessageIds(currentTimestamp: Int): List<Long>

    @Query("DELETE FROM ChatMessages WHERE id IN (:messageIds)")
    suspend fun deleteExpiredMessagesByIds(messageIds: List<Long>): Int

    @Query(
        """
        DELETE FROM ChatMessages
        WHERE id IN (
            SELECT p.id FROM ChatMessages m
            INNER JOIN ChatMessages p ON p.id = m.parent
            WHERE m.messageType = 'system'
            AND m.parent IS NOT NULL
            AND (m.expirationTimestamp IS NULL OR m.expirationTimestamp = 0 OR m.expirationTimestamp < :currentTimestamp)
            AND p.messageType = 'comment_deleted'
            AND p.deleted = 1
            AND (p.expirationTimestamp IS NULL OR p.expirationTimestamp = 0 OR p.expirationTimestamp < :currentTimestamp)
            
            UNION
    
            SELECT id FROM ChatMessages
            WHERE messageType = 'comment_deleted'
            AND deleted = 1
            AND timestamp < (:currentTimestamp - 86400)
        )
    """)
    fun deleteExpiredMessages(currentTimestamp: Int): Int
}
