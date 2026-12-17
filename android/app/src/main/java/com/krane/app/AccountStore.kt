package com.krane.app

import android.content.Context
import android.os.Build
import java.security.SecureRandom

/*
 * Persistent local Krane account: a 12-character user id, a device-generated
 * secret and a display name. The id is shared with friends as XXXX-XXXX-XXXX.
 */
class AccountStore(context: Context) {

    private val prefs = context.getSharedPreferences("krane_account", Context.MODE_PRIVATE)

    val id: String
    val secret: String
    val name: String

    init {
        var storedId = prefs.getString(KEY_ID, null)
        var storedSecret = prefs.getString(KEY_SECRET, null)

        if (storedId == null || storedId.length != ID_LENGTH ||
            storedSecret == null || storedSecret.length < 16
        ) {
            storedId = randomString(ID_LENGTH, ALPHABET)
            storedSecret = randomString(SECRET_LENGTH, SECRET_ALPHABET)
            prefs.edit()
                .putString(KEY_ID, storedId)
                .putString(KEY_SECRET, storedSecret)
                .apply()
        }

        id = storedId
        secret = storedSecret
        name = prefs.getString(KEY_NAME, null)?.takeIf { it.isNotBlank() }
            ?: (Build.MODEL?.takeIf { it.isNotBlank() }?.take(MAX_NAME_LENGTH) ?: "Android phone")
    }

    val code: String get() = formatCode(id)

    companion object {
        private const val KEY_ID = "id"
        private const val KEY_SECRET = "secret"
        private const val KEY_NAME = "name"
        private const val ID_LENGTH = 12
        private const val SECRET_LENGTH = 32
        private const val MAX_NAME_LENGTH = 32
        private const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
        private const val SECRET_ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

        private val random = SecureRandom()

        fun formatCode(id: String): String =
            if (id.length == ID_LENGTH) {
                "${id.substring(0, 4)}-${id.substring(4, 8)}-${id.substring(8, 12)}"
            } else {
                id
            }

        fun normalizeCode(value: String): String =
            value.filter { it.isLetterOrDigit() }.uppercase()

        private fun randomString(length: Int, alphabet: String): String {
            val chars = CharArray(length) { alphabet[random.nextInt(alphabet.length)] }
            return String(chars)
        }
    }
}
