package com.whats.krdrx

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

data class ArchivedNotification(
    val id: Long,
    val conversation: String,
    val sender: String,
    val message: String,
    val receivedAt: Long
)

/**
 * WhatsApp group child notifications can use a title such as:
 * "Group name (6 pesan): ~ Sender".
 * Store the conversation and sender separately so Folder biasa can nest
 * sender folders under the parent group folder.
 */
private fun splitArchiveTitle(title: String): Pair<String, String> {
    val cleanTitle = title.trim().ifBlank { "WhatsApp" }
    // WhatsApp may format group child titles with or without "~":
    // "Group (2 pesan): Sender" or "Group: ~ Sender".
    val match = Regex(
        """^(.+?)(?:\s*\(\d+\s+pesan\))?:\s*(?:~\s*)?(.+)$""",
        RegexOption.IGNORE_CASE
    ).matchEntire(cleanTitle)

    val conversation = match?.groupValues?.getOrNull(1)?.trim().orEmpty()
    val sender = match?.groupValues?.getOrNull(2)?.trim().orEmpty()
    return if (conversation.isNotBlank() && sender.isNotBlank()) {
        conversation to sender
    } else {
        cleanTitle to cleanTitle
    }
}

class NotificationArchiveDb(context: Context) : SQLiteOpenHelper(context, "whats_krdrx_archive.db", null, 4) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE archive (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            sender TEXT NOT NULL,
            message TEXT NOT NULL,
            received_at INTEGER NOT NULL,
            fingerprint TEXT NOT NULL UNIQUE,
            package_name TEXT NOT NULL DEFAULT '',
            conversation TEXT NOT NULL DEFAULT ''
        )""")
        db.execSQL("CREATE INDEX idx_archive_recent ON archive(conversation,sender,received_at)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE archive ADD COLUMN package_name TEXT NOT NULL DEFAULT ''")
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE archive ADD COLUMN conversation TEXT NOT NULL DEFAULT ''")
            db.rawQuery("SELECT id,sender FROM archive", null).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    val oldTitle = cursor.getString(1)
                    val (conversation, sender) = splitArchiveTitle(oldTitle)
                    db.execSQL(
                        "UPDATE archive SET conversation = ?, sender = ? WHERE id = ?",
                        arrayOf(conversation, sender, id)
                    )
                }
            }
            db.execSQL("DROP INDEX IF EXISTS idx_archive_recent")
            db.execSQL("CREATE INDEX idx_archive_recent ON archive(conversation,sender,received_at)")
        }
        if (oldVersion < 4) {
            // Repair v3 rows where WhatsApp used "Group (N pesan): Sender"
            // without the tilde. Rows already split correctly remain unchanged.
            db.rawQuery("SELECT id,conversation FROM archive", null).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    val oldConversation = cursor.getString(1)
                    val (conversation, sender) = splitArchiveTitle(oldConversation)
                    if (conversation != oldConversation && sender.isNotBlank()) {
                        db.execSQL(
                            "UPDATE archive SET conversation = ?, sender = ? WHERE id = ?",
                            arrayOf(conversation, sender, id)
                        )
                    }
                }
            }
            db.execSQL("DROP INDEX IF EXISTS idx_archive_recent")
            db.execSQL("CREATE INDEX idx_archive_recent ON archive(conversation,sender,received_at)")
        }
    }

    fun add(title: String, message: String, time: Long, packageName: String) {
        if (message.isBlank()) return
        val (conversation, sender) = splitArchiveTitle(title.take(250))
        val safeSender = sender.take(250)
        val safeConversation = conversation.take(250)
        val safeMessage = message.take(4000)
        val db = writableDatabase
        db.beginTransaction()
        try {
            // WhatsApp can repost/update the same notification several times.
            // Suppress identical sender + body events arriving within 60 seconds.
            val duplicate = db.rawQuery(
                """SELECT 1 FROM archive
                   WHERE sender = ? AND conversation = ? AND message = ? AND package_name = ?
                     AND received_at BETWEEN ? AND ?
                   LIMIT 1""",
                arrayOf(safeSender, safeConversation, safeMessage, packageName, (time - 60_000L).toString(), (time + 2_000L).toString())
            ).use { it.moveToFirst() }
            if (!duplicate) {
                val fingerprint = "$packageName|$time|$safeConversation|$safeSender|$safeMessage".hashCode().toString()
                db.execSQL(
                    "INSERT OR IGNORE INTO archive(sender,message,received_at,fingerprint,package_name,conversation) VALUES(?,?,?,?,?,?)",
                    arrayOf(safeSender, safeMessage, time, fingerprint, packageName, safeConversation)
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
            "SELECT id,conversation,sender,message,received_at FROM archive ORDER BY received_at DESC", null
        ).use { c ->
            while (c.moveToNext()) {
                rows += ArchivedNotification(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4))
            }
        }
        return rows
    }

    fun clearAll() { writableDatabase.delete("archive", null, null) }
}

private fun isChatMessageNotification(notification: Notification, title: String, message: String): Boolean {
    val extras = notification.extras ?: return false
    if (notification.category == Notification.CATEGORY_CALL) return false
    if ((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0) return false
    if (extras.getBoolean("android.isGroupSummary", false)) return false

    val titleText = title.trim()
    val bodyText = message.trim()
    val activityPattern = Regex(
        """(?i)\\b(panggilan|telepon|video call|panggilan video|berdering|memanggil|ringing|calling|ongoing call|missed call|panggilan tak terjawab|panggilan tidak terjawab)\\b"""
    )
    val summaryPattern = Regex(
        """(?i)^\\s*\\d+\\s+(pesan baru|messages? new|new messages?)\\s*$"""
    )
    if (activityPattern.containsMatchIn(titleText) || activityPattern.containsMatchIn(bodyText)) return false
    if (summaryPattern.matches(bodyText)) return false
    if (titleText.equals("WhatsApp", ignoreCase = true) || titleText.equals("WhatsApp Business", ignoreCase = true)) return false

    return bodyText.isNotBlank()
}

class WhatsAppNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName != "com.whatsapp" && sbn.packageName != "com.whatsapp.w4b") return
        val notification = sbn.notification ?: return
        val extras = notification.extras ?: return
        val sender = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.takeIf { it.isNotBlank() } ?: return
        val message = sequenceOf(
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        ).filterNotNull().firstOrNull { it.isNotBlank() } ?: return
        if (!isChatMessageNotification(notification, sender, message)) return
        runCatching {
            NotificationArchiveDb(applicationContext).use { it.add(sender, message, sbn.postTime, sbn.packageName) }
        }
    }
}

fun isNotificationAccessEnabled(context: Context): Boolean {
    val expected = ComponentName(context, WhatsAppNotificationListener::class.java).flattenToString()
    val enabled = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners") ?: return false
    return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
}
