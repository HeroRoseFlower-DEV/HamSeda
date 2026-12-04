package com.hamseda.walkie.data.msg

import android.content.Context
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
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

/** Frozen v1 entities: do not replace these with the current production entities. */
@Entity(
    tableName = "messages",
    indices = [Index("peerId"), Index("senderSeq")],
)
data class V1MessageEntity(
    @PrimaryKey val id: String,
    val peerId: String,
    val peerName: String,
    val isFromMe: Boolean,
    val senderSeq: Long,
    val body: String,
    val timestamp: Long,
    val state: Int,
    val createdAt: Long,
)

@Entity(
    tableName = "outbox",
    foreignKeys = [
        ForeignKey(
            entity = V1MessageEntity::class,
            parentColumns = ["id"],
            childColumns = ["msgId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class V1OutboxEntity(
    @PrimaryKey val msgId: String,
    val attempts: Int = 0,
    val nextRetryAt: Long = 0L,
)

@Entity(tableName = "inbox")
data class V1InboxEntity(
    @PrimaryKey val msgId: String,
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
    fun migrate1To3_viaRoomOpenPath_preservesDataAndAddsAttachmentColumns() = runTest {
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
                    "('m1', 'peer1', 'Peer', 1, 7, 'hello v1', 1700000000000, 2, 1700000000001)",
            )
            execSQL(
                "INSERT INTO `outbox` (`msgId`, `attempts`, `nextRetryAt`) " +
                    "VALUES ('m1', 1, 1700000000002)",
            )
        }
        v1.close()

        // Open the same file with the production database. Room applies both
        // migrations and validates the final v3 schema against generated TableInfo
        // — a wrong peers table (or any drift) throws here, before the
        // assertions below ever run.
        val v3 = Room.databaseBuilder(context, MessageDatabase::class.java, TEST_DB)
            .addMigrations(MessageDatabase.MIGRATION_1_2, MessageDatabase.MIGRATION_2_3)
            .build()
        val dao = v3.messageDao()

        // v1 message row survived with all columns intact.
        val conv = dao.observeConversation("peer1").first()
        assertEquals(1, conv.size)
        val m1 = conv.single()
        assertEquals("m1", m1.id)
        assertEquals("hello v1", m1.body)
        assertEquals(7L, m1.senderSeq)
        assertEquals(2, m1.state)
        // v1 outbox row survived.
        assertEquals(1, dao.outboxCount())

        assertEquals(MessageKind.TEXT, m1.kind)
        assertEquals(0L, m1.attachmentSize)
        assertEquals(null, m1.attachmentPath)
        // peers table exists with the exact v2 columns.
        v3.openHelper.writableDatabase
            .query("PRAGMA table_info(`peers`)")
            .use { c ->
                val cols = ArrayList<String>()
                while (c.moveToNext()) cols.add(c.getString(1))
                assertEquals(
                    listOf("fingerprint", "displayName", "photoHash", "photoPath", "lastSeen"),
                    cols,
                )
            }
        // And it is fully usable through the production DAO.
        dao.upsertPeer(PeerEntity(fingerprint = "peer1", displayName = "Peer"))
        assertEquals("Peer", dao.getPeer("peer1")?.displayName)

        v3.openHelper.writableDatabase.query("PRAGMA table_info(messages)").use { c ->
            val cols = ArrayList<String>()
            while (c.moveToNext()) cols.add(c.getString(1))
            assertTrue(cols.containsAll(listOf(
                "kind", "attachmentName", "attachmentMimeType", "attachmentSize",
                "attachmentSha256", "attachmentPath",
            )))
        }

        v3.close()
        context.deleteDatabase(TEST_DB)
    }
}
