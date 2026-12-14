package com.whats.krdrx

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import java.security.MessageDigest
import java.text.Normalizer

data class ArchivedNotification(
    val id: Long,
    val sender: String,
    val message: String,
    val receivedAt: Long,
    val conversationTitle: String = sender
)

/** Stable grouping key for notification titles that include changing unread counts. */
internal fun normalizeConversationTitle(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFKC)
        .replace(Regex("\\p{Cf}"), "")
        .replace(Regex("[\\p{Z}\\s]+"), " ")
        .replace(Regex("""(?iu)\s*(?:\(\s*\d+\s+(?:pesan|messages?)\s*\)|[•·-]\s*\d+\s+(?:pesan|messages?))\s*$"""), "")
        .trim()

private fun normalizeText(value: String): String = value.replace(Regex("\\s+"), " ").trim()

class NotificationArchiveDb(context: Context) : SQLiteOpenHelper(context, "whats_krdrx_archive.db", null, 5) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE archive (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            sender TEXT NOT NULL,
            message TEXT NOT NULL,
            received_at INTEGER NOT NULL,
            fingerprint TEXT NOT NULL UNIQUE,
            package_name TEXT NOT NULL DEFAULT '',
            conversation_title TEXT NOT NULL DEFAULT ''
        )""")
        db.execSQL("CREATE INDEX idx_archive_recent ON archive(conversation_title,received_at)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            val hasPackageName = db.rawQuery("PRAGMA table_info(archive)", null).use { cursor ->
                val index = cursor.getColumnIndex("name")
                var found = false
                while (cursor.moveToNext()) if (index >= 0 && cursor.getString(index) == "package_name") found = true
                found
            }
            if (!hasPackageName) db.execSQL("ALTER TABLE archive ADD COLUMN package_name TEXT NOT NULL DEFAULT ''")
        }
        if (oldVersion < 5) {
            db.execSQL("ALTER TABLE archive ADD COLUMN conversation_title TEXT NOT NULL DEFAULT ''")
            // Existing rows remain readable and retain their previous folder label.
            db.execSQL("UPDATE archive SET conversation_title = sender WHERE conversation_title = ''")
        }
        db.execSQL("DROP INDEX IF EXISTS idx_archive_recent")
        db.execSQL("CREATE INDEX idx_archive_recent ON archive(conversation_title,received_at)")
    }

    /** Stores an individual author and a separate, stable conversation label. */
    fun add(
        sender: String,
        message: String,
        time: Long,
        packageName: String,
        conversationTitle: String = sender,
        stableMessageId: String? = null,
        notificationKey: String? = null,
        occurrence: Int = 0,
        messageTimestampReliable: Boolean = true
    ): Boolean {
        if (message.isBlank()) return false
        val safeSender = sender.take(250).ifBlank { "Pengirim tidak diketahui" }
        val safeMessage = message.take(4000)
        val safeConversation = normalizeConversationTitle(conversationTitle).take(250).ifBlank { safeSender }
        val safeStableMessageId = stableMessageId?.trim()?.takeIf(String::isNotEmpty)
        val messageIdentity = safeStableMessageId?.let { "id:$it" }
            ?: if (messageTimestampReliable) {
                "timestamp:$time|occurrence:$occurrence"
            } else {
                // postTime changes when a notification is reposted. The notification record key
                // and this message's occurrence in its ordered batch remain stable across updates.
                "notification:${notificationKey.orEmpty()}|occurrence:$occurrence"
            }
        val digestInput = "$packageName\u0000$safeConversation\u0000$safeSender\u0000$safeMessage\u0000$messageIdentity"
        fun fingerprintOf(value: String) = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val fingerprint = fingerprintOf(digestInput)
        // Version 5 rows written before this identity scheme used the original timestamp-based
        // SHA-256 input. Recognize those exact rows to avoid inserting them again after upgrade.
        val legacyFingerprint = if (messageTimestampReliable && occurrence == 0) {
            fingerprintOf("$packageName\u0000$safeConversation\u0000$safeSender\u0000$time\u0000$safeMessage")
        } else null
        val values = android.content.ContentValues().apply {
            put("sender", safeSender)
            put("message", safeMessage)
            put("received_at", time)
            put("fingerprint", fingerprint)
            put("package_name", packageName)
            put("conversation_title", safeConversation)
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (legacyFingerprint != null) {
                val legacyRowExists = db.rawQuery(
                    "SELECT 1 FROM archive WHERE fingerprint = ? LIMIT 1",
                    arrayOf(legacyFingerprint)
                ).use { it.moveToFirst() }
                if (legacyRowExists) {
                    db.setTransactionSuccessful()
                    return false
                }
            }
            val result = db.insertWithOnConflict("archive", null, values, SQLiteDatabase.CONFLICT_IGNORE)
            db.setTransactionSuccessful()
            return result != -1L
        } finally {
            db.endTransaction()
        }
    }

    fun all(): List<ArchivedNotification> {
        val rows = mutableListOf<ArchivedNotification>()
        readableDatabase.rawQuery(
            "SELECT id,sender,message,received_at,COALESCE(NULLIF(conversation_title,''),sender) FROM archive ORDER BY received_at DESC LIMIT 500", null
        ).use { cursor ->
            while (cursor.moveToNext()) rows += ArchivedNotification(
                cursor.getLong(0), cursor.getString(1), cursor.getString(2), cursor.getLong(3), cursor.getString(4)
            )
        }
        // Keep legacy noise out of the UI without deleting any stored archive rows.
        return rows.filterNot { row ->
            isMessageCountSummary(row.message) || isNonChatProcessNotification(row.conversationTitle)
        }
    }

    fun clearAll() { writableDatabase.delete("archive", null, null) }
}

internal data class ParsedChatMessage(
    val text: String,
    val sender: String?,
    val timestamp: Long,
    val stableMessageId: String? = null,
    val timestampReliable: Boolean = true
)
internal data class ParsedNotification(val conversationTitle: String, val isGroup: Boolean, val messages: List<ParsedChatMessage>)

private fun readStableMessageId(bundle: Bundle): String? =
    listOf("message_id", "messageId").firstNotNullOfOrNull { key ->
        when (val value = bundle.get(key)) {
            is String -> value.trim().takeIf(String::isNotEmpty)
            is Number -> value.toString()
            else -> null
        }
    }

private fun messagingStyleMessages(extras: Bundle, key: String): List<ParsedChatMessage> {
    val parcelables = extras.getParcelableArray(key) ?: return emptyList()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        return runCatching {
            Notification.MessagingStyle.Message.getMessagesFromBundleArray(parcelables)
                .mapNotNull { item ->
                    val text = item.text?.toString()?.let(::normalizeText).orEmpty()
                    if (text.isBlank()) return@mapNotNull null
                    val person = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) item.senderPerson?.name?.toString() else item.sender?.toString()
                    ParsedChatMessage(
                        text,
                        person?.let(::normalizeText)?.takeIf(String::isNotBlank),
                        item.timestamp,
                        item.extras?.let(::readStableMessageId),
                        item.timestamp > 0L
                    )
                }
        }.onFailure { Log.w(TAG, "MessagingStyle bundle parsing failed (${it.javaClass.simpleName})") }
            .getOrDefault(emptyList())
    }
    return parcelables.mapNotNull { item ->
        val bundle = item as? Bundle ?: return@mapNotNull null
        val text = bundle.getCharSequence("text")?.toString()?.let(::normalizeText).orEmpty()
        if (text.isBlank()) return@mapNotNull null
        val sender = bundle.getCharSequence("sender")?.toString()
            ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { bundle.getParcelable<android.app.Person>("sender_person")?.name?.toString() }.getOrNull()
            } else null
        val messageTimestamp = bundle.getLong("time", 0L)
        ParsedChatMessage(
            text,
            sender?.let(::normalizeText)?.takeIf(String::isNotBlank),
            messageTimestamp,
            readStableMessageId(bundle),
            messageTimestamp > 0L
        )
    }
}

private val messageCountSummaryPatterns = listOf(
    Regex("""(?iu)^\s*\d+\s+(?:pesan|messages?)\s+(?:baru|new)\s*$"""),
    Regex("""(?iu)^\s*(?:\d+\s+)?(?:new\s+)?messages?(?:\s+from\s+\d+\s+chats?)?\s*$"""),
    Regex("""(?iu)^\s*\d+\s+pesan(?:\s+dari\s+\d+\s+chat)?\s*$"""),
    Regex("""(?iu)^\s*pesan\s+baru\s+dari\s+\d+\s+chat(?:\s+baru)?\s*$"""),
    Regex("""(?iu)^\s*new\s+messages?\s+from\s+\d+\s+chats?\s*$""")
)

internal fun isMessageCountSummary(message: String): Boolean {
    val normalized = normalizeText(message)
    return messageCountSummaryPatterns.any { it.matches(normalized) }
}

private val nonChatProcessPattern = Regex(
    """(?iu)(menghapus\s+obrolan\s+terpilih|deleting\s+(?:selected\s+)?chats?|menghapus\s+(?:chat|percakapan)|deleting\s+conversation)"""
)

internal fun isNonChatProcessNotification(title: String): Boolean =
    nonChatProcessPattern.containsMatchIn(normalizeText(title))

internal fun isArchiveableMessage(title: String, message: String): Boolean =
    message.isNotBlank() && !isMessageCountSummary(message) && !isNonChatProcessNotification(title)

private fun isGenericWhatsAppTitle(title: String): Boolean =
    Regex("""(?iu)^whatsapp(?:\s*\(\d+\))?$""").matches(normalizeConversationTitle(title))

internal fun parseNotification(extras: Bundle, postTime: Long): ParsedNotification {
    val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.let(::normalizeText).orEmpty()
    val explicitConversation = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
        ?.let(::normalizeConversationTitle).orEmpty()
    val styledTitle = explicitConversation.ifBlank { normalizeConversationTitle(title) }

    val seenStableIds = mutableSetOf<String>()
    val styled = (messagingStyleMessages(extras, Notification.EXTRA_HISTORIC_MESSAGES) +
        messagingStyleMessages(extras, Notification.EXTRA_MESSAGES))
        // Preserve identical messages without IDs; occurrence-aware DB fingerprints distinguish
        // separate sends while making a replay of the same notification idempotent.
        .filter { it.stableMessageId?.let(seenStableIds::add) ?: true }
        .sortedBy { it.timestamp }
    if (styled.isNotEmpty()) {
        // EXTRA_TITLE=WhatsApp is an aggregate/system title, not a conversation identity.
        // Do not assign every message in that batch to whichever sender happened to be first.
        if (isGenericWhatsAppTitle(styledTitle)) return ParsedNotification("", false, emptyList())
        val group = explicitConversation.isNotBlank() || styled.any { !it.sender.isNullOrBlank() && !it.sender.equals(title, true) }
        return ParsedNotification(styledTitle, group, styled)
    }

    // Legacy WhatsApp notifications expose only EXTRA_TEXT / EXTRA_BIG_TEXT.
    val body = sequenceOf(
        extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
        extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
    ).filterNotNull().map(::normalizeText).firstOrNull(String::isNotBlank)
    if (body == null || isGenericWhatsAppTitle(styledTitle)) return ParsedNotification("", false, emptyList())
    return ParsedNotification(styledTitle, false, listOf(ParsedChatMessage(body, null, postTime, timestampReliable = false)))
}

internal fun isCallNotification(notification: Notification): Boolean {
    if (notification.category == Notification.CATEGORY_CALL || notification.category == Notification.CATEGORY_MISSED_CALL) return true
    val template = notification.extras?.getCharSequence(Notification.EXTRA_TEMPLATE)?.toString().orEmpty()
    return template.endsWith("Notification\$CallStyle")
}

private const val TAG = "WhatsKrdrxArchive"
private val packageNames = setOf("com.whatsapp", "com.whatsapp.w4b")

/** Accept only identified MessagingStyle conversations or legacy text marked as a message. */
internal fun isChatNotification(notification: Notification, extras: Bundle, parsed: ParsedNotification): Boolean {
    if (parsed.messages.isEmpty() || parsed.conversationTitle.isBlank() || isGenericWhatsAppTitle(parsed.conversationTitle)) return false
    if (isMessageCountSummary(parsed.conversationTitle)) return false
    if (notification.category != null && notification.category != Notification.CATEGORY_MESSAGE) return false
    val hasMessagingStyleMessages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)?.isNotEmpty() == true ||
        extras.getParcelableArray(Notification.EXTRA_HISTORIC_MESSAGES)?.isNotEmpty() == true
    return hasMessagingStyleMessages || notification.category == Notification.CATEGORY_MESSAGE
}

class WhatsAppNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.i(TAG, "Listener connected")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        Log.d(TAG, "Callback package=${sbn.packageName} key=${sbn.key}")
        if (sbn.packageName !in packageNames) {
            Log.d(TAG, "Filtered: unsupported package")
            return
        }
        val notification = sbn.notification ?: run { Log.d(TAG, "Filtered: missing notification"); return }
        val extras = notification.extras ?: run { Log.d(TAG, "Filtered: missing extras"); return }
        val keys = runCatching { extras.keySet().sorted() }.getOrDefault(emptyList())
        Log.d(TAG, "Notification metadata category=${notification.category} extras=$keys")
        if (isCallNotification(notification)) {
            Log.i(TAG, "Filtered call notification by category/template")
            return
        }

        val result = parseNotification(extras, sbn.postTime)
        if (!isChatNotification(notification, extras, result)) {
            Log.i(TAG, "Filtered: no identified chat message payload")
            return
        }
        val group = result.isGroup
        var inserted = 0
        val occurrences = mutableMapOf<Pair<String, String>, Int>()
        try {
            NotificationArchiveDb(applicationContext).use { db ->
                result.messages.forEach { item ->
                    val conversation = result.conversationTitle.ifBlank { item.sender ?: titleFallback(extras) }
                    val author = if (group) item.sender ?: "Pengirim tidak diketahui" else item.sender ?: conversation
                    val occurrenceKey = author to item.text
                    val occurrence = occurrences.getOrDefault(occurrenceKey, 0)
                    occurrences[occurrenceKey] = occurrence + 1
                    val timestamp = item.timestamp.takeIf { it > 0 } ?: sbn.postTime
                    val filterTitle = "${result.conversationTitle} ${titleFallback(extras)}"
                    if (!isArchiveableMessage(filterTitle, item.text)) {
                        Log.i(TAG, "Filtered summary or non-chat process message")
                        return@forEach
                    }
                    val didInsert = db.add(
                        sender = author,
                        message = item.text,
                        time = timestamp,
                        packageName = sbn.packageName,
                        conversationTitle = conversation,
                        stableMessageId = item.stableMessageId,
                        notificationKey = sbn.key,
                        occurrence = occurrence,
                        messageTimestampReliable = item.timestampReliable
                    )

                    if (didInsert) inserted++
                    Log.d(TAG, "SQLite insert result=${if (didInsert) "inserted" else "duplicate-or-empty"} timestamp=$timestamp")
                }
            }
            val conversationId = MessageDigest.getInstance("SHA-256")
                .digest(result.conversationTitle.toByteArray(Charsets.UTF_8)).take(6).joinToString("") { "%02x".format(it) }
            Log.i(TAG, "Parse complete group=$group messages=${result.messages.size} conversationId=$conversationId inserted=$inserted")
        } catch (error: Exception) {
            Log.e(TAG, "SQLite archive failure (${error.javaClass.simpleName}): ${error.message}")
        }
    }

    private fun titleFallback(extras: Bundle): String =
        extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.let(::normalizeText).orEmpty().ifBlank { "Pengirim tidak diketahui" }
}

fun isNotificationAccessEnabled(context: Context): Boolean {
    val expected = ComponentName(context, WhatsAppNotificationListener::class.java).flattenToString()
    val enabled = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners") ?: return false
    return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
}
