package com.whats.krdrx

import android.app.Notification
import android.app.Person
import android.os.Bundle
import android.database.sqlite.SQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class NotificationArchiveTest {
    private fun queryCount(db: SQLiteDatabase, sql: String): Int =
        db.rawQuery(sql, null).use { it.moveToFirst(); it.getInt(0) }

    private fun message(text: String, sender: String, timestamp: Long): Bundle = Bundle().apply {
        putCharSequence("text", text)
        putLong("time", timestamp)
        putParcelable("sender_person", Person.Builder().setName(sender).build())
    }

    @Test fun individualAndLegacyMessageParse() {
        val styled = Bundle().apply {
            putCharSequence(Notification.EXTRA_TITLE, "Ayu")
            putParcelableArray(Notification.EXTRA_MESSAGES, arrayOf(message("Halo", "Ayu", 100L)))
        }
        val parsed = parseNotification(styled, 200L)
        assertFalse(parsed.isGroup)
        assertEquals("Ayu", parsed.conversationTitle)
        assertEquals("Halo", parsed.messages.single().text)

        val legacy = Bundle().apply {
            putCharSequence(Notification.EXTRA_TITLE, "Budi")
            putCharSequence(Notification.EXTRA_TEXT, "I am calling you back")
        }
        assertEquals("I am calling you back", parseNotification(legacy, 300L).messages.single().text)
    }

    @Test fun groupRetainsAuthorsAndParsesAllStyleMessages() {
        val extras = Bundle().apply {
            putCharSequence(Notification.EXTRA_TITLE, "Test apk")
            putCharSequence(Notification.EXTRA_CONVERSATION_TITLE, "Test apk (2 pesan)")
            putParcelableArray(Notification.EXTRA_HISTORIC_MESSAGES, arrayOf(message("Pertama", "Rina", 100L)))
            putParcelableArray(Notification.EXTRA_MESSAGES, arrayOf(message("Kedua", "Doni", 200L)))
        }
        val parsed = parseNotification(extras, 300L)
        assertTrue(parsed.isGroup)
        assertEquals("Test apk", parsed.conversationTitle)
        assertEquals(listOf("Rina", "Doni"), parsed.messages.map { it.sender })
        assertEquals(listOf("Pertama", "Kedua"), parsed.messages.map { it.text })
    }

    @Test
    @Config(sdk = [28])
    fun genericIdExtraDoesNotCollapseDifferentMessagesInSameConversation() {
        val first = message("Pertama", "Rina", 100L).apply { putString("id", "shared-thread-id") }
        val second = message("Kedua", "Rina", 200L).apply { putString("id", "shared-thread-id") }
        val parsed = parseNotification(Bundle().apply {
            putCharSequence(Notification.EXTRA_TITLE, "Project group")
            putCharSequence(Notification.EXTRA_CONVERSATION_TITLE, "Project group")
            putParcelableArray(Notification.EXTRA_MESSAGES, arrayOf(first, second))
        }, 300L)

        assertEquals(2, parsed.messages.size)
        assertEquals(listOf(null, null), parsed.messages.map { it.stableMessageId })
        assertEquals(listOf("Pertama", "Kedua"), parsed.messages.map { it.text })

        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        val db = NotificationArchiveDb(context)
        try {
            parsed.messages.forEach { item ->
                assertTrue(db.add(
                    sender = item.sender ?: "Pengirim tidak diketahui",
                    message = item.text,
                    time = item.timestamp,
                    packageName = "com.whatsapp",
                    conversationTitle = parsed.conversationTitle,
                    stableMessageId = item.stableMessageId
                ))
            }
            assertEquals(2, db.all().size)
        } finally {
            db.close()
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test
    @Config(sdk = [28])
    fun explicitMessageIdKeysAreRecognizedAndDistinct() {
        val first = message("Sama", "Rina", 100L).apply { putString("message_id", "message-one") }
        val second = message("Sama", "Rina", 100L).apply { putString("messageId", "message-two") }
        val parsed = parseNotification(Bundle().apply {
            putCharSequence(Notification.EXTRA_TITLE, "Project group")
            putCharSequence(Notification.EXTRA_CONVERSATION_TITLE, "Project group")
            putParcelableArray(Notification.EXTRA_MESSAGES, arrayOf(first, second))
        }, 200L)

        assertEquals(listOf("message-one", "message-two"), parsed.messages.map { it.stableMessageId })
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        val db = NotificationArchiveDb(context)
        try {
            parsed.messages.forEach { item ->
                assertTrue(db.add(
                    sender = item.sender ?: "Pengirim tidak diketahui",
                    message = item.text,
                    time = item.timestamp,
                    packageName = "com.whatsapp",
                    conversationTitle = parsed.conversationTitle,
                    stableMessageId = item.stableMessageId
                ))
            }
            assertEquals(2, db.all().size)
        } finally {
            db.close()
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test
    @Config(sdk = [28])
    fun legacyBundleReadsSenderPerson() {
        val extras = Bundle().apply {
            putCharSequence(Notification.EXTRA_TITLE, "Project group")
            putCharSequence(Notification.EXTRA_CONVERSATION_TITLE, "Project group")
            putParcelableArray(Notification.EXTRA_MESSAGES, arrayOf(message("Halo", "Rina", 100L)))
        }
        val parsed = parseNotification(extras, 200L)
        assertEquals("Project group", parsed.conversationTitle)
        assertTrue(parsed.isGroup)
        assertEquals("Rina", parsed.messages.single().sender)
    }

    @Test fun missingMessageTimestampIsMarkedForNotificationScopedFallback() {
        val extras = Bundle().apply {
            putCharSequence(Notification.EXTRA_TITLE, "Project group")
            putParcelableArray(Notification.EXTRA_MESSAGES, arrayOf(message("Halo", "Rina", 0L)))
        }
        val parsed = parseNotification(extras, 200L)
        assertFalse(parsed.messages.single().timestampReliable)
    }

    @Test fun aggregateWithoutConversationIdentityIsRejected() {
        val extras = Bundle().apply {
            putCharSequence(Notification.EXTRA_TITLE, "WhatsApp")
            putParcelableArray(Notification.EXTRA_MESSAGES, arrayOf(message("Halo", "Rina", 100L)))
        }
        val parsed = parseNotification(extras, 200L)
        assertTrue(parsed.messages.isEmpty())
        val notification = Notification.Builder(RuntimeEnvironment.getApplication())
            .setCategory(Notification.CATEGORY_MESSAGE)
            .build()
        assertFalse(isChatNotification(notification, extras, parsed))
    }

    @Test fun genericSystemNotificationIsNotAChatCandidate() {
        val extras = Bundle().apply {
            putCharSequence(Notification.EXTRA_TITLE, "WhatsApp")
            putCharSequence(Notification.EXTRA_TEXT, "Backup completed")
        }
        val notification = Notification.Builder(RuntimeEnvironment.getApplication())
            .setCategory(Notification.CATEGORY_STATUS)
            .addExtras(extras)
            .build()
        val parsed = parseNotification(extras, 200L)
        assertFalse(isChatNotification(notification, extras, parsed))
    }

    @Test fun nonMessageSystemCategoryIsRejectedEvenWithMessagingExtras() {
        val extras = Bundle().apply {
            putCharSequence(Notification.EXTRA_TITLE, "Backup status")
            putParcelableArray(Notification.EXTRA_MESSAGES, arrayOf(message("Finished", "System", 100L)))
        }
        val notification = Notification.Builder(RuntimeEnvironment.getApplication())
            .setCategory(Notification.CATEGORY_STATUS)
            .build()
        val parsed = parseNotification(extras, 200L)
        assertFalse(isChatNotification(notification, extras, parsed))
    }

    @Test fun missingExtrasProduceNoMessages() {
        assertTrue(parseNotification(Bundle(), 300L).messages.isEmpty())
    }

    @Test fun callMetadataFiltersCallsButTextDoesNot() {
        val context = RuntimeEnvironment.getApplication()
        val call = Notification.Builder(context).setCategory(Notification.CATEGORY_CALL).build()
        val missedCall = Notification.Builder(context).setCategory(Notification.CATEGORY_MISSED_CALL).build()
        val callStyle = Notification.Builder(context).addExtras(Bundle().apply {
            putCharSequence(Notification.EXTRA_TEMPLATE, "android.app.Notification\$CallStyle")
        }).build()
        val ordinary = Notification.Builder(context).setCategory(Notification.CATEGORY_MESSAGE).build()
        assertTrue(isCallNotification(call))
        assertTrue(isCallNotification(missedCall))
        assertTrue(isCallNotification(callStyle))
        assertFalse(isCallNotification(ordinary))
        val parsed = parseNotification(Bundle().apply {
            putCharSequence(Notification.EXTRA_TITLE, "Ayu")
            putCharSequence(Notification.EXTRA_TEXT, "Please call me after work")
        }, 300L)
        assertEquals("Please call me after work", parsed.messages.single().text)
    }

    @Test fun summaryAndChatDeletionMessagesAreRejectedBeforeArchive() {
        assertFalse(isArchiveableMessage("WhatsApp", "2 pesan baru"))
        assertFalse(isArchiveableMessage("WhatsApp", "New messages from 3 chats"))
        assertFalse(isArchiveableMessage("Menghapus obrolan terpilih", "Notifikasi sistem"))
        assertFalse(isArchiveableMessage("Deleting selected chats", "System notification"))
        assertTrue(isArchiveableMessage("Project group", "Pesan baru tentang rapat"))
    }

    @Test fun userMessageContainingChatDeletionPhraseIsArchived() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        val body = "Saya sedang menghapus chat lama"
        assertTrue(isArchiveableMessage("Project group", body))

        val db = NotificationArchiveDb(context)
        try {
            assertTrue(db.add("Rina", body, 123L, "com.whatsapp", "Project group"))
            assertEquals(body, db.all().single().message)
        } finally {
            db.close()
            context.deleteDatabase("whats_krdrx_archive.db")
        }
    }

    @Test fun WhatsAppSystemChatDeletionNotificationIsRejected() {
        val context = RuntimeEnvironment.getApplication()
        val extras = Bundle().apply {
            putCharSequence(Notification.EXTRA_TITLE, "WhatsApp")
            putCharSequence(Notification.EXTRA_TEXT, "Menghapus obrolan terpilih")
        }
        val notification = Notification.Builder(context)
            .setCategory(Notification.CATEGORY_STATUS)
            .addExtras(extras)
            .build()
        val parsed = parseNotification(extras, 200L)

        assertFalse(isChatNotification(notification, extras, parsed))
        assertFalse(isArchiveableMessage("Menghapus obrolan terpilih", "Notifikasi sistem"))
    }

    @Test fun unreadCountSuffixWithNewIsRemovedFromConversationFolderName() {
        assertEquals("Project group", normalizeConversationTitle("Project group (8 pesan baru)"))
        assertEquals("Project group", normalizeConversationTitle("Project group (2 messages new)"))
        assertEquals("Project group", normalizeConversationTitle("Project group • 8 pesan baru"))
        assertEquals("Project group", normalizeConversationTitle("Project group 8 pesan baru"))
    }

    @Test fun duplicateGroupMessageIsDeduplicatedAcrossNotificationUpdatesAndTitleCounts() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        NotificationArchiveDb(context).use { db ->
            assertTrue(db.add(
                sender = "Rina", message = "Rapat dimulai", time = 1_700_000_000_000L,
                packageName = "com.whatsapp", conversationTitle = "Project group (2 pesan baru)",
                notificationKey = "group-notification-v1"
            ))
            assertFalse(db.add(
                sender = "Rina", message = "Rapat dimulai", time = 1_700_000_000_000L,
                packageName = "com.whatsapp", conversationTitle = "Project group (8 pesan baru)",
                notificationKey = "group-notification-v2"
            ))
            assertEquals(1, db.all().size)
            assertEquals("Project group", db.all().single().conversationTitle)
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun legacyExactDuplicateRowsAreHiddenButNotDeleted() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        NotificationArchiveDb(context).use { db ->
            assertTrue(db.add("Rina", "Halo", 500L, "com.whatsapp", "Project group"))
            val values = android.content.ContentValues().apply {
                put("sender", "Rina")
                put("message", "Halo")
                put("received_at", 500L)
                put("fingerprint", "legacy-duplicate-fingerprint")
                put("package_name", "com.whatsapp")
                put("conversation_title", "Project group")
                put("identity_payload", "legacy")
                putNull("dedupe_key")
                putNull("source_event_key")
                put("identity_status", "ambiguous")
            }
            assertTrue(db.writableDatabase.insert("archive", null, values) != -1L)
            assertEquals(2, queryCount(db.writableDatabase, "SELECT COUNT(*) FROM archive"))
            assertEquals(1, db.all().size)
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun groupSummaryNotificationsAreRecognizedForEarlyFiltering() {
        val summary = Notification.Builder(RuntimeEnvironment.getApplication())
            .setGroup("whatsapp-group")
            .setGroupSummary(true)
            .build()
        val child = Notification.Builder(RuntimeEnvironment.getApplication())
            .setGroup("whatsapp-group")
            .build()
        assertTrue(isGroupSummaryNotification(summary))
        assertFalse(isGroupSummaryNotification(child))
    }

    @Test fun unreadCountVariantsShareStableGroupIdentity() {
        assertEquals(normalizeConversationTitle("Test apk"), normalizeConversationTitle("Test apk (2 pesan)"))
        assertEquals(normalizeConversationTitle("Test apk"), normalizeConversationTitle("Test apk (3 messages)"))
    }

    @Test fun repeatedCallbackForSameNotificationMessageIsInsertedOnlyOnce() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        NotificationArchiveDb(context).use { db ->
            assertTrue(db.add(
                sender = "Rina", message = "Hai", time = 100L, packageName = "com.whatsapp",
                conversationTitle = "Project group", notificationKey = "wa-key-1"
            ))
            assertFalse(db.add(
                sender = "Rina", message = "Hai", time = 100L, packageName = "com.whatsapp",
                conversationTitle = "Project group", notificationKey = "wa-key-1"
            ))
            assertEquals(1, db.all().size)
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun newIdenticalMessageWithDifferentTimestampIsRetainedForSameNotification() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        NotificationArchiveDb(context).use { db ->
            assertTrue(db.add(
                sender = "Rina", message = "Hai", time = 100L, packageName = "com.whatsapp",
                conversationTitle = "Project group", notificationKey = "wa-key-1"
            ))
            assertTrue(db.add(
                sender = "Rina", message = "Hai", time = 200L, packageName = "com.whatsapp",
                conversationTitle = "Project group", notificationKey = "wa-key-1"
            ))
            assertEquals(2, db.all().size)
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun stableMessageIdDeduplicatesReplayButKeepsDifferentMessageIds() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        NotificationArchiveDb(context).use { db ->
            assertTrue(db.add(
                sender = "Rina", message = "Hai", time = 100L, packageName = "com.whatsapp",
                conversationTitle = "Project group", notificationKey = "wa-key-1", stableMessageId = "msg-1"
            ))
            assertFalse(db.add(
                sender = "Rina", message = "Hai", time = 150L, packageName = "com.whatsapp",
                conversationTitle = "Project group", notificationKey = "wa-key-updated", stableMessageId = "msg-1"
            ))
            assertTrue(db.add(
                sender = "Rina", message = "Hai", time = 100L, packageName = "com.whatsapp",
                conversationTitle = "Project group", notificationKey = "wa-key-1", stableMessageId = "msg-2"
            ))
            assertEquals(2, db.all().size)
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun callbackReplaysAreDeduplicatedWithoutVerifiedMessageId() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        NotificationArchiveDb(context).use { db ->
            assertTrue(db.add("Rina", "Hai", 100L, "com.whatsapp", "Test apk (2 pesan)"))
            assertFalse(db.add("Rina", "Hai", 100L, "com.whatsapp", "Test apk (2 pesan)"))
            assertFalse(db.add("Rina", "Hai", 100L, "com.whatsapp", "Test apk (2 pesan)"))
            assertTrue(db.add("Rina", "Hai", 101L, "com.whatsapp", "Test apk (2 pesan)"))
            assertTrue(db.add("Doni", "Pagi", 200L, "com.whatsapp", "Test apk (3 pesan)"))
            val rows = db.all()
            assertEquals(3, rows.size)
            assertEquals(3, queryCount(db.writableDatabase, "SELECT COUNT(*) FROM archive WHERE dedupe_key IS NULL"))
            assertEquals(3, queryCount(db.writableDatabase, "SELECT COUNT(*) FROM archive WHERE identity_status='ambiguous'"))
            assertEquals(0, queryCount(db.writableDatabase, "SELECT COUNT(*) FROM archive WHERE identity_status NOT IN ('verified','legacy_unverified','ambiguous')"))
            assertEquals(setOf("Rina", "Doni"), rows.map { it.sender }.toSet())
            assertEquals(setOf("Test apk"), rows.map { normalizeConversationTitle(it.conversationTitle) }.toSet())
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun sameNotificationUpdateIsNotDeduplicatedWithoutVerifiedIdentity() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        NotificationArchiveDb(context).use { db ->
            assertTrue(db.add(
                sender = "Rina", message = "Hai", time = 120_000L, packageName = "com.whatsapp",
                conversationTitle = "Project group"
            ))
            assertTrue(db.add(
                sender = "Rina", message = "Hai", time = 180_000L, packageName = "com.whatsapp",
                conversationTitle = "Project group"
            ))
            assertEquals(2, db.all().size)
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun identicalMessagesWithDifferentReliableTimestampsAreBothSaved() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        NotificationArchiveDb(context).use { db ->
            assertTrue(db.add("Rina", "Hai", 120_000L, "com.whatsapp", "Project group"))
            assertTrue(db.add(
                sender = "Rina", message = "Hai", time = 120_500L, packageName = "com.whatsapp",
                conversationTitle = "Project group"
            ))
            assertEquals(2, db.all().size)
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun severalMessagesInBatchAndCallbackReplayArePreservedWithoutVerifiedIdentity() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        val batch = listOf("Pertama", "Kedua", "Sama", "Sama")
        NotificationArchiveDb(context).use { db ->
            batch.forEachIndexed { index, body ->
                assertEquals(index != 3, db.add(
                    sender = "Rina", message = body, time = 120_000L, packageName = "com.whatsapp",
                    conversationTitle = "Project group"
                ))
            }
            batch.forEachIndexed { index, body ->
                assertEquals(index != 3, db.add(
                    sender = "Rina", message = body, time = 180_000L, packageName = "com.whatsapp",
                    conversationTitle = "Project group"
                ))
            }
            assertEquals(6, db.all().size)
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun resentHistoricalBatchPreservesRowsWithoutVerifiedIdentity() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        NotificationArchiveDb(context).use { db ->
            assertTrue(db.add(
                sender = "Rina", message = "Awal", time = 120_000L, packageName = "com.whatsapp",
                conversationTitle = "Project group"
            ))
            assertTrue(db.add(
                sender = "Doni", message = "Lanjut", time = 120_000L, packageName = "com.whatsapp",
                conversationTitle = "Project group"
            ))
            // The same historic messages in a later callback are retained absent a proven identity contract.
            assertTrue(db.add(
                sender = "Rina", message = "Awal", time = 180_000L, packageName = "com.whatsapp",
                conversationTitle = "Project group"
            ))
            assertTrue(db.add(
                sender = "Doni", message = "Lanjut", time = 180_000L, packageName = "com.whatsapp",
                conversationTitle = "Project group"
            ))
            assertEquals(4, db.all().size)
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun sameNotificationKeyWithDifferentMessageContentStoresBoth() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        NotificationArchiveDb(context).use { db ->
            assertTrue(db.add(
                sender = "Rina", message = "Pesan satu", time = 120_000L, packageName = "com.whatsapp",
                conversationTitle = "Project group", notificationKey = "wa-notification-1"
            ))
            assertTrue(db.add(
                sender = "Rina", message = "Pesan dua", time = 180_000L, packageName = "com.whatsapp",
                conversationTitle = "Project group", notificationKey = "wa-notification-1"
            ))
            assertEquals(2, db.all().size)
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun addsWithoutStableIdsDeduplicateExactSameTimestampEvents() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        NotificationArchiveDb(context).use { db ->
            assertTrue(db.add("Rina", "Hai", 100L, "com.whatsapp", "Project group"))
            assertTrue(db.add("Rina", "Hai", 140L, "com.whatsapp", "Project group"))
            assertFalse(db.add("Rina", "Hai", 100L, "com.whatsapp", "Project group"))
            assertEquals(2, db.all().size)
            assertEquals(2, queryCount(db.writableDatabase, "SELECT COUNT(*) FROM archive WHERE identity_status='ambiguous' AND dedupe_key IS NULL"))
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun clearAllMovesArchiveToTrashAndPreservesMigrationConflicts() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        NotificationArchiveDb(context).use { db ->
            assertTrue(db.add("Rina", "Hai", 100L, "com.whatsapp", "Project group"))
            val raw = db.writableDatabase
            raw.execSQL(
                "INSERT INTO archive_migration_conflicts(archive_id,existing_title,candidate_conversation,reason) VALUES(1,'Old','New','test')"
            )
            db.clearAll()
            assertEquals(1, queryCount(raw, "SELECT COUNT(*) FROM archive"))
            assertEquals(1, queryCount(raw, "SELECT COUNT(*) FROM archive WHERE deleted_at IS NOT NULL"))
            assertEquals(1, queryCount(raw, "SELECT COUNT(*) FROM archive_migration_conflicts"))
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun v5UpgradePreservesEveryRowIdAndFingerprint() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        val legacy = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("whats_krdrx_archive.db"), null)
        legacy.execSQL("""CREATE TABLE archive (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            sender TEXT NOT NULL,
            message TEXT NOT NULL,
            received_at INTEGER NOT NULL,
            fingerprint TEXT NOT NULL UNIQUE,
            package_name TEXT NOT NULL DEFAULT '',
            conversation_title TEXT NOT NULL DEFAULT ''
        )""")
        legacy.execSQL("INSERT INTO archive(id,sender,message,received_at,fingerprint,package_name,conversation_title) VALUES(2,'A','one',10,'historic-fp-a','pkg','Folder A')")
        legacy.execSQL("INSERT INTO archive(id,sender,message,received_at,fingerprint,package_name,conversation_title) VALUES(7,'B','two',20,'historic-fp-b','pkg','Folder B')")
        legacy.execSQL("INSERT INTO archive(id,sender,message,received_at,fingerprint,package_name,conversation_title) VALUES(12,'C','three',30,'historic-fp-c','pkg','Folder C')")
        legacy.version = 5
        val before = mutableListOf<Pair<Long, String>>()
        legacy.rawQuery("SELECT id,fingerprint FROM archive ORDER BY id", null).use { c -> while (c.moveToNext()) before += c.getLong(0) to c.getString(1) }
        val beforeCount = queryCount(legacy, "SELECT COUNT(*) FROM archive")
        legacy.close()

        NotificationArchiveDb(context).use { db ->
            val after = mutableListOf<Pair<Long, String>>()
            db.readableDatabase.rawQuery("SELECT id,fingerprint FROM archive ORDER BY id", null).use { c -> while (c.moveToNext()) after += c.getLong(0) to c.getString(1) }
            assertEquals(beforeCount, queryCount(db.readableDatabase, "SELECT COUNT(*) FROM archive"))
            assertEquals(before, after)
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun upgradeAddsConversationLabelAndPreservesExistingRows() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        val legacy = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("whats_krdrx_archive.db"), null)
        legacy.execSQL("""CREATE TABLE archive (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            sender TEXT NOT NULL,
            message TEXT NOT NULL,
            received_at INTEGER NOT NULL,
            fingerprint TEXT NOT NULL UNIQUE,
            package_name TEXT NOT NULL DEFAULT ''
        )""")
        legacy.execSQL("INSERT INTO archive(sender,message,received_at,fingerprint,package_name) VALUES('Old group','Kept',123,'old-row','com.whatsapp')")
        legacy.version = 4
        legacy.close()

        NotificationArchiveDb(context).use { db ->
            val row = db.all().single()
            assertEquals("Old group", row.sender)
            assertEquals("Kept", row.message)
            assertEquals("Old group", row.conversationTitle)
            assertEquals(1, queryCount(db.writableDatabase, "SELECT COUNT(*) FROM archive WHERE identity_status='ambiguous' AND dedupe_key IS NULL"))
            assertEquals(0, queryCount(db.writableDatabase, "SELECT COUNT(*) FROM archive WHERE fingerprint!='old-row'"))
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun v6UpgradeAddsNotificationEventKeyWithoutChangingArchivedRows() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        val legacy = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("whats_krdrx_archive.db"), null)
        legacy.execSQL("""CREATE TABLE archive (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            sender TEXT NOT NULL,
            message TEXT NOT NULL,
            received_at INTEGER NOT NULL,
            fingerprint TEXT NOT NULL UNIQUE,
            package_name TEXT NOT NULL DEFAULT '',
            conversation_title TEXT NOT NULL DEFAULT '',
            identity_payload TEXT NOT NULL DEFAULT '',
            dedupe_key TEXT,
            conversation_title_previous TEXT,
            identity_status TEXT NOT NULL DEFAULT 'legacy_unverified'
        )""")
        legacy.execSQL("INSERT INTO archive(id,sender,message,received_at,fingerprint,package_name,conversation_title) VALUES(9,'Rina','Pesan lama',123,'v6-fingerprint','com.whatsapp','Project group')")
        legacy.version = 6
        legacy.close()

        NotificationArchiveDb(context).use { db ->
            val raw = db.readableDatabase
            val columns = raw.rawQuery("PRAGMA table_info(archive)", null).use { cursor ->
                buildSet { while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("name"))) }
            }
            assertTrue(columns.contains("source_event_key"))
            assertEquals(1, queryCount(raw, "SELECT COUNT(*) FROM archive"))
            assertEquals(9L, raw.rawQuery("SELECT id FROM archive", null).use { it.moveToFirst(); it.getLong(0) })
            assertEquals("v6-fingerprint", raw.rawQuery("SELECT fingerprint FROM archive", null).use { it.moveToFirst(); it.getString(0) })
            assertEquals(1, queryCount(raw, "SELECT COUNT(*) FROM archive WHERE source_event_key IS NULL"))
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun migrationPreservesIdsAndFingerprintsAcrossAllHistoricalSchemas() {
        val context = RuntimeEnvironment.getApplication()
        for (version in 1..5) {
            context.deleteDatabase("whats_krdrx_archive.db")
            val legacy = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("whats_krdrx_archive.db"), null)
            val conv = version == 3 || version == 4
            val title = version == 5
            val hasPackage = version >= 2
            val extra = buildString {
                if (hasPackage) append(", package_name TEXT NOT NULL DEFAULT ''")
                if (conv) append(", conversation TEXT NOT NULL DEFAULT ''")
                if (title) append(", conversation_title TEXT NOT NULL DEFAULT ''")
            }
            legacy.execSQL("CREATE TABLE archive (id INTEGER PRIMARY KEY AUTOINCREMENT, sender TEXT NOT NULL, message TEXT NOT NULL, received_at INTEGER NOT NULL, fingerprint TEXT NOT NULL UNIQUE$extra)")
            val insertColumns = buildList {
                add("sender"); add("message"); add("received_at"); add("fingerprint")
                if (hasPackage) add("package_name")
                if (conv) add("conversation")
                if (title) add("conversation_title")
            }
            val values = buildList {
                add("'Author'"); add("'Original body'"); add("123"); add("'historic-fp-$version'")
                if (hasPackage) add("'com.whatsapp'")
                if (conv) add("'Canonical group'")
                if (title) add("'Legacy folder'")
            }
            legacy.execSQL("INSERT INTO archive(${insertColumns.joinToString(",")}) VALUES(${values.joinToString(",")})")
            legacy.version = version
            legacy.close()
            NotificationArchiveDb(context).use { db ->
                val raw = db.readableDatabase
                assertEquals("version=$version id", 1L, raw.rawQuery("SELECT id FROM archive", null).use { it.moveToFirst(); it.getLong(0) })
                assertEquals("version=$version fingerprint", "historic-fp-$version", raw.rawQuery("SELECT fingerprint FROM archive", null).use { it.moveToFirst(); it.getString(0) })
                assertEquals("version=$version payload row", 1, queryCount(raw, "SELECT COUNT(*) FROM archive"))
                assertEquals("version=$version identity", 1, queryCount(raw, "SELECT COUNT(*) FROM archive WHERE identity_payload!='' AND dedupe_key IS NULL"))
                if ((version == 3 || version == 4) && conv) {
                    assertEquals("Canonical group", db.all().single().conversationTitle)
                    assertEquals(0, queryCount(raw, "SELECT COUNT(*) FROM archive WHERE identity_status='ambiguous'"))
                } else if (version == 5) {
                    assertEquals("Legacy folder", db.all().single().conversationTitle)
                    assertEquals(1, queryCount(raw, "SELECT COUNT(*) FROM archive WHERE identity_status='ambiguous'"))
                } else {
                    assertEquals("Author", db.all().single().conversationTitle)
                    assertEquals(1, queryCount(raw, "SELECT COUNT(*) FROM archive WHERE identity_status='legacy_unverified'"))
                }
            }
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun v5WithConversationRepairsCopiedSenderTitleAndPreservesPreviousValue() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        val legacy = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("whats_krdrx_archive.db"), null)
        legacy.execSQL("CREATE TABLE archive (id INTEGER PRIMARY KEY AUTOINCREMENT, sender TEXT NOT NULL, message TEXT NOT NULL, received_at INTEGER NOT NULL, fingerprint TEXT NOT NULL UNIQUE, package_name TEXT NOT NULL DEFAULT '', conversation TEXT NOT NULL DEFAULT '', conversation_title TEXT NOT NULL DEFAULT '')")
        legacy.execSQL("INSERT INTO archive(sender,message,received_at,fingerprint,package_name,conversation,conversation_title) VALUES('Rina','Kept',123,'old-fp','com.whatsapp','Project group','Rina')")
        legacy.version = 5
        legacy.close()
        NotificationArchiveDb(context).use { db ->
            val raw = db.readableDatabase
            assertEquals("Project group", db.all().single().conversationTitle)
            assertEquals("Rina", raw.rawQuery("SELECT conversation_title_previous FROM archive WHERE id=1", null).use { it.moveToFirst(); it.getString(0) })
            assertEquals("old-fp", raw.rawQuery("SELECT fingerprint FROM archive WHERE id=1", null).use { it.moveToFirst(); it.getString(0) })
            assertEquals(1, queryCount(raw, "SELECT COUNT(*) FROM archive WHERE identity_status='legacy_unverified' AND dedupe_key IS NULL"))
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun v5WithConversationAndBlankTitleFillsFromConversationWithoutDisplacedValue() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        val legacy = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("whats_krdrx_archive.db"), null)
        legacy.execSQL("CREATE TABLE archive (id INTEGER PRIMARY KEY AUTOINCREMENT, sender TEXT NOT NULL, message TEXT NOT NULL, received_at INTEGER NOT NULL, fingerprint TEXT NOT NULL UNIQUE, package_name TEXT NOT NULL DEFAULT '', conversation TEXT NOT NULL DEFAULT '', conversation_title TEXT NOT NULL DEFAULT '')")
        legacy.execSQL("INSERT INTO archive(id,sender,message,received_at,fingerprint,package_name,conversation,conversation_title) VALUES(7,'Rina','Kept',123,'old-blank-fp','com.whatsapp','Project group','')")
        legacy.version = 5
        legacy.close()
        NotificationArchiveDb(context).use { db ->
            val raw = db.readableDatabase
            assertEquals("Project group", db.all().single().conversationTitle)
            assertEquals(7L, raw.rawQuery("SELECT id FROM archive", null).use { it.moveToFirst(); it.getLong(0) })
            assertEquals("old-blank-fp", raw.rawQuery("SELECT fingerprint FROM archive", null).use { it.moveToFirst(); it.getString(0) })
            assertEquals(1, queryCount(raw, "SELECT COUNT(*) FROM archive WHERE conversation_title_previous IS NULL AND identity_status='legacy_unverified' AND dedupe_key IS NULL"))
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun v5ConflictingNonblankTitleIsPreservedAndAuditedAsAmbiguous() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        val legacy = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("whats_krdrx_archive.db"), null)
        legacy.execSQL("CREATE TABLE archive (id INTEGER PRIMARY KEY AUTOINCREMENT, sender TEXT NOT NULL, message TEXT NOT NULL, received_at INTEGER NOT NULL, fingerprint TEXT NOT NULL UNIQUE, package_name TEXT NOT NULL DEFAULT '', conversation TEXT NOT NULL DEFAULT '', conversation_title TEXT NOT NULL DEFAULT '')")
        legacy.execSQL("INSERT INTO archive(id,sender,message,received_at,fingerprint,package_name,conversation,conversation_title) VALUES(9,'Rina','Kept',123,'conflict-fp','com.whatsapp','Project group','User folder')")
        legacy.version = 5
        legacy.close()

        NotificationArchiveDb(context).use { db ->
            val raw = db.readableDatabase
            assertEquals(1, queryCount(raw, "SELECT COUNT(*) FROM archive WHERE id=9 AND conversation='Project group' AND conversation_title='User folder' AND fingerprint='conflict-fp' AND identity_status='ambiguous'"))
            assertEquals(1, queryCount(raw, "SELECT COUNT(*) FROM archive_migration_conflicts WHERE archive_id=9 AND existing_title='User folder' AND candidate_conversation='Project group' AND reason='v5 title conflicts with conversation and is not the validated sender-copy pattern'"))
            assertEquals(1, queryCount(raw, "SELECT COUNT(*) FROM archive"))
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun collidingUntrustedKeysAreNeutralizedWithoutDeletingRows() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        val legacy = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("whats_krdrx_archive.db"), null)
        legacy.execSQL("CREATE TABLE archive (id INTEGER PRIMARY KEY AUTOINCREMENT, sender TEXT NOT NULL, message TEXT NOT NULL, received_at INTEGER NOT NULL, fingerprint TEXT NOT NULL UNIQUE, package_name TEXT NOT NULL DEFAULT '', conversation_title TEXT NOT NULL DEFAULT '', dedupe_key TEXT)")
        legacy.execSQL("INSERT INTO archive(sender,message,received_at,fingerprint,package_name,conversation_title,dedupe_key) VALUES('A','one',1,'fp-a','pkg','Group','untrusted')")
        legacy.execSQL("INSERT INTO archive(sender,message,received_at,fingerprint,package_name,conversation_title,dedupe_key) VALUES('A','two',2,'fp-b','pkg','Group','untrusted')")
        legacy.version = 5
        legacy.close()
        NotificationArchiveDb(context).use { db ->
            val raw = db.readableDatabase
            assertEquals(2, queryCount(raw, "SELECT COUNT(*) FROM archive"))
            assertEquals(setOf(1L, 2L), raw.rawQuery("SELECT id FROM archive ORDER BY id", null).use { c -> buildSet { while (c.moveToNext()) add(c.getLong(0)) } })
            assertEquals(2, queryCount(raw, "SELECT COUNT(*) FROM archive WHERE dedupe_key IS NULL AND identity_status='ambiguous'"))
            assertEquals(0, queryCount(raw, "SELECT COUNT(*) FROM archive WHERE fingerprint NOT IN ('fp-a','fp-b')"))
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun migrationFailureAfterAlterAndBackfillStartsRollsBackEntireUpgrade() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        val legacy = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("whats_krdrx_archive.db"), null)
        legacy.execSQL("""CREATE TABLE archive (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            sender TEXT NOT NULL,
            message TEXT NOT NULL,
            received_at INTEGER NOT NULL,
            fingerprint TEXT NOT NULL UNIQUE,
            package_name TEXT NOT NULL DEFAULT '',
            conversation_title TEXT NOT NULL DEFAULT ''
        )""")
        legacy.execSQL("INSERT INTO archive(id,sender,message,received_at,fingerprint,package_name,conversation_title) VALUES(17,'Original sender','Original body',321,'rollback-fp','pkg','')")
        legacy.execSQL("CREATE TRIGGER fail_archive_migration BEFORE UPDATE ON archive BEGIN SELECT RAISE(ABORT,'forced migration failure'); END")
        legacy.version = 5
        legacy.close()

        val helper = NotificationArchiveDb(context)
        var failed = false
        try {
            helper.writableDatabase.close()
        } catch (_: RuntimeException) {
            failed = true
        } finally {
            helper.close()
        }
        assertTrue("trigger must abort migration after its ALTER/backfill work begins", failed)

        val check = SQLiteDatabase.openDatabase(context.getDatabasePath("whats_krdrx_archive.db").path, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            assertEquals(5, check.version)
            val columns = check.rawQuery("PRAGMA table_info(archive)", null).use { c ->
                val name = c.getColumnIndexOrThrow("name")
                buildSet { while (c.moveToNext()) add(c.getString(name)) }
            }
            assertEquals(setOf("id", "sender", "message", "received_at", "fingerprint", "package_name", "conversation_title"), columns)
            assertEquals(1, queryCount(check, "SELECT COUNT(*) FROM archive"))
            assertEquals(1, queryCount(check, "SELECT COUNT(*) FROM archive WHERE id=17 AND sender='Original sender' AND message='Original body' AND received_at=321 AND fingerprint='rollback-fp' AND package_name='pkg' AND conversation_title=''"))
            assertEquals(1, queryCount(check, "SELECT COUNT(*) FROM sqlite_master WHERE type='trigger' AND name='fail_archive_migration'"))
            assertEquals(0, queryCount(check, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='archive_migration_conflicts'"))
        } finally {
            check.close()
            context.deleteDatabase("whats_krdrx_archive.db")
        }
    }
    @Test fun archiveTrashRestorePermanentDeleteAndExpiry() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        NotificationArchiveDb(context).use { db ->
            assertTrue(db.add("Ayu", "Pesan satu", 100L, "com.whatsapp", "Grup A"))
            assertTrue(db.add("Budi", "Pesan dua", 200L, "com.whatsapp", "Grup A"))
            val ids = db.all().map { it.id }
            assertEquals(2, ids.size)

            assertEquals(2, db.moveToTrash(ids))
            assertTrue(db.all().isEmpty())
            assertEquals(2, db.trash().size)

            assertEquals(1, db.restoreFromTrash(listOf(ids.first())))
            assertEquals(1, db.all().size)
            assertEquals(1, db.trash().size)

            assertEquals(1, db.deleteForever(listOf(ids.last())))
            assertTrue(db.trash().isEmpty())

            val activeId = db.all().single().id
            assertEquals(1, db.moveToTrash(listOf(activeId)))
            val eightDaysLater = System.currentTimeMillis() + 8L * 24 * 60 * 60 * 1000
            assertEquals(1, db.purgeExpiredTrash(eightDaysLater))
            assertTrue(db.all().isEmpty())
            assertTrue(db.trash().isEmpty())
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

}
