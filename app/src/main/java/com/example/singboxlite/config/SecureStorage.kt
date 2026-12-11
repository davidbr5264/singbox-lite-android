package com.example.singboxlite.config

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object SecureStorage {
    private const val PREFS_NAME = "singbox_prefs"
    private const val KEY_ALIAS = "singbox_lite_aes256_gcm_v1"
    private const val KEY_ENCRYPTED_LINKS = "enc_last_links_v1"
    private const val LEGACY_PLAINTEXT_KEY = "last_links"
    private const val KEY_STRICT_TLS = "strict_tls_verify"
    private const val KEY_SELECTED_NODE = "selected_node_tag"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_LENGTH_BYTES = 12
    private const val TAG_LENGTH_BITS = 128

    @Volatile
    private var cachedKey: SecretKey? = null

    internal fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    private fun getOrCreateKey(forceRegenerate: Boolean = false): SecretKey {
        if (!forceRegenerate) {
            cachedKey?.let { return it }
        } else {
            cachedKey = null
        }

        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (forceRegenerate) {
            runCatching { keyStore.deleteEntry(KEY_ALIAS) }
        } else {
            (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let {
                cachedKey = it
                return it
            }
        }

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        keyGen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return keyGen.generateKey().also { cachedKey = it }
    }

    private fun encryptBytes(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        }
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plain)
        return ByteArray(iv.size + ciphertext.size).apply {
            System.arraycopy(iv, 0, this, 0, iv.size)
            System.arraycopy(ciphertext, 0, this, iv.size, ciphertext.size)
        }
    }

    fun saveLinks(context: Context, rawLinks: String) {
        val trimmed = rawLinks.trim()
        if (trimmed.isEmpty()) {
            wipeLinks(context)
            return
        }

        val plain = trimmed.toByteArray(Charsets.UTF_8)
        val combined = runCatching { encryptBytes(plain) }
            .getOrElse {
                getOrCreateKey(forceRegenerate = true)
                encryptBytes(plain)
            }

        prefs(context).edit()
            .putString(KEY_ENCRYPTED_LINKS, Base64.encodeToString(combined, Base64.NO_WRAP))
            .remove(LEGACY_PLAINTEXT_KEY)
            .apply()
    }

    fun loadLinks(context: Context): String {
        val p = prefs(context)
        val legacy = p.getString(LEGACY_PLAINTEXT_KEY, null)
        if (!legacy.isNullOrBlank()) {
            saveLinks(context, legacy)
            return legacy
        }

        val encoded = p.getString(KEY_ENCRYPTED_LINKS, null) ?: return ""
        return runCatching {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size <= IV_LENGTH_BYTES) return ""
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(
                    Cipher.DECRYPT_MODE,
                    getOrCreateKey(),
                    GCMParameterSpec(TAG_LENGTH_BITS, combined, 0, IV_LENGTH_BYTES)
                )
            }
            String(cipher.doFinal(combined, IV_LENGTH_BYTES, combined.size - IV_LENGTH_BYTES), Charsets.UTF_8)
        }.getOrElse {
            getOrCreateKey(forceRegenerate = true)
            wipeLinks(context)
            ""
        }
    }

    fun hasSavedLinks(context: Context): Boolean {
        val p = prefs(context)
        return !p.getString(KEY_ENCRYPTED_LINKS, null).isNullOrBlank() ||
            !p.getString(LEGACY_PLAINTEXT_KEY, null).isNullOrBlank()
    }

    fun wipeLinks(context: Context) {
        prefs(context).edit()
            .remove(KEY_ENCRYPTED_LINKS)
            .remove(LEGACY_PLAINTEXT_KEY)
            .remove(KEY_SELECTED_NODE)
            .apply()
    }

    fun getSelectedNodeTag(context: Context): String? =
        prefs(context).getString(KEY_SELECTED_NODE, null)?.takeIf { it.isNotBlank() }

    fun setSelectedNodeTag(context: Context, tag: String?) {
        prefs(context).edit().apply {
            if (tag.isNullOrBlank()) remove(KEY_SELECTED_NODE) else putString(KEY_SELECTED_NODE, tag)
        }.apply()
    }

    fun isStrictTlsVerify(context: Context): Boolean =
        prefs(context).getBoolean(KEY_STRICT_TLS, true)

    fun setStrictTlsVerify(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_STRICT_TLS, enabled).apply()
    }
}
