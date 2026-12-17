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

private fun archiveColumns(db: SQLiteDatabase): Set<String> = db.rawQuery("PRAGMA table_info(archive)", null).use { c ->
    val name = c.getColumnIndexOrThrow("name")
    buildSet { while (c.moveToNext()) add(c.getString(name)) }
}

/** Conservative, lossless migration. Existing IDs and fingerprints are immutable archival data. */
private fun migrateToV6(db: SQLiteDatabase, oldVersion: Int) {
    require(db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='archive'", null).use { it.moveToFirst() }) {
        "archive table missing during migration"
    }
    var columns = archiveColumns(db)
    val required = setOf("id", "sender", "message", "received_at", "fingerprint")
    check(columns.containsAll(required)) { "archive missing base columns: ${required - columns}" }
    val hadConversationTitle = "conversation_title" in columns
    if ("package_name" !in columns) db.execSQL("ALTER TABLE archive ADD COLUMN package_name TEXT NOT NULL DEFAULT ''")
    columns = archiveColumns(db)
    val hasConversationColumn = "conversation" in columns
    val hasConversationLineage = hasConversationColumn && oldVersion in 3..4
    if ("conversation_title" !in columns) db.execSQL("ALTER TABLE archive ADD COLUMN conversation_title TEXT NOT NULL DEFAULT ''")
    columns = archiveColumns(db)
    if ("conversation_title_previous" !in columns) db.execSQL("ALTER TABLE archive ADD COLUMN conversation_title_previous TEXT")
    if ("identity_payload" !in columns) db.execSQL("ALTER TABLE archive ADD COLUMN identity_payload TEXT NOT NULL DEFAULT ''")
    if ("dedupe_key" !in columns) db.execSQL("ALTER TABLE archive ADD COLUMN dedupe_key TEXT")
    if ("source_event_key" !in columns) db.execSQL("ALTER TABLE archive ADD COLUMN source_event_key TEXT")
    if ("identity_status" !in columns) db.execSQL("ALTER TABLE archive ADD COLUMN identity_status TEXT NOT NULL DEFAULT 'legacy_unverified'")
    columns = archiveColumns(db)
    check(columns.containsAll(required + setOf("package_name", "conversation_title", "conversation_title_previous", "identity_payload", "dedupe_key", "source_event_key", "identity_status"))) {
        "archive schema incomplete after migration"
    }
    db.execSQL("""CREATE TABLE IF NOT EXISTS archive_migration_conflicts (
        archive_id INTEGER PRIMARY KEY,
        existing_title TEXT NOT NULL,
        candidate_conversation TEXT NOT NULL,
        reason TEXT NOT NULL
    )""")

    val beforeIds = mutableListOf<Long>()
    val beforeFingerprints = mutableMapOf<Long, String>()
    db.rawQuery("SELECT id,fingerprint FROM archive ORDER BY id", null).use { c ->
        while (c.moveToNext()) { beforeIds += c.getLong(0); beforeFingerprints[c.getLong(0)] = c.getString(1) }
    }
    val beforeCount = beforeIds.size
    var filled = 0
    var corrected = 0
    var preservedAmbiguous = 0
    data class LegacyRow(val id: Long, val sender: String, val title: String, val packageName: String, val message: String, val time: Long, val canonical: String)
    val legacyRows = mutableListOf<LegacyRow>()
    db.rawQuery("SELECT id,sender,conversation_title,package_name,message,received_at${if ("conversation" in columns) ",conversation" else ""} FROM archive", null).use { c ->
        while (c.moveToNext()) {
            legacyRows += LegacyRow(c.getLong(0), c.getString(1).orEmpty(), c.getString(2).orEmpty(), c.getString(3).orEmpty(), c.getString(4).orEmpty(), c.getLong(5), if ("conversation" in columns) c.getString(6).orEmpty() else "")
        }
    }
    legacyRows.forEach { row ->
            val id = row.id
            val sender = row.sender
            val title = row.title
            val packageName = row.packageName
            val message = row.message
            val time = row.time
            val canonical = row.canonical
            val v5HasConversationTitle = oldVersion == 5 && hadConversationTitle && hasConversationColumn && canonical.isNotBlank()
            // f20c103 v5 could copy sender into a blank title. This exact v5 shape is evidence;
            // retain the replaced value before correction so the migration is auditable.
            val repairedV5Title = v5HasConversationTitle && title.isNotBlank() && title == sender && title != canonical
            val filledV5BlankTitle = v5HasConversationTitle && title.isBlank()
            val v5TitleConflict = v5HasConversationTitle && title.isNotBlank() && title != canonical && !repairedV5Title
            val provenTitle = hasConversationLineage && canonical.isNotBlank() && (title.isBlank() || title == canonical)
            val titleProven = provenTitle || repairedV5Title || filledV5BlankTitle ||
                (v5HasConversationTitle && title == canonical)
            val finalTitle = when {
                repairedV5Title -> canonical
                filledV5BlankTitle -> canonical
                title.isNotBlank() -> title
                provenTitle -> canonical
                else -> sender
            }
            if (title.isBlank()) {
                db.execSQL("UPDATE archive SET conversation_title=? WHERE id=?", arrayOf(finalTitle, id))
                filled++
            }
            if (repairedV5Title) {
                db.execSQL("UPDATE archive SET conversation_title_previous=?,conversation_title=? WHERE id=?", arrayOf(title, canonical, id))
                corrected++
            }
            if (v5TitleConflict) {
                db.execSQL(
                    "INSERT INTO archive_migration_conflicts(archive_id,existing_title,candidate_conversation,reason) VALUES(?,?,?,?)",
                    arrayOf(id, title, canonical, "v5 title conflicts with conversation and is not the validated sender-copy pattern")
                )
            }
            val uncertain = when {
                v5TitleConflict -> true
                repairedV5Title || titleProven -> false
                oldVersion <= 2 -> false
                else -> true
            }
            if (uncertain && title.isNotBlank()) preservedAmbiguous++
            val payload = listOf(packageName, finalTitle, sender, time.toString(), message).joinToString("\u0000")
            db.execSQL("UPDATE archive SET identity_payload=?,identity_status=? WHERE id=?", arrayOf(payload, if (uncertain) "ambiguous" else "legacy_unverified", id))
    }
    // Inspect legacy keys before neutralizing them; extras in this repository are not a proven ID contract.
    val legacyCollisionGroups = db.rawQuery("SELECT COUNT(*) FROM (SELECT dedupe_key FROM archive WHERE dedupe_key IS NOT NULL GROUP BY dedupe_key HAVING COUNT(*)>1)", null).use { it.moveToFirst(); it.getInt(0) }
    db.execSQL("UPDATE archive SET dedupe_key=NULL, identity_status='ambiguous' WHERE dedupe_key IS NOT NULL")
    // Keys have been checked and all unverified keys neutralized; the partial index is safe.
    db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_archive_dedupe_key ON archive(dedupe_key) WHERE dedupe_key IS NOT NULL")
    db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_archive_source_event_key ON archive(source_event_key) WHERE source_event_key IS NOT NULL")
    db.execSQL("DROP INDEX IF EXISTS idx_archive_recent")
    db.execSQL("CREATE INDEX idx_archive_recent ON archive(conversation_title,received_at)")

    val afterIds = mutableListOf<Long>()
    var fingerprintChanges = 0
    db.rawQuery("SELECT id,fingerprint FROM archive ORDER BY id", null).use { c ->
        while (c.moveToNext()) {
            val id = c.getLong(0); afterIds += id
            if (beforeFingerprints[id] != c.getString(1)) fingerprintChanges++
        }
    }
    check(beforeCount == afterIds.size) { "archive migration changed row count: $beforeCount -> ${afterIds.size}" }
    check(beforeIds == afterIds) { "archive migration changed the exact row ID set" }
    check(fingerprintChanges == 0) { "archive migration changed $fingerprintChanges fingerprints" }
    val nullKeys = db.rawQuery("SELECT COUNT(*) FROM archive WHERE dedupe_key IS NULL", null).use { it.moveToFirst(); it.getInt(0) }
    val collisionGroups = db.rawQuery("SELECT COUNT(*) FROM (SELECT dedupe_key FROM archive WHERE dedupe_key IS NOT NULL GROUP BY dedupe_key HAVING COUNT(*)>1)", null).use { it.moveToFirst(); it.getInt(0) }
    val statuses = mutableMapOf<String, Int>()
    db.rawQuery("SELECT identity_status,COUNT(*) FROM archive GROUP BY identity_status", null).use { c -> while (c.moveToNext()) statuses[c.getString(0)] = c.getInt(1) }
    check(collisionGroups == 0) { "dedupe key collisions remain: $collisionGroups" }
    check(nullKeys == afterIds.size) { "unverified rows unexpectedly have keys" }
    check(statuses.keys.all { it in setOf("verified", "legacy_unverified", "ambiguous") }) { "unexpected identity statuses: $statuses" }
    Log.i(TAG, "v6 migration audit rows=$beforeCount->${afterIds.size} filledTitles=$filled correctedTitles=$corrected preservedAmbiguous=$preservedAmbiguous fingerprintChanges=$fingerprintChanges statuses=$statuses nullKeys=$nullKeys legacyCollisionGroups=$legacyCollisionGroups collisionGroups=$collisionGroups")
}

data class ArchivedNotification(
    val id: Long,
    val sender: String,
    val message: String,
    val receivedAt: Long,
    val conversationTitle: String = sender,
    val sourceEventKey: String? = null
)

/** Stable grouping key for notification titles that include changing unread counts. */
internal fun normalizeConversationTitle(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFKC)
        .replace(Regex("\\p{Cf}"), "")
        .replace(Regex("[\\p{Z}\\s]+"), " ")
        .replace(Regex("""(?iu)\s*(?:\(\s*\d+\s+(?:(?:baru|new)\s+)?(?:pesan|messages?)(?:\s+(?:baru|new))?\s*\)|(?:[\u2022\u00B7-]\s*)?\d+\s+(?:(?:baru|new)\s+)?(?:pesan|messages?)(?:\s+(?:baru|new))?)\s*$"""), "")
        .trim()

private fun normalizeText(value: String): String = value.replace(Regex("\\s+"), " ").trim()

class NotificationArchiveDb(context: Context) : SQLiteOpenHelper(context, "whats_krdrx_archive.db", null, 8) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE archive (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            sender TEXT NOT NULL,
            message TEXT NOT NULL,
            received_at INTEGER NOT NULL,
            fingerprint TEXT NOT NULL UNIQUE,
            package_name TEXT NOT NULL DEFAULT '',
            conversation_title TEXT NOT NULL DEFAULT '',
            identity_payload TEXT NOT NULL DEFAULT '',
            dedupe_key TEXT,
            source_event_key TEXT,
            conversation_title_previous TEXT,
            identity_status TEXT NOT NULL DEFAULT 'legacy_unverified',
            deleted_at INTEGER
        )""")
        db.execSQL("""CREATE TABLE archive_migration_conflicts (
            archive_id INTEGER PRIMARY KEY,
            existing_title TEXT NOT NULL,
            candidate_conversation TEXT NOT NULL,
            reason TEXT NOT NULL
        )""")
        db.execSQL("CREATE INDEX idx_archive_recent ON archive(conversation_title,received_at)")
        db.execSQL("CREATE UNIQUE INDEX idx_archive_dedupe_key ON archive(dedupe_key) WHERE dedupe_key IS NOT NULL")
        db.execSQL("CREATE UNIQUE INDEX idx_archive_source_event_key ON archive(source_event_key) WHERE source_event_key IS NOT NULL")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        migrateToV6(db, oldVersion)
        if (oldVersion < 8 && "deleted_at" !in archiveColumns(db)) db.execSQL("ALTER TABLE archive ADD COLUMN deleted_at INTEGER")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_archive_deleted_at ON archive(deleted_at)")
    }

    /** Stores an individual author and a separate, stable conversation label. */
    fun add(
        sender: String,
        message: String,
        time: Long,
        packageName: String,
        conversationTitle: String = sender,
        notificationKey: String? = null,
        stableMessageId: String? = null
    ): Boolean {
        if (message.isBlank()) return false
        val safeSender = sender.take(250).ifBlank { "Pengirim tidak diketahui" }
        val safeMessage = message.take(4000)
        val safeConversation = normalizeConversationTitle(conversationTitle).take(250).ifBlank { safeSender }
        // Generic extras and notification metadata do not prove a stable, unique source ID.
        // Preserve every delivery until that contract is established; never infer identity from text/time.
        val identityPayload = listOf(packageName, safeConversation, safeSender, time.toString(), safeMessage)
            .joinToString("\u0000")
        val fingerprint = MessageDigest.getInstance("SHA-256")
            .digest((identityPayload + "\u0000" + java.util.UUID.randomUUID()).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        // Deduplicate the same message across notification updates, including group batches
        // where Android changes the notification key or unread-count suffix.
        // Different timestamps or stable message IDs remain distinct.
        val eventIdentity = if (!stableMessageId.isNullOrBlank()) {
            listOf(packageName, safeConversation, "message_id", stableMessageId.trim())
        } else {
            listOf(packageName, safeConversation, "message", safeSender, time.toString(), safeMessage)
        }
        val sourceEventKey = eventIdentity?.let { identity ->
            MessageDigest.getInstance("SHA-256")
                .digest(identity.joinToString("\u0000").toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
        val values = android.content.ContentValues().apply {
            put("sender", safeSender)
            put("message", safeMessage)
            put("received_at", time)
            put("fingerprint", fingerprint)
            put("package_name", packageName)
            put("conversation_title", safeConversation)
            put("identity_payload", identityPayload)
            putNull("dedupe_key")
            if (sourceEventKey == null) putNull("source_event_key") else put("source_event_key", sourceEventKey)
            put("identity_status", "ambiguous")
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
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
            "SELECT id,sender,message,received_at,COALESCE(NULLIF(conversation_title,''),sender),source_event_key FROM archive WHERE deleted_at IS NULL ORDER BY received_at DESC LIMIT 500", null
        ).use { cursor ->
            while (cursor.moveToNext()) rows += ArchivedNotification(
                cursor.getLong(0), cursor.getString(1), cursor.getString(2), cursor.getLong(3),
                cursor.getString(4), cursor.getString(5)
            )
        }
        // Hide legacy duplicates at read time without deleting or rewriting archive rows.
        val visibleRows = rows.filterNot { row ->
            isMessageCountSummary(row.message) || isNonChatProcessNotification(row.conversationTitle)
        }
        fun legacySignature(row: ArchivedNotification): String = listOf(
            normalizeConversationTitle(row.conversationTitle),
            normalizeText(row.sender),
            normalizeText(row.message),
            row.receivedAt.toString()
        ).joinToString("\u0000")

        // Keep every distinct verified source event, even when two messages have identical
        // content and timestamps. A legacy row matching one of these events is hidden.
        val keyedRows = visibleRows.filter { !it.sourceEventKey.isNullOrBlank() }
            .distinctBy { it.sourceEventKey }
        val keyedSignatures = keyedRows.mapTo(mutableSetOf(), ::legacySignature)
        val legacyRows = visibleRows.filter { it.sourceEventKey.isNullOrBlank() }
            .filter { legacySignature(it) !in keyedSignatures }
            .distinctBy(::legacySignature)
        val visibleIds = (keyedRows + legacyRows).mapTo(mutableSetOf()) { it.id }
        return visibleRows.filter { it.id in visibleIds }
    }

    fun moveToTrash(ids: Collection<Long>): Int {
        if (ids.isEmpty()) return 0
        val marks = ids.joinToString(",") { "?" }
        val values = android.content.ContentValues().apply { put("deleted_at", System.currentTimeMillis()) }
        return writableDatabase.update("archive", values, "id IN ($marks) AND deleted_at IS NULL", ids.map { it.toString() }.toTypedArray())
    }

    fun moveConversationToTrash(title: String): Int {
        val values = android.content.ContentValues().apply { put("deleted_at", System.currentTimeMillis()) }
        return writableDatabase.update("archive", values, "conversation_title=? AND deleted_at IS NULL", arrayOf(title))
    }

    fun restoreFromTrash(ids: Collection<Long>): Int {
        if (ids.isEmpty()) return 0
        val marks = ids.joinToString(",") { "?" }
        val values = android.content.ContentValues().apply { putNull("deleted_at") }
        return writableDatabase.update("archive", values, "id IN ($marks) AND deleted_at IS NOT NULL", ids.map { it.toString() }.toTypedArray())
    }

    fun trash(): List<ArchivedNotification> {
        purgeExpiredTrash()
        val rows = mutableListOf<ArchivedNotification>()
        readableDatabase.rawQuery("SELECT id,sender,message,received_at,COALESCE(NULLIF(conversation_title,''),sender),source_event_key FROM archive WHERE deleted_at IS NOT NULL ORDER BY deleted_at DESC", null).use { c ->
            while (c.moveToNext()) rows += ArchivedNotification(c.getLong(0), c.getString(1), c.getString(2), c.getLong(3), c.getString(4), c.getString(5))
        }
        return rows
    }

    fun purgeExpiredTrash(now: Long = System.currentTimeMillis()): Int {
        val cutoff = now - 7L * 24 * 60 * 60 * 1000
        val expired = mutableListOf<Long>()
        writableDatabase.rawQuery("SELECT id FROM archive WHERE deleted_at IS NOT NULL AND deleted_at<=?", arrayOf(cutoff.toString())).use { c -> while (c.moveToNext()) expired += c.getLong(0) }
        if (expired.isEmpty()) return 0
        val marks = expired.joinToString(",") { "?" }
        val args = expired.map { it.toString() }.toTypedArray()
        writableDatabase.delete("archive_migration_conflicts", "archive_id IN ($marks)", args)
        return writableDatabase.delete("archive", "id IN ($marks)", args)
    }

    fun deleteForever(ids: Collection<Long>): Int {
        if (ids.isEmpty()) return 0
        val marks = ids.joinToString(",") { "?" }
        val args = ids.map { it.toString() }.toTypedArray()
        writableDatabase.delete("archive_migration_conflicts", "archive_id IN ($marks)", args)
        return writableDatabase.delete("archive", "id IN ($marks) AND deleted_at IS NOT NULL", args)
    }

    fun clearAll() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("archive", null, null)
            db.delete("archive_migration_conflicts", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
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
        // Keep messages without stable IDs. The database deduplicates callback replays
        // using stable message IDs or a notification-scoped content/timestamp identity.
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

internal fun isGroupSummaryNotification(notification: Notification): Boolean =
    notification.flags and Notification.FLAG_GROUP_SUMMARY != 0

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
        if (isGroupSummaryNotification(notification)) {
            Log.i(TAG, "Filtered group summary notification")
            return
        }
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
        try {
            NotificationArchiveDb(applicationContext).use { db ->
                result.messages.forEach { item ->
                    val conversation = result.conversationTitle.ifBlank { item.sender ?: titleFallback(extras) }
                    val author = if (group) item.sender ?: "Pengirim tidak diketahui" else item.sender ?: conversation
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
                        notificationKey = sbn.key,
                        stableMessageId = item.stableMessageId
                    )

                    if (didInsert) inserted++
                    Log.d(TAG, "SQLite insert result=${if (didInsert) "inserted" else "duplicate"} timestamp=$timestamp notificationKey=${sbn.key}")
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
