package com.hamseda.walkie.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.hamseda.walkie.proto.Protocol
import com.hamseda.walkie.data.security.LocalContentCipher
import com.hamseda.walkie.transport.TransportPreference
import com.hamseda.walkie.util.takeUtf8Bytes
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

/** A corrupted or obsolete persisted locale must not reach Locale construction. */
internal fun normalizeLanguageCode(value: String?): String = when (value) {
    "fa" -> "fa"
    "en" -> "en"
    else -> ""
}

private val Context.dataStore by preferencesDataStore("hamseda_settings")

/**
 * Persisted settings. Only non-sensitive UI preferences are stored —
 * never keys, audio, identities, or contact lists (there are none).
 */
class SettingsRepository(private val context: Context) {

    enum class ThemeMode { SYSTEM, LIGHT, DARK }

    private object Keys {
        val TRANSPORT = stringPreferencesKey("transport_preference")
        val SPEAKERPHONE = booleanPreferencesKey("speakerphone")
        val VIBRATION = booleanPreferencesKey("vibration")
        val THEME = stringPreferencesKey("theme_mode")
        val LANGUAGE = stringPreferencesKey("language")
        val READ_RECEIPTS = booleanPreferencesKey("read_receipts")
        val PROFILE_NAME = stringPreferencesKey("profile_name")
        val PROFILE_NAME_ENCRYPTED = booleanPreferencesKey("profile_name_encrypted")
        val DOWNLOAD_TREE_URI = stringPreferencesKey("download_tree_uri")
    }

    val transportPreferenceFlow: Flow<TransportPreference> =
        context.dataStore.data.map {
            runCatching { TransportPreference.valueOf(it[Keys.TRANSPORT] ?: "") }
                .getOrDefault(TransportPreference.AUTO_RECOMMEND)
        }

    val speakerphoneFlow: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.SPEAKERPHONE] ?: true }

    val vibrationFlow: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.VIBRATION] ?: true }

    val themeFlow: Flow<ThemeMode> =
        context.dataStore.data.map {
            runCatching { ThemeMode.valueOf(it[Keys.THEME] ?: "") }
                .getOrDefault(ThemeMode.SYSTEM)
        }

    /** "fa", "en", or "" for system default. */
    val languageFlow: Flow<String> =
        context.dataStore.data.map { normalizeLanguageCode(it[Keys.LANGUAGE]) }

    /**
     * Raw persisted language value; null when the user never chose
     * (fresh install). Lets callers default fresh installs to Persian
     * without overriding an explicit "System" choice ("").
     */
    suspend fun rawLanguageCode(): String? =
        context.dataStore.data.map { it[Keys.LANGUAGE] }.first()

    /**
     * Whether to send read receipts for incoming chat messages. Default on.
     * Receipts are only ever sent while the chat thread is visibly open —
     * never from notifications or the background.
     */
    val readReceiptsFlow: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.READ_RECEIPTS] ?: true }

    /**
     * The user's own display name, shared with peers over the sealed
     * control channel on session setup. Empty = not set.
     */
    val profileNameFlow: Flow<String> =
        context.dataStore.data
            .map { preferences ->
                (preferences[Keys.PROFILE_NAME] ?: "") to
                    (preferences[Keys.PROFILE_NAME_ENCRYPTED] ?: false)
            }
            .map { (stored, encrypted) ->
                try {
                    when {
                        encrypted && LocalContentCipher.isLegacyEmpty(stored) -> {
                            // Empty profile names contain no user content. The
                            // old marker was unauthenticated and may predate
                            // creation of the Keystore alias, so normalize it
                            // to the canonical unencrypted empty preference.
                            context.dataStore.edit { preferences ->
                                if (preferences[Keys.PROFILE_NAME] == stored &&
                                    preferences[Keys.PROFILE_NAME_ENCRYPTED] == true
                                ) {
                                    preferences[Keys.PROFILE_NAME] = ""
                                    preferences[Keys.PROFILE_NAME_ENCRYPTED] = false
                                }
                            }
                            ""
                        }
                        encrypted -> LocalContentCipher.decrypt(stored)
                        stored.isEmpty() -> ""
                        else -> {
                            // The boolean marker is separate from the user name,
                            // so arbitrary names (including "hsenc1:...") are safe.
                            context.dataStore.edit { preferences ->
                                if (preferences[Keys.PROFILE_NAME] == stored &&
                                    preferences[Keys.PROFILE_NAME_ENCRYPTED] != true
                                ) {
                                    preferences[Keys.PROFILE_NAME] = LocalContentCipher.encrypt(stored)
                                    preferences[Keys.PROFILE_NAME_ENCRYPTED] = true
                                }
                            }
                            stored
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // Handle a bad value without terminating the DataStore flow:
                    // a later successful setProfileName() must still be observed.
                    android.util.Log.e(
                        "SettingsRepository",
                        "Could not decrypt the locally encrypted profile name",
                        error,
                    )
                    ""
                }
            }
            .catch { error ->
                // DataStore I/O failure: preserve collection semantics for this
                // terminal upstream error, while crypto errors are handled per item.
                if (error is CancellationException) throw error
                android.util.Log.e(
                    "SettingsRepository",
                    "Could not read persisted profile settings",
                    error,
                )
                emit("")
            }

    /** Persisted SAF tree used as the incoming-file destination; null means Downloads. */
    val downloadTreeUriFlow: Flow<String?> =
        context.dataStore.data.map { it[Keys.DOWNLOAD_TREE_URI] }

    suspend fun setDownloadTreeUri(uri: String?) {
        context.dataStore.edit { preferences ->
            if (uri.isNullOrBlank()) preferences.remove(Keys.DOWNLOAD_TREE_URI)
            else preferences[Keys.DOWNLOAD_TREE_URI] = uri
        }
    }

    suspend fun transportPreference(): TransportPreference = transportPreferenceFlow.first()

    suspend fun setTransportPreference(v: TransportPreference) {
        context.dataStore.edit { it[Keys.TRANSPORT] = v.name }
    }

    suspend fun setSpeakerphone(v: Boolean) {
        context.dataStore.edit { it[Keys.SPEAKERPHONE] = v }
    }

    suspend fun setVibration(v: Boolean) {
        context.dataStore.edit { it[Keys.VIBRATION] = v }
    }

    suspend fun setTheme(v: ThemeMode) {
        context.dataStore.edit { it[Keys.THEME] = v.name }
    }

    /** L10: only validated language codes are persisted. */
    suspend fun setLanguage(v: String) {
        context.dataStore.edit { it[Keys.LANGUAGE] = normalizeLanguageCode(v) }
    }

    suspend fun setReadReceipts(v: Boolean) {
        context.dataStore.edit { it[Keys.READ_RECEIPTS] = v }
    }

    /**
     * Profile display name; trimmed, max 64 UTF-8 bytes (the wire limit —
     * a 64-char Persian name is 128 bytes, so this must be byte-based).
     */
    suspend fun setProfileName(v: String) {
        context.dataStore.edit {
            it[Keys.PROFILE_NAME] = LocalContentCipher.encrypt(v.trim().takeUtf8Bytes(Protocol.PROFILE_MAX_NAME_BYTES))
            it[Keys.PROFILE_NAME_ENCRYPTED] = true
        }
    }
}
