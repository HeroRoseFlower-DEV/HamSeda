package com.hamseda.walkie.data.msg

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.hamseda.walkie.data.security.LocalContentCipher

/**
 * Room store for offline messaging. Version 2 adds the `peers` table
 * (user profiles keyed by identity fingerprint).
 */
@Database(
    entities = [MessageEntity::class, OutboxEntity::class, InboxEntity::class, PeerEntity::class, MessageReactionEntity::class],
    version = 3,
    exportSchema = false,
)
@TypeConverters(SecureTextConverter::class)
abstract class MessageDatabase : RoomDatabase() {
    abstract fun messageDao(): MessageDao

    companion object {
        @Volatile
        private var instance: MessageDatabase? = null

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `peers` (" +
                        "`fingerprint` TEXT NOT NULL, " +
                        "`displayName` TEXT NOT NULL, " +
                        "`photoHash` BLOB NOT NULL, " +
                        "`photoPath` TEXT, " +
                        "`lastSeen` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`fingerprint`))",
                )
            }
        }


        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `replyToMessageId` TEXT")
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `isPinned` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `isStarred` INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `message_reactions` (" +
                        "`peerId` TEXT NOT NULL, " +
                        "`messageId` TEXT NOT NULL, " +
                        "`reactorId` TEXT NOT NULL, " +
                        "`emoji` TEXT NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`messageId`, `reactorId`), " +
                        "FOREIGN KEY(`messageId`) REFERENCES `messages`(`id`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_message_reactions_peerId` ON `message_reactions` (`peerId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_message_reactions_messageId` ON `message_reactions` (`messageId`)")
            }
        }

        /**
         * Re-encrypt legacy plaintext content once, before Room hands the
         * database to repositories. A damaged ciphertext is never treated as
         * plaintext; conversion fails closed rather than exposing garbage.
         */
        val SECURE_CONTENT_CALLBACK = object : RoomDatabase.Callback() {
            override fun onOpen(db: SupportSQLiteDatabase) {
                // Prevent replaced legacy plaintext cells from remaining in
                // SQLite free pages after the one-time encryption migration.
                db.execSQL("PRAGMA secure_delete = ON")

                fun migrateMessagesBatch(): Boolean {
                    val batch = mutableListOf<Triple<String, String, String>>()
                    db.query(
                        "SELECT `id`, `body`, `peerName` FROM `messages` " +
                            "WHERE substr(`body`, 1, 7) != 'hsenc1:' " +
                            "OR substr(`peerName`, 1, 7) != 'hsenc1:' LIMIT 64",
                    ).use { cursor ->
                        while (cursor.moveToNext()) {
                            batch += Triple(cursor.getString(0), cursor.getString(1), cursor.getString(2))
                        }
                    }
                    if (batch.isEmpty()) return false
                    db.beginTransaction()
                    try {
                        batch.forEach { (id, body, name) ->
                            db.execSQL(
                                "UPDATE `messages` SET `body` = ?, `peerName` = ? WHERE `id` = ?",
                                arrayOf(
                                    LocalContentCipher.encryptIfPlain(body),
                                    LocalContentCipher.encryptIfPlain(name),
                                    id,
                                ),
                            )
                        }
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                    return true
                }

                fun migratePeersBatch(): Boolean {
                    val batch = mutableListOf<Pair<String, String>>()
                    db.query(
                        "SELECT `fingerprint`, `displayName` FROM `peers` " +
                            "WHERE substr(`displayName`, 1, 7) != 'hsenc1:' LIMIT 64",
                    ).use { cursor ->
                        while (cursor.moveToNext()) {
                            batch += cursor.getString(0) to cursor.getString(1)
                        }
                    }
                    if (batch.isEmpty()) return false
                    db.beginTransaction()
                    try {
                        batch.forEach { (fingerprint, name) ->
                            db.execSQL(
                                "UPDATE `peers` SET `displayName` = ? WHERE `fingerprint` = ?",
                                arrayOf(LocalContentCipher.encryptIfPlain(name), fingerprint),
                            )
                        }
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                    return true
                }

                // Repeated bounded batches avoid loading an unbounded chat
                // history into memory during the first upgrade on older phones.
                while (migrateMessagesBatch()) Unit
                while (migratePeersBatch()) Unit

                // Best-effort checkpoint: the database may be in a non-WAL
                // mode (for example an in-memory test database).
                runCatching { db.query("PRAGMA wal_checkpoint(TRUNCATE)").use { } }
            }
        }

        fun get(context: Context): MessageDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    MessageDatabase::class.java,
                    "hamseda_messages.db",
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .addCallback(SECURE_CONTENT_CALLBACK)
                    .build().also { instance = it }
            }
    }
}
