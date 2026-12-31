package com.eddigits.eddido.cloud

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The keys that the user types in the settings. They are sealed with a key that never leaves the
 * phone's own key store, no backup takes them along, and none is ever part of the app itself.
 */
class Secrets private constructor(context: Context) {
    private val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** What was opened already. The key store is slow, and each task asks whether there is a list. */
    private val opened = ConcurrentHashMap<String, String>()

    /** Opens the shared list and lets the app send pop-ups: the sign-in code of Eddi Station. */
    var listKey: String?
        get() = read("list_key")
        set(v) = write("list_key", v)

    /** Where the shared list is, as "https://example.workers.dev". */
    var listAddress: String?
        get() = read("list_address")
        set(v) = write("list_address", v)

    var jevKey: String?
        get() = read("jev_key")
        set(v) = write("jev_key", v)

    var openRouterKey: String?
        get() = read("openrouter_key")
        set(v) = write("openrouter_key", v)

    private fun read(name: String): String? = opened[name] ?: open(name)?.also { opened[name] = it }

    private fun open(name: String): String? = runCatching {
        val all = Base64.decode(prefs.getString(name, null) ?: return null, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(AES)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, all, 0, IV))
        String(cipher.doFinal(all, IV, all.size - IV))
    }.getOrNull()

    private fun write(name: String, value: String?) {
        opened.remove(name)
        if (value.isNullOrBlank()) return prefs.edit().remove(name).apply()
        val cipher = Cipher.getInstance(AES)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        prefs.edit().putString(name, Base64.encodeToString(cipher.iv + cipher.doFinal(value.trim().toByteArray()), Base64.NO_WRAP)).apply()
    }

    @Synchronized
    private fun key(): SecretKey {
        val store = KeyStore.getInstance(STORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE).run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build(),
            )
            generateKey()
        }
    }

    companion object {
        /** Also named in res/xml, which keep it out of backups. */
        private const val FILE = "secrets"
        private const val ALIAS = "eddido"
        private const val STORE = "AndroidKeyStore"
        private const val AES = "AES/GCM/NoPadding"
        private const val IV = 12

        @Volatile private var instance: Secrets? = null

        fun get(context: Context): Secrets =
            instance ?: synchronized(this) { instance ?: Secrets(context.applicationContext).also { instance = it } }
    }
}
