package com.hamseda.walkie.data.msg

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The v1 schema as Room itself generates it: the same entity classes the
 * app shipped in v1 (the v1→v2 migration only ADDS the `peers` table),
 * pinned at version 1. Building the fixture through this class means the
 * DDL, identity hash and `room_master_table` all come from Room's real
 * codegen — not from hand-written SQL "matching" it.
 */

@androidx.room.Entity(tableName = "messages", indices = [androidx.room.Index("peerId"), androidx.room.Index("senderSeq")])
data class V1MessageEntity(
    @androidx.room.PrimaryKey val id: String,
    val peerId: String,
    val peerName: String = "",
    val isFromMe: Boolean,
    val senderSeq: Long,
    val body: String,
    val timestamp: Long,
    val state: Int = MessageState.QUEUED,
    val createdAt: Long = System.currentTimeMillis(),
)

@androidx.room.Entity(
    tableName = "outbox",
    foreignKeys = [
        androidx.room.ForeignKey(
            entity = V1MessageEntity::class,
            parentColumns = ["id"],
            childColumns = ["msgId"],
            onDelete = androidx.room.ForeignKey.CASCADE,
        ),
    ],
)
data class V1OutboxEntity(
    @androidx.room.PrimaryKey val msgId: String,
    val attempts: Int = 0,
    val nextRetryAt: Long = 0L,
)

@androidx.room.Entity(tableName = "inbox")
data class V1InboxEntity(
    @androidx.room.PrimaryKey val msgId: String,
    val seenAt: Long = System.currentTimeMillis(),
)

@Database(
    entities = [V1MessageEntity::class, V1OutboxEntity::class, V1InboxEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class V1MessageDatabase : RoomDatabase()

/**
 * Verifies MIGRATION_1_2 through Room's real open path (round-7 L23).
 *
 * The previous version of this test created the v1 database with
 * hand-copied DDL and invoked the migration directly on a raw
 * SupportSQLiteDatabase with an empty onUpgrade — if the hand-written
 * DDL ever drifted from real v1 codegen, or Room's own open path would
 * have rejected the migrated database (identity-hash / TableInfo
 * validation), the test still passed. Here the v1 file is built by
 * Room, then opened with the production [MessageDatabase]: Room runs
 * the migration itself and validates the result against the v2 schema
 * before any assertion runs.
 */
@RunWith(AndroidJUnit4::class)
class MessageMigrationTest {

    companion object {
        private const val TEST_DB = "migration-test.db"
    }

    @Test
    fun migrate1To6_viaRoomOpenPath_preservesDataEncryptsContentAndSeedsSequences() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteDatabase(TEST_DB)

        // Build a genuine v1 database file with Room and seed one row.
        val v1 = Room.databaseBuilder(context, V1MessageDatabase::class.java, TEST_DB)
            .build()
        v1.openHelper.writableDatabase.apply {
            execSQL(
                "INSERT INTO `messages` " +
                    "(`id`, `peerId`, `peerName`, `isFromMe`, `senderSeq`, `body`, " +
                    "`timestamp`, `state`, `createdAt`) VALUES " +
                    "('m1', 'peer1', 'Peer', 1, 7, 'hsenc1: hello v1', 1700000000000, 2, 1700000000001), " +
                    "('m-empty', 'peer1', '', 1, 8, '', 1700000000000, 2, 1700000000002)",
            )
            execSQL(
                "INSERT INTO `outbox` (`msgId`, `attempts`, `nextRetryAt`) " +
                    "VALUES ('m1', 1, 1700000000002)",
            )
            // Incoming message (seq 1 from peer1) + its dedup inbox row:
            // v5->v6 must backfill the received-seq tombstone and the
            // inbox origin columns from these.
            execSQL(
                "INSERT INTO `messages` " +
                    "(`id`, `peerId`, `peerName`, `isFromMe`, `senderSeq`, `body`, " +
                    "`timestamp`, `state`, `createdAt`) VALUES " +
                    "('m-in', 'peer1', 'Peer', 0, 1, 'incoming v1', 1700000000000, 2, 1700000000003)",
            )
            execSQL(
                "INSERT INTO `inbox` (`msgId`, `seenAt`) VALUES ('m-in', 1700000000003)",
            )
        }
        v1.close()

        // Open the same file with the production database. This is the
        // moment of truth: Room's onUpgrade runs MIGRATION_1_2 and then
        // validates the migrated schema against v2's expected TableInfo
        // — a wrong peers table (or any drift) throws here, before the
        // assertions below ever run.
        val v2 = Room.databaseBuilder(context, MessageDatabase::class.java, TEST_DB)
            .addMigrations(
                MessageDatabase.MIGRATION_1_2,
                MessageDatabase.MIGRATION_2_3,
                MessageDatabase.MIGRATION_3_4,
                MessageDatabase.MIGRATION_4_5,
                MessageDatabase.MIGRATION_5_6,
            )
            .addCallback(MessageDatabase.SECURE_CONTENT_CALLBACK)
            .build()
        val dao = v2.messageDao()

        // v1 message row survived with all columns intact.
        val conv = dao.observeConversation("peer1").first()
        assertEquals(3, conv.size)
        val m1 = conv.single { it.id == "m1" }
        val emptyMessage = conv.single { it.id == "m-empty" }
        assertEquals("", emptyMessage.body.value)
        assertEquals("", emptyMessage.peerName.value)
        assertEquals("m1", m1.id)
        assertEquals("hsenc1: hello v1", m1.body.value)
        assertEquals(7L, m1.senderSeq)
        assertEquals(2, m1.state)
        // Legacy plaintext and empty values are encrypted before repository reads.
        v2.openHelper.writableDatabase.query("SELECT body FROM messages WHERE id = 'm1'").use { c ->
            check(c.moveToFirst())
            assertTrue(c.getString(0).startsWith("hsenc1:"))
            assertTrue(!c.getString(0).contains("hsenc1: hello v1"))
        }
        v2.openHelper.writableDatabase.query("SELECT body FROM messages WHERE id = 'm-empty'").use { c ->
            check(c.moveToFirst())
            assertTrue(c.getString(0).startsWith("hsenc1:"))
            assertTrue(c.getString(0) != "hsenc1:")
        }
        // v1 outbox row survived.
        assertEquals(1, dao.outboxCount())

        // peers table exists with the expected columns.
        v2.openHelper.writableDatabase
            .query("PRAGMA table_info(`peers`)")
            .use { c ->
                val cols = ArrayList<String>()
                while (c.moveToNext()) cols.add(c.getString(1))
                assertEquals(
                    listOf("fingerprint", "displayName", "photoHash", "photoPath", "lastSeen"),
                    cols,
                )
            }
        v2.openHelper.writableDatabase.query("PRAGMA table_info(`messages`)").use { c ->
            val columns = ArrayList<String>()
            while (c.moveToNext()) columns.add(c.getString(1))
            assertTrue(columns.containsAll(listOf(
                "attachmentPath",
                "attachmentName",
                "attachmentMimeType",
                "attachmentSizeBytes",
                "attachmentSha256",
            )))
        }
        v2.openHelper.writableDatabase.query("PRAGMA table_info(`message_reactions`)").use { c ->
            val columns = ArrayList<String>()
            while (c.moveToNext()) columns.add(c.getString(1))
            assertEquals(listOf("peerId", "messageId", "reactorId", "emoji", "updatedAt"), columns)
        }
        v2.openHelper.writableDatabase.query("SELECT version FROM content_security WHERE id = 1").use { c ->
            check(c.moveToFirst())
            assertEquals(2, c.getInt(0))
        }
        v2.openHelper.writableDatabase.query(
            "SELECT lastOwnSeq FROM peer_sequences WHERE peerId = 'peer1'",
        ).use { cursor ->
            check(cursor.moveToFirst())
            assertEquals(8L, cursor.getLong(0))
        }
        // v6: received-seq tombstone backfilled from the incoming row,
        // inbox origin backfilled, watermark covers seq 1.
        v2.openHelper.writableDatabase.query(
            "SELECT senderSeq FROM received_seqs WHERE peerId = 'peer1'",
        ).use { cursor ->
            check(cursor.moveToFirst())
            assertEquals(1L, cursor.getLong(0))
            assertTrue(!cursor.moveToNext())
        }
        v2.openHelper.writableDatabase.query(
            "SELECT peerId, senderSeq FROM inbox WHERE msgId = 'm-in'",
        ).use { cursor ->
            check(cursor.moveToFirst())
            assertEquals("peer1", cursor.getString(0))
            assertEquals(1L, cursor.getLong(1))
        }
        assertEquals(1L, dao.receivedWatermark("peer1"))
        // Composite indices replaced the single-column ones.
        v2.openHelper.writableDatabase.query(
            "SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'messages'",
        ).use { cursor ->
            val names = ArrayList<String>()
            while (cursor.moveToNext()) names.add(cursor.getString(0))
            assertTrue(names.contains("index_messages_peerId_createdAt_id"))
            assertTrue(names.contains("index_messages_peerId_isFromMe_senderSeq"))
            assertTrue(names.contains("index_messages_isFromMe_state_peerId"))
            assertTrue(!names.contains("index_messages_peerId"))
            assertTrue(!names.contains("index_messages_senderSeq"))
        }
        // And it is fully usable through the production DAO.
        dao.upsertPeer(PeerEntity(fingerprint = "peer1", displayName = SecureText("Peer")))
        assertEquals("Peer", dao.getPeer("peer1")?.displayName?.value)

        v2.close()
        context.deleteDatabase(TEST_DB)
    }
}
