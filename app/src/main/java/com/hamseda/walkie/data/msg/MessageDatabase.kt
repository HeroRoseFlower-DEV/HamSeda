package com.hamseda.walkie.data.msg

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.hamseda.walkie.data.security.ContentKeyHealth
import com.hamseda.walkie.data.security.LocalContentCipher
import java.io.File

/**
 * Room store for offline messaging. Version 2 adds the `peers` table
 * (user profiles keyed by identity fingerprint). Version 6 adds
 * received-seq tombstones so local deletion cannot punch permanent
 * gaps in the HELLO watermark, inbox origin columns, and composite
 * message indices for the conversation window.
 */
@Database(
    entities = [MessageEntity::class, OutboxEntity::class, InboxEntity::class, PeerEntity::class, MessageReactionEntity::class, ContentSecurityEntity::class, PeerSequenceEntity::class, ReceivedSeqEntity::class],
    version = 6,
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

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Received-seq tombstones (see ReceivedSeqEntity): the
                // HELLO watermark must survive local message deletion.
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `received_seqs` (" +
                        "`peerId` TEXT NOT NULL, " +
                        "`senderSeq` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`peerId`, `senderSeq`))",
                )
                // Backfill from surviving incoming messages. Seqs of
                // messages deleted before v6 are unrecoverable here;
                // they heal on the sender's next redelivery via the
                // inbox-origin check in insertIncomingDedup /
                // healReceivedTombstone.
                db.execSQL(
                    "INSERT OR IGNORE INTO `received_seqs` (`peerId`, `senderSeq`) " +
                        "SELECT `peerId`, `senderSeq` FROM `messages` " +
                        "WHERE `isFromMe` = 0 AND `senderSeq` > 0",
                )
                // Inbox origin (who sent each deduped id), backfilled
                // where the message row still exists.
                db.execSQL("ALTER TABLE `inbox` ADD COLUMN `peerId` TEXT")
                db.execSQL("ALTER TABLE `inbox` ADD COLUMN `senderSeq` INTEGER")
                db.execSQL(
                    "UPDATE `inbox` SET " +
                        "`peerId` = (SELECT `peerId` FROM `messages` WHERE `messages`.`id` = `inbox`.`msgId`), " +
                        "`senderSeq` = (SELECT `senderSeq` FROM `messages` WHERE `messages`.`id` = `inbox`.`msgId`) " +
                        "WHERE EXISTS (SELECT 1 FROM `messages` WHERE `messages`.`id` = `inbox`.`msgId`)",
                )
                // Composite indices matching MessageEntity: conversation
                // window ordering and per-peer sequence lookups. The old
                // single-column indices are replaced, not kept, so write
                // cost does not grow.
                db.execSQL("DROP INDEX IF EXISTS `index_messages_peerId`")
                db.execSQL("DROP INDEX IF EXISTS `index_messages_senderSeq`")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_messages_peerId_createdAt_id` " +
                        "ON `messages` (`peerId`, `createdAt`, `id`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_messages_peerId_isFromMe_senderSeq` " +
                        "ON `messages` (`peerId`, `isFromMe`, `senderSeq`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_messages_isFromMe_state_peerId` " +
                        "ON `messages` (`isFromMe`, `state`, `peerId`)",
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
                    // Detect key loss/mismatch at open and surface it via
                    // ContentKeyHealth instead of letting every read throw
                    // (crash-loop / permanently empty chats with no
                    // recovery path). The database still opens: raw rows
                    // render as placeholders and the user can be offered
                    // quarantine-and-reset. Nothing is deleted here.
                    ContentKeyHealth.report(probeKeyHealth(db))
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
                        // Key loss on a v1-marker database. Refuse to
                        // replace the key (that would mix new ciphertext
                        // with unreadable old rows), but do not throw:
                        // throwing here crash-loops every launch with no
                        // recovery UI. Surface and open degraded.
                        LocalContentCipher.requireExistingKey()
                        ContentKeyHealth.report(ContentKeyHealth.State.KEY_MISSING)
                        return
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
                ContentKeyHealth.report(ContentKeyHealth.State.HEALTHY)

                // Best-effort checkpoint: the database may be in a non-WAL
                // mode (for example an in-memory test database).
                runCatching { db.query("PRAGMA wal_checkpoint(TRUNCATE)").use { } }
            }
        }

        /**
         * Classifies the content key against stored ciphertext.
         * Probes up to a few values: if any authenticates, the key is
         * right (individual corrupt rows are isolated per-row at read
         * time); if none does, the key is missing or wrong. An empty
         * store is healthy either way — no data depends on the key yet,
         * but creation stays locked only when ciphertext exists, so a
         * restored empty database can still start fresh.
         */
        private fun probeKeyHealth(db: SupportSQLiteDatabase): ContentKeyHealth.State {
            val samples = mutableListOf<String>()
            db.query(
                "SELECT body FROM messages LIMIT 3",
            ).use { cursor ->
                while (cursor.moveToNext()) cursor.getString(0)?.let(samples::add)
            }
            if (samples.size < 3) {
                db.query("SELECT displayName FROM peers LIMIT 3").use { cursor ->
                    while (cursor.moveToNext() && samples.size < 3) {
                        cursor.getString(0)?.let(samples::add)
                    }
                }
            }
            if (samples.isEmpty()) {
                // No ciphertext depends on the key: if the alias is
                // gone, allow creating a fresh one instead of locking
                // every future write out forever.
                if (!LocalContentCipher.hasExistingKeyUncached()) {
                    LocalContentCipher.resetAfterQuarantine()
                }
                return ContentKeyHealth.State.HEALTHY
            }
            if (!LocalContentCipher.hasExistingKeyUncached()) {
                return ContentKeyHealth.State.KEY_MISSING
            }
            val anyReadable = samples.any { sample ->
                runCatching { LocalContentCipher.decrypt(sample) }.isSuccess
            }
            return if (anyReadable) {
                ContentKeyHealth.State.HEALTHY
            } else {
                ContentKeyHealth.State.KEY_MISMATCH
            }
        }

        /**
         * Recovery for a lost/wrong content key, to be called ONLY
         * after explicit user confirmation. The unreadable store is
         * QUARANTINED, never deleted: the database files plus the
         * attachment and peer-photo directories they reference are
         * moved to `filesDir/quarantine/hamseda-<timestamp>/`, where
         * they remain available for manual/forensic recovery. A fresh
         * empty store (and, if needed, a fresh key) is used from the
         * next [get].
         *
         * The caller MUST restart the process (or fully recreate the
         * messaging engine and view models) afterwards: existing DAO
         * references point at the closed database. Returns the
         * quarantine directory, or null when the key is healthy and
         * there is nothing to recover.
         */
        fun quarantineEncryptedStore(context: Context): File? = synchronized(this) {
            val health = ContentKeyHealth.state.value
            if (health != ContentKeyHealth.State.KEY_MISSING &&
                health != ContentKeyHealth.State.KEY_MISMATCH
            ) {
                return@synchronized null
            }
            val appContext = context.applicationContext
            instance?.close()
            instance = null

            val quarantineDir = File(
                File(appContext.filesDir, "quarantine"),
                "hamseda-${System.currentTimeMillis()}",
            ).apply { mkdirs() }
            val dbFile = appContext.getDatabasePath(DB_NAME)
            for (suffix in listOf("", "-wal", "-shm", "-journal")) {
                val source = File(dbFile.path + suffix)
                if (source.exists()) {
                    check(source.renameTo(File(quarantineDir, source.name))) {
                        "could not quarantine ${source.name}"
                    }
                }
            }
            // Plaintext files referenced by the quarantined database
            // move with it; leaving them behind would let orphan GC
            // delete them once the fresh store has no references.
            // Own profile photo is not referenced by the DB and stays.
            for (relative in listOf("attachments", "profile/peers")) {
                val source = File(appContext.filesDir, relative)
                if (source.exists()) {
                    val target = File(quarantineDir, relative.replace('/', '_'))
                    check(source.renameTo(target)) { "could not quarantine $relative" }
                }
            }
            LocalContentCipher.resetAfterQuarantine()
            ContentKeyHealth.reset()
            quarantineDir
        }

        private const val DB_NAME = "hamseda_messages.db"

        fun get(context: Context): MessageDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    MessageDatabase::class.java,
                    DB_NAME,
                ).addMigrations(
                    MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5,
                    MIGRATION_5_6,
                )
                    .addCallback(SECURE_CONTENT_CALLBACK)
                    .build().also { instance = it }
            }
    }
}
