package com.hamseda.walkie.data.msg

import androidx.room.TypeConverter
import com.hamseda.walkie.data.security.LocalContentCipher

/** Plaintext value used only in memory; Room stores its authenticated ciphertext. */
data class SecureText(val value: String)

class SecureTextConverter {
    @TypeConverter
    fun encode(value: SecureText?): String? =
        value?.let { LocalContentCipher.encrypt(it.value) }

    @TypeConverter
    fun decode(value: String?): SecureText? =
        value?.let { SecureText(LocalContentCipher.decryptIfEncrypted(it)) }
}
