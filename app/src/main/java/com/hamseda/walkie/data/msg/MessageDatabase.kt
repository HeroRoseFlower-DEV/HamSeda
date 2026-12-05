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
    entities = [MessageEntity::class, OutboxEntity::class, InboxEntity::class, PeerEntity::class, MessageReactionEntity::class, ContentSecurityEntity::class, PeerSequenceEntity::class],
    version = 5,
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
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `content_security` (" +
                        "`id` INTEGER NOT NULL, " +
                        "`version` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))",
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `attachmentPath` TEXT")
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `attachmentName` TEXT")
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `attachmentMimeType` TEXT")
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `attachmentSizeBytes` INTEGER")
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `attachmentSha256` TEXT")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `peer_sequences` (" +
                        "`peerId` TEXT NOT NULL, " +
                        "`lastOwnSeq` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`peerId`))",
                )
                // Preserve the highest known outgoing sequence for every peer.
                // The ledger is intentionally retained when messages are deleted.
                db.execSQL(
                    "INSERT INTO `peer_sequences` (`peerId`, `lastOwnSeq`) " +
                        "SELECT `peerId`, MAX(`senderSeq`) FROM `messages` " +
                        "WHERE `isFromMe` = 1 GROUP BY `peerId`",
                )
            }
        }

        /**
         * Re-encrypt legacy plaintext content once, before Room hands the
         * database to repositories. A damaged ciphertext is never treated as
         * plaintext; conversion fails closed rather than exposing garbage.
         */
        val SECURE_CONTENT_CALLBACK = object : RoomDatabase.Callback() {
            override fun onOpen(db: SupportSQLiteDatabase) {
                // A separate marker (not a user-controlled text prefix) records
                // completion. The one transaction guarantees that a crash rolls
                // back every rewrite and cannot trigger double-encryption later.
                // This PRAGMA returns a row, so query() is required rather than execSQL().
                db.query("PRAGMA secure_delete = ON").use { }
                val encryptedVersion = db.query(
                    "SELECT version FROM `content_security` WHERE id = 1",
                ).use { cursor ->
                    if (cursor.moveToFirst()) cursor.getInt(0) else 0
                }
                if (encryptedVersion >= 2) {
                    LocalContentCipher.requireExistingKey()
                    return
                }
                // Version 1 already contains ciphertext. Very old builds did
                // not invoke AES-GCM for empty strings, so a marker-1 database
                // can legitimately have no key ONLY when every secure field is
                // the bare empty marker. A missing key with any non-empty field
                // indicates key loss; never replace it and destroy readability.
                if (encryptedVersion >= 1 && !LocalContentCipher.hasExistingKey()) {
                    val hasNonEmptyStoredContent = db.query(
                        "SELECT 1 FROM messages WHERE body != 'hsenc1:' OR peerName != 'hsenc1:' " +
                            "OR (attachmentName IS NOT NULL AND attachmentName != 'hsenc1:') " +
                            "UNION ALL SELECT 1 FROM peers WHERE displayName != 'hsenc1:' LIMIT 1",
                    ).use { cursor -> cursor.moveToFirst() }
                    if (hasNonEmptyStoredContent) {
                        LocalContentCipher.requireExistingKey()
                        throw IllegalStateException(
                            "The existing HamSeda content key is missing; refusing to replace it",
                        )
                    }
                    LocalContentCipher.ensureKeyForMigration()
                } else if (encryptedVersion >= 1) {
                    LocalContentCipher.requireExistingKey()
                }

                db.beginTransaction()
                try {
                    if (encryptedVersion < 1) {
                        var lastMessageId = ""
                        while (true) {
                            val batch = mutableListOf<Triple<String, String, String>>()
                            db.query(
                                "SELECT `id`, `body`, `peerName` FROM `messages` " +
                                    "WHERE `id` > ? ORDER BY `id` LIMIT 64",
                                arrayOf(lastMessageId),
                            ).use { cursor ->
                                while (cursor.moveToNext()) {
                                    batch += Triple(cursor.getString(0), cursor.getString(1), cursor.getString(2))
                                }
                            }
                            if (batch.isEmpty()) break
                            batch.forEach { (id, body, name) ->
                                db.execSQL(
                                    "UPDATE `messages` SET `body` = ?, `peerName` = ? WHERE `id` = ?",
                                    arrayOf(LocalContentCipher.encrypt(body), LocalContentCipher.encrypt(name), id),
                                )
                            }
                            lastMessageId = batch.last().first
                        }

                        var lastFingerprint = ""
                        while (true) {
                            val batch = mutableListOf<Pair<String, String>>()
                            db.query(
                                "SELECT `fingerprint`, `displayName` FROM `peers` " +
                                    "WHERE `fingerprint` > ? ORDER BY `fingerprint` LIMIT 64",
                                arrayOf(lastFingerprint),
                            ).use { cursor ->
                                while (cursor.moveToNext()) {
                                    batch += cursor.getString(0) to cursor.getString(1)
                                }
                            }
                            if (batch.isEmpty()) break
                            batch.forEach { (fingerprint, name) ->
                                db.execSQL(
                                    "UPDATE `peers` SET `displayName` = ? WHERE `fingerprint` = ?",
                                    arrayOf(LocalContentCipher.encrypt(name), fingerprint),
                                )
                            }
                            lastFingerprint = batch.last().first
                        }
                    }

                    if (encryptedVersion < 2) {
                        // Versions before v2 stored empty SecureText as the bare
                        // prefix "hsenc1:" without a GCM tag. Upgrade all such
                        // fields in one transaction before the converter rejects
                        // that legacy representation.
                        val authenticatedEmpty = LocalContentCipher.encrypt("")
                        for (column in listOf("body", "peerName", "attachmentName")) {
                            db.execSQL(
                                "UPDATE `messages` SET `$column` = ? WHERE `$column` = ?",
                                arrayOf(authenticatedEmpty, "hsenc1:"),
                            )
                        }
                        db.execSQL(
                            "UPDATE `peers` SET `displayName` = ? WHERE `displayName` = ?",
                            arrayOf(authenticatedEmpty, "hsenc1:"),
                        )
                    }

                    db.execSQL(
                        "INSERT OR REPLACE INTO `content_security` (`id`, `version`) VALUES (1, 2)",
                    )
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                LocalContentCipher.requireExistingKey()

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
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                    .addCallback(SECURE_CONTENT_CALLBACK)
                    .build().also { instance = it }
            }
    }
}
