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
                    stableMessageId = item.stableMessageId,
                    messageTimestampReliable = item.timestampReliable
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
                    stableMessageId = item.stableMessageId,
                    messageTimestampReliable = item.timestampReliable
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

    @Test fun unreadCountVariantsShareStableGroupIdentity() {
        assertEquals(normalizeConversationTitle("Test apk"), normalizeConversationTitle("Test apk (2 pesan)"))
        assertEquals(normalizeConversationTitle("Test apk"), normalizeConversationTitle("Test apk (3 messages)"))
    }

    @Test fun duplicateDeliveryIsIdempotentAndRowsCanBeRetrievedByConversation() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        NotificationArchiveDb(context).use { db ->
            assertTrue(db.add("Rina", "Hai", 100L, "com.whatsapp", "Test apk (2 pesan)"))
            assertFalse(db.add("Rina", "Hai", 100L, "com.whatsapp", "Test apk (2 pesan)"))
            assertTrue(db.add("Rina", "Hai", 100L, "com.whatsapp", "Test apk (2 pesan)", occurrence = 1))
            assertTrue(db.add("Rina", "Hai", 101L, "com.whatsapp", "Test apk (2 pesan)"))
            assertTrue(db.add("Doni", "Pagi", 200L, "com.whatsapp", "Test apk (3 pesan)"))
            val rows = db.all()
            assertEquals(4, rows.size)
            assertEquals(setOf("Rina", "Doni"), rows.map { it.sender }.toSet())
            assertEquals(setOf("Test apk"), rows.map { normalizeConversationTitle(it.conversationTitle) }.toSet())
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun sameNotificationUpdateWithDifferentPostTimeDoesNotDuplicate() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        NotificationArchiveDb(context).use { db ->
            assertTrue(db.add(
                sender = "Rina", message = "Hai", time = 120_000L, packageName = "com.whatsapp",
                conversationTitle = "Project group", notificationKey = "stable-notification-key",
                occurrence = 0, messageTimestampReliable = false
            ))
            assertFalse(db.add(
                sender = "Rina", message = "Hai", time = 180_000L, packageName = "com.whatsapp",
                conversationTitle = "Project group", notificationKey = "stable-notification-key",
                occurrence = 0, messageTimestampReliable = false
            ))
            assertEquals(1, db.all().size)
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

    @Test fun severalMessagesInBatchUseStableOccurrencesAndReplayIdempotently() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        val batch = listOf("Pertama", "Kedua", "Sama", "Sama")
        NotificationArchiveDb(context).use { db ->
            val occurrences = mutableMapOf<Pair<String, String>, Int>()
            batch.forEach { body ->
                val key = "Rina" to body
                val occurrence = occurrences.getOrDefault(key, 0)
                occurrences[key] = occurrence + 1
                assertTrue(db.add(
                    sender = "Rina", message = body, time = 120_000L, packageName = "com.whatsapp",
                    conversationTitle = "Project group", notificationKey = "group-key",
                    occurrence = occurrence, messageTimestampReliable = false
                ))
            }
            val replayOccurrences = mutableMapOf<Pair<String, String>, Int>()
            batch.forEach { body ->
                val key = "Rina" to body
                val occurrence = replayOccurrences.getOrDefault(key, 0)
                replayOccurrences[key] = occurrence + 1
                assertFalse(db.add(
                    sender = "Rina", message = body, time = 180_000L, packageName = "com.whatsapp",
                    conversationTitle = "Project group", notificationKey = "group-key",
                    occurrence = occurrence, messageTimestampReliable = false
                ))
            }
            assertEquals(4, db.all().size)
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun resentHistoricalBatchDoesNotRepeatRows() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        NotificationArchiveDb(context).use { db ->
            assertTrue(db.add(
                sender = "Rina", message = "Awal", time = 120_000L, packageName = "com.whatsapp",
                conversationTitle = "Project group", notificationKey = "group-key",
                occurrence = 0, messageTimestampReliable = false
            ))
            assertTrue(db.add(
                sender = "Doni", message = "Lanjut", time = 120_000L, packageName = "com.whatsapp",
                conversationTitle = "Project group", notificationKey = "group-key",
                occurrence = 0, messageTimestampReliable = false
            ))
            // The same historic messages in a later callback have a new postTime but identical identities.
            assertFalse(db.add(
                sender = "Rina", message = "Awal", time = 180_000L, packageName = "com.whatsapp",
                conversationTitle = "Project group", notificationKey = "group-key",
                occurrence = 0, messageTimestampReliable = false
            ))
            assertFalse(db.add(
                sender = "Doni", message = "Lanjut", time = 180_000L, packageName = "com.whatsapp",
                conversationTitle = "Project group", notificationKey = "group-key",
                occurrence = 0, messageTimestampReliable = false
            ))
            assertEquals(2, db.all().size)
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun sameNotificationKeyWithDifferentMessageContentStoresBoth() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        NotificationArchiveDb(context).use { db ->
            assertTrue(db.add(
                sender = "Rina", message = "Pesan satu", time = 120_000L, packageName = "com.whatsapp",
                conversationTitle = "Project group", notificationKey = "group-key",
                occurrence = 0, messageTimestampReliable = false
            ))
            assertTrue(db.add(
                sender = "Rina", message = "Pesan dua", time = 180_000L, packageName = "com.whatsapp",
                conversationTitle = "Project group", notificationKey = "group-key",
                occurrence = 0, messageTimestampReliable = false
            ))
            assertEquals(2, db.all().size)
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun stableMessageIdsDeduplicateSameIdAndKeepDifferentIdsInSameConversation() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        NotificationArchiveDb(context).use { db ->
            assertTrue(db.add("Rina", "Hai", 100L, "com.whatsapp", "Project group", stableMessageId = "message-42"))
            assertFalse(db.add("Rina", "Hai", 140L, "com.whatsapp", "Project group", stableMessageId = "message-42"))
            assertTrue(db.add("Rina", "Hai", 100L, "com.whatsapp", "Project group", stableMessageId = "message-43"))
            assertEquals(2, db.all().size)
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }

    @Test fun previousVersionFiveFingerprintMatchesWhenCallbackAddsStableId() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("whats_krdrx_archive.db")
        NotificationArchiveDb(context).use { db ->
            val packageName = "com.whatsapp"
            val conversation = "Project group"
            val sender = "Rina"
            val message = "Hai"
            val time = 100L
            val oldInput = "$packageName\u0000$conversation\u0000$sender\u0000$time\u0000$message"
            val oldFingerprint = java.security.MessageDigest.getInstance("SHA-256")
                .digest(oldInput.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
            val values = android.content.ContentValues().apply {
                put("sender", sender)
                put("message", message)
                put("received_at", time)
                put("fingerprint", oldFingerprint)
                put("package_name", packageName)
                put("conversation_title", conversation)
            }
            assertTrue(db.writableDatabase.insert("archive", null, values) != -1L)
            assertFalse(db.add(
                sender, message, time, packageName, conversation, stableMessageId = "message-42"
            ))
            assertEquals(1, db.all().size)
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
        }
        context.deleteDatabase("whats_krdrx_archive.db")
    }
}
