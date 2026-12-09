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

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    fun saveLinks(context: Context, rawLinks: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val trimmed = rawLinks.trim()
        if (trimmed.isEmpty()) {
            wipeLinks(context)
            return
        }

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))

        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        val encoded = Base64.encodeToString(combined, Base64.NO_WRAP)

        prefs.edit()
            .putString(KEY_ENCRYPTED_LINKS, encoded)
            .remove(LEGACY_PLAINTEXT_KEY)
            .apply()
    }

    fun loadLinks(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        // Automatically migrate and scrub any legacy plaintext links if present
        val legacy = prefs.getString(LEGACY_PLAINTEXT_KEY, null)
        if (!legacy.isNullOrBlank()) {
            saveLinks(context, legacy)
            return legacy
        }

        val encoded = prefs.getString(KEY_ENCRYPTED_LINKS, null) ?: return ""
        return runCatching {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size <= IV_LENGTH_BYTES) return ""
            val iv = combined.copyOfRange(0, IV_LENGTH_BYTES)
            val ciphertext = combined.copyOfRange(IV_LENGTH_BYTES, combined.size)

            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_LENGTH_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        }.getOrElse {
            wipeLinks(context)
            ""
        }
    }

    fun hasSavedLinks(context: Context): Boolean = loadLinks(context).isNotBlank()

    fun wipeLinks(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .remove(KEY_ENCRYPTED_LINKS)
            .remove(LEGACY_PLAINTEXT_KEY)
            .remove(KEY_SELECTED_NODE)
            .commit()
    }

    fun getSelectedNodeTag(context: Context): String? =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SELECTED_NODE, null)
            ?.takeIf { it.isNotBlank() }

    fun setSelectedNodeTag(context: Context, tag: String?) {
        val editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        if (tag.isNullOrBlank()) {
            editor.remove(KEY_SELECTED_NODE)
        } else {
            editor.putString(KEY_SELECTED_NODE, tag)
        }
        editor.commit()
    }

    fun isStrictTlsVerify(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_STRICT_TLS, true)

    fun setStrictTlsVerify(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_STRICT_TLS, enabled)
            .apply()
    }
}
