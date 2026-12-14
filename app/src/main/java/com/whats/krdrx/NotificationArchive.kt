package com.whats.krdrx

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

data class ArchivedNotification(val id: Long, val sender: String, val message: String, val receivedAt: Long)

class NotificationArchiveDb(context: Context) : SQLiteOpenHelper(context, "whats_krdrx_archive.db", null, 4) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE archive (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            sender TEXT NOT NULL,
            message TEXT NOT NULL,
            received_at INTEGER NOT NULL,
            fingerprint TEXT NOT NULL UNIQUE,
            package_name TEXT NOT NULL DEFAULT ''
        )""")
        db.execSQL("CREATE INDEX idx_archive_recent ON archive(sender,message,package_name,received_at)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Upgrade in place; existing archive records are preserved.
        if (oldVersion < 2) {
            val hasPackageName = db.rawQuery("PRAGMA table_info(archive)", null).use { cursor ->
                val index = cursor.getColumnIndex("name")
                var found = false
                while (cursor.moveToNext()) {
                    if (index >= 0 && cursor.getString(index) == "package_name") {
                        found = true
                        break
                    }
                }
                found
            }
            if (!hasPackageName) db.execSQL("ALTER TABLE archive ADD COLUMN package_name TEXT NOT NULL DEFAULT ''")
        }
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_archive_recent ON archive(sender,message,package_name,received_at)")
    }

    fun add(sender: String, message: String, time: Long, packageName: String) {
        if (message.isBlank()) return
        val safeSender = sender.take(250)
        val safeMessage = message.take(4000)
        val db = writableDatabase
        db.beginTransaction()
        try {
            val duplicate = db.rawQuery(
                """SELECT 1 FROM archive
                   WHERE sender = ? AND message = ? AND package_name = ?
                     AND received_at BETWEEN ? AND ?
                   LIMIT 1""",
                arrayOf(safeSender, safeMessage, packageName, (time - 60_000L).toString(), (time + 2_000L).toString())
            ).use { it.moveToFirst() }
            if (!duplicate) {
                val fingerprint = "$packageName|$time|$safeSender|$safeMessage".hashCode().toString()
                db.execSQL(
                    "INSERT OR IGNORE INTO archive(sender,message,received_at,fingerprint,package_name) VALUES(?,?,?,?,?)",
                    arrayOf(safeSender, safeMessage, time, fingerprint, packageName)
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun all(): List<ArchivedNotification> {
        val rows = mutableListOf<ArchivedNotification>()
        readableDatabase.rawQuery(
            "SELECT id,sender,message,received_at FROM archive ORDER BY received_at DESC LIMIT 500", null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                rows += ArchivedNotification(cursor.getLong(0), cursor.getString(1), cursor.getString(2), cursor.getLong(3))
            }
        }
        return rows.filterNot { row ->
            isNonChatProcessNotification(row.sender, row.message) || isMessageCountSummary(row.message)
        }
    }

    fun clearAll() { writableDatabase.delete("archive", null, null) }
}

private val messageCountSummaryPatterns = listOf(
    Regex("""(?iu)^\s*\d+\s+(?:pesan|messages?)\s+(?:baru|new)\s*$"""),
    Regex("""(?iu)^\s*(?:\d+\s+)?(?:new\s+)?messages?(?:\s+from\s+\d+\s+chats?)?\s*$"""),
    Regex("""(?iu)^\s*\d+\s+pesan(?:\s+dari\s+\d+\s+chat)?\s*$"""),
    Regex("""(?iu)^\s*pesan\s+baru\s+dari\s+\d+\s+chat(?:\s+baru)?\s*$"""),
    Regex("""(?iu)^\s*new\s+messages?\s+from\s+\d+\s+chats?\s*$""")
)

private fun normalizeNotificationText(value: String): String = value.replace(Regex("\\s+"), " ").trim()

private fun normalizeConversationTitle(value: String): String =
    normalizeNotificationText(value)
        .replace(Regex("""(?iu)\s*\(\s*\d+\s+(?:pesan|messages?)\s*\)\s*$"""), "")
        .replace(Regex("""(?iu)\s*[•·-]\s*\d+\s+(?:pesan|messages?)\s*$"""), "")
        .trim()

private fun isGenericWhatsAppTitle(title: String): Boolean =
    Regex("""(?iu)^whatsapp(?:\s*\(\d+\))?$""").matches(normalizeNotificationText(title))

private fun isChatMessageNotification(notification: Notification, extras: Bundle): Boolean =
    notification.category == Notification.CATEGORY_MESSAGE ||
        extras.containsKey(Notification.EXTRA_MESSAGES) ||
        extras.containsKey(Notification.EXTRA_HISTORIC_MESSAGES) ||
        extras.containsKey(Notification.EXTRA_TEXT) ||
        extras.containsKey(Notification.EXTRA_BIG_TEXT)

private fun isMessageCountSummary(message: String): Boolean {
    val normalized = normalizeNotificationText(message)
    return messageCountSummaryPatterns.any { it.matches(normalized) }
}

private val nonChatProcessPattern = Regex(
    """(?iu)(menghapus\s+obrolan\s+terpilih|deleting\s+(?:selected\s+)?chats?|menghapus\s+(?:chat|percakapan)|deleting\s+conversation)"""
)

private fun isNonChatProcessNotification(title: String, message: String): Boolean =
    nonChatProcessPattern.containsMatchIn(normalizeNotificationText("$title $message"))

private data class ParsedChatMessage(val text: String, val sender: String?, val timestamp: Long)

private fun readMessagingStyleMessages(extras: Bundle, key: String): List<ParsedChatMessage> {
    val parcelables = extras.getParcelableArray(key) ?: return emptyList()

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        return runCatching {
            Notification.MessagingStyle.Message.getMessagesFromBundleArray(parcelables)
                .mapNotNull { item ->
                    val text = item.text?.toString()?.let(::normalizeNotificationText).orEmpty()
                    if (text.isBlank()) return@mapNotNull null
                    val sender = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        item.senderPerson?.name?.toString()
                    } else {
                        @Suppress("DEPRECATION")
                        item.sender?.toString()
                    }
                    ParsedChatMessage(text, sender?.let(::normalizeNotificationText), item.timestamp)
                }
        }.getOrDefault(emptyList())
    }

    return parcelables.mapNotNull { parcelable ->
        val bundle = parcelable as? Bundle ?: return@mapNotNull null
        val text = bundle.getCharSequence("text")?.toString()?.let(::normalizeNotificationText).orEmpty()
        if (text.isBlank()) return@mapNotNull null
        val sender = bundle.getCharSequence("sender")?.toString()
            ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { bundle.getParcelable<android.app.Person>("sender_person")?.name?.toString() }.getOrNull()
            } else null
        ParsedChatMessage(text, sender?.let(::normalizeNotificationText), bundle.getLong("time", 0L))
    }
}

private fun extractChatMessage(extras: Bundle): Pair<String, String>? {
    val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        ?.let(::normalizeNotificationText).orEmpty()
    val conversationTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
        ?.let(::normalizeNotificationText)?.takeIf { it.isNotBlank() }
    val displayTitle = normalizeConversationTitle(conversationTitle ?: title)

    val latest = readMessagingStyleMessages(extras, Notification.EXTRA_MESSAGES).maxByOrNull { it.timestamp }
    if (latest != null) {
        val conversation = normalizeConversationTitle(conversationTitle ?: title)
        val isGroup = !conversationTitle.isNullOrBlank() || (latest.sender != null && latest.sender != title)
        val storedSender = conversation.takeIf { it.isNotBlank() } ?: latest.sender ?: return null
        val body = if (isGroup && !latest.sender.isNullOrBlank()) {
            "${latest.sender}: ${latest.text}"
        } else latest.text
        return storedSender to body
    }

    val fallback = sequenceOf(
        extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
        extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
    ).filterNotNull().map(::normalizeNotificationText).firstOrNull { it.isNotBlank() } ?: return null
    return displayTitle.takeIf { it.isNotBlank() && !isGenericWhatsAppTitle(it) }?.let { it to fallback }
}

class WhatsAppNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.i("WhatsKrdrxArchive", "Notification listener connected")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName != "com.whatsapp" && sbn.packageName != "com.whatsapp.w4b") return
        val notification = sbn.notification ?: return
        val extras = notification.extras ?: return

        // Calls are identified by category. FLAG_ONGOING_EVENT is not a reliable
        // discriminator: some WhatsApp/OEM builds also set it on chat notifications.
        if (notification.category == Notification.CATEGORY_CALL ||
            notification.category == Notification.CATEGORY_MISSED_CALL
        ) {
            Log.d("WhatsKrdrxArchive", "Skip call notification: category=${notification.category}")
            return
        }

        val hasMessagePayload = extras.containsKey(Notification.EXTRA_MESSAGES) ||
            extras.containsKey(Notification.EXTRA_HISTORIC_MESSAGES) ||
            extras.containsKey(Notification.EXTRA_TEXT) ||
            extras.containsKey(Notification.EXTRA_BIG_TEXT)
        if (!hasMessagePayload) {
            Log.d("WhatsKrdrxArchive", "Skip without message payload: category=${notification.category}, keys=${extras.keySet()}")
            return
        }

        val parsed = extractChatMessage(extras)
        if (parsed == null) {
            Log.w("WhatsKrdrxArchive", "Message payload exists but parsing failed: title=${extras.getCharSequence(Notification.EXTRA_TITLE)}, keys=${extras.keySet()}")
            return
        }
        val (sender, message) = parsed
        if (sender.isBlank() || isGenericWhatsAppTitle(sender)) {
            Log.d("WhatsKrdrxArchive", "Skip generic/blank sender: '$sender'")
            return
        }
        if (message.isBlank() || isMessageCountSummary(message)) {
            Log.d("WhatsKrdrxArchive", "Skip blank/summary message: '$message'")
            return
        }
        if (isNonChatProcessNotification(sender, message)) {
            Log.d("WhatsKrdrxArchive", "Skip non-chat process notification")
            return
        }

        runCatching {
            NotificationArchiveDb(applicationContext).use {
                it.add(sender, message, sbn.postTime, sbn.packageName)
            }
            Log.i("WhatsKrdrxArchive", "Archived WhatsApp notification: sender='$sender', chars=${message.length}, category=${notification.category}, flags=${notification.flags}")
        }.onFailure { error ->
            Log.e("WhatsKrdrxArchive", "Gagal menyimpan notifikasi WhatsApp ke SQLite", error)
        }
    }
}

fun isNotificationAccessEnabled(context: Context): Boolean {
    val expected = ComponentName(context, WhatsAppNotificationListener::class.java).flattenToString()
    val enabled = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners") ?: return false
    return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
}
