package com.whats.krdrx

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

data class ArchivedNotification(
    val id: Long,
    val sender: String,
    val message: String,
    val receivedAt: Long
)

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
        // Upgrade in place. Never drop/recreate the archive table: existing records must survive.
        if (oldVersion < 2) {
            val hasPackageName = db.rawQuery(
                "PRAGMA table_info(archive)", null
            ).use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                var found = false
                while (cursor.moveToNext()) {
                    if (nameIndex >= 0 && cursor.getString(nameIndex) == "package_name") {
                        found = true
                        break
                    }
                }
                found
            }
            if (!hasPackageName) {
                db.execSQL("ALTER TABLE archive ADD COLUMN package_name TEXT NOT NULL DEFAULT ''")
            }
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
            // WhatsApp can repost/update the same notification several times.
            // Suppress identical sender + body events arriving within 60 seconds.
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
        ).use { c ->
            while (c.moveToNext()) rows += ArchivedNotification(c.getLong(0), c.getString(1), c.getString(2), c.getLong(3))
        }
        // Sembunyikan notifikasi non-chat yang telanjur tersimpan pada versi sebelumnya.
        return rows.filterNot { row ->
            isNonChatProcessNotification(row.sender, row.message) ||
                isMessageCountSummary(row.message)
        }
    }

    fun clearAll() { writableDatabase.delete("archive", null, null) }
}

private val callStatusPattern = Regex(
    """(?iu)(panggilan|telepon|video\s*call|berdering|memanggil|ringing|calling|missed\s*call)"""
)

private val messageCountSummaryPatterns = listOf(
    Regex("""(?iu)^\s*\d+\s+(?:pesan|messages?)\s+(?:baru|new)\s*$"""),
    Regex("""(?iu)^\s*(?:\d+\s+)?(?:new\s+)?messages?(?:\s+from\s+\d+\s+chats?)?\s*$"""),
    Regex("""(?iu)^\s*\d+\s+pesan(?:\s+dari\s+\d+\s+chat)?\s*$""")
    ,Regex("""(?iu)^\s*pesan\s+baru\s+dari\s+\d+\s+chat(?:\s+baru)?\s*$""")
    ,Regex("""(?iu)^\s*new\s+messages?\s+from\s+\d+\s+chats?\s*$""")
)

private fun normalizeNotificationText(value: String): String =
    value.replace(Regex("\\s+"), " ").trim()

private fun isGenericWhatsAppTitle(title: String): Boolean =
    Regex("""(?iu)^whatsapp(?:\s*\(\d+\))?$""")
        .matches(normalizeNotificationText(title))

private fun isChatMessageNotification(notification: Notification, extras: android.os.Bundle): Boolean {
    // Terima notifikasi yang diklasifikasikan Android sebagai pesan atau memakai MessagingStyle.
    return notification.category == Notification.CATEGORY_MESSAGE ||
        extras.containsKey(Notification.EXTRA_MESSAGES) ||
        extras.containsKey(Notification.EXTRA_HISTORIC_MESSAGES)
}

private fun isMessageCountSummary(message: String): Boolean {
    val normalized = normalizeNotificationText(message)
    return messageCountSummaryPatterns.any { it.matches(normalized) }
}

private fun isCallStatusNotification(title: String, message: String): Boolean {
    val combined = normalizeNotificationText("$title $message")
    return callStatusPattern.containsMatchIn(combined)
}

private val nonChatProcessPattern = Regex(
    """(?iu)(menghapus\s+obrolan\s+terpilih|deleting\s+(?:selected\s+)?chats?|menghapus\s+(?:chat|percakapan)|deleting\s+conversation)"""
)

private fun isNonChatProcessNotification(title: String, message: String): Boolean {
    val combined = normalizeNotificationText("$title $message")
    return nonChatProcessPattern.containsMatchIn(combined)
}

class WhatsAppNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        // Hanya proses notifikasi dari WhatsApp pribadi atau WhatsApp Business.
        if (sbn.packageName != "com.whatsapp" && sbn.packageName != "com.whatsapp.w4b") return

        val notification = sbn.notification ?: return
        val extras = notification.extras ?: return

        // Arsip hanya menerima notifikasi yang dikenali sebagai pesan chat.
        if (!isChatMessageNotification(notification, extras)) return

        // Tolak kategori panggilan, notifikasi ongoing, dan ringkasan grup Android.
        if (notification.category == Notification.CATEGORY_CALL ||
            notification.category == Notification.CATEGORY_MISSED_CALL
        ) return
        if ((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0) return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        // Judul harus mengidentifikasi pengirim/grup, bukan judul aplikasi generik.
        val sender = extras.getCharSequence(Notification.EXTRA_TITLE)
            ?.toString()
            ?.let(::normalizeNotificationText)
            ?.takeIf { it.isNotBlank() }
            ?: return
        if (isGenericWhatsAppTitle(sender)) return

        // Ambil isi notifikasi, bukan teks subteks/status aplikasi.
        val message = sequenceOf(
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        ).filterNotNull()
            .map(::normalizeNotificationText)
            .firstOrNull { it.isNotBlank() }
            ?: return

        // Tolak status panggilan dan ringkasan jumlah pesan sebelum menyentuh SQLite.
        if (isCallStatusNotification(sender, message)) return
        if (isMessageCountSummary(message)) return
        // Tolak notifikasi proses penghapusan obrolan; bukan isi percakapan.
        if (isNonChatProcessNotification(sender, message)) return

        runCatching {
            NotificationArchiveDb(applicationContext).use {
                it.add(sender, message, sbn.postTime, sbn.packageName)
            }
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
