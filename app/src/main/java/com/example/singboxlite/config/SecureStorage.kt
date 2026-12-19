package com.example.singboxlite.config

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object SecureStorage {
    private const val LEGACY_PREFS_NAME = "singbox_prefs"
    private const val STATE_FILE_NAME = "app_state_v1.json"
    private const val LOCK_FILE_NAME = "app_state_v1.lock"

    private const val KEY_ALIAS = "singbox_lite_aes256_gcm_v1"
    private const val KEY_ENCRYPTED_LINKS = "enc_last_links_v1"
    private const val LEGACY_PLAINTEXT_KEY = "last_links"
    private const val KEY_STRICT_TLS = "strict_tls_verify"
    private const val KEY_SELECTED_NODE = "selected_node_tag"
    private const val KEY_PER_APP_MODE = "per_app_mode"
    private const val KEY_PER_APP_PACKAGES = "per_app_packages"
    private const val KEY_BYPASS_DOMAINS = "bypass_domains"

    private const val KEY_LAN_ENABLED = "lan_share_enabled"
    private const val KEY_LAN_PORT = "lan_share_port"
    private const val KEY_LAN_AUTH = "lan_share_auth"
    private const val KEY_LAN_USER = "lan_share_user"
    private const val KEY_LAN_PASSWORD = "enc_lan_share_password"

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_LENGTH_BYTES = 12
    private const val TAG_LENGTH_BITS = 128

    @Volatile
    private var cachedKey: SecretKey? = null

    private fun stateFile(context: Context): File = File(context.filesDir, STATE_FILE_NAME)
    private fun lockFile(context: Context): File = File(context.filesDir, LOCK_FILE_NAME)

    private val stateMutex = Any()

    // The monitor serialises threads; the file lock serialises the UI and :bg processes.
    internal inline fun <T> withStateLock(context: Context, crossinline block: (JSONObject) -> T): T =
        synchronized(stateMutex) {
            context.filesDir.mkdirs()
            RandomAccessFile(lockFile(context), "rw").use { raf ->
                raf.channel.lock().use {
                    val file = stateFile(context)
                    val obj = if (file.exists()) {
                        runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrElse { JSONObject() }
                    } else {
                        migrateFromLegacyPrefs(context)
                    }
                    block(obj)
                }
            }
        }

    internal inline fun updateState(context: Context, crossinline mutate: (JSONObject) -> Unit) {
        withStateLock(context) { obj ->
            mutate(obj)
            writeStateAtomic(context, obj)
        }
    }

    private fun writeStateAtomic(context: Context, obj: JSONObject) {
        val target = stateFile(context)
        val tmp = File(context.filesDir, "$STATE_FILE_NAME.${android.os.Process.myPid()}.tmp")
        tmp.writeText(obj.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(obj.toString(), Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun migrateFromLegacyPrefs(context: Context): JSONObject {
        val obj = JSONObject()
        runCatching {
            val legacyPrefs = context.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
            if (legacyPrefs.all.isNotEmpty()) {
                legacyPrefs.getString(KEY_ENCRYPTED_LINKS, null)?.let { obj.put(KEY_ENCRYPTED_LINKS, it) }
                legacyPrefs.getString(LEGACY_PLAINTEXT_KEY, null)?.let { obj.put(LEGACY_PLAINTEXT_KEY, it) }
                if (legacyPrefs.contains(KEY_STRICT_TLS)) {
                    obj.put(KEY_STRICT_TLS, legacyPrefs.getBoolean(KEY_STRICT_TLS, true))
                }
                legacyPrefs.getString(KEY_SELECTED_NODE, null)?.let { obj.put(KEY_SELECTED_NODE, it) }
                legacyPrefs.getString(KEY_PER_APP_MODE, null)?.let { obj.put(KEY_PER_APP_MODE, it) }
                legacyPrefs.getStringSet(KEY_PER_APP_PACKAGES, null)?.let { pkgs ->
                    obj.put(KEY_PER_APP_PACKAGES, JSONArray().apply { pkgs.forEach { put(it) } })
                }
                legacyPrefs.edit().clear().commit()
            }
        }
        writeStateAtomic(context, obj)
        return obj
    }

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

    private fun decrypt(encoded: String): String {
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        if (combined.size <= IV_LENGTH_BYTES) return ""
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(
                Cipher.DECRYPT_MODE,
                getOrCreateKey(),
                GCMParameterSpec(TAG_LENGTH_BITS, combined, 0, IV_LENGTH_BYTES)
            )
        }
        return String(cipher.doFinal(combined, IV_LENGTH_BYTES, combined.size - IV_LENGTH_BYTES), Charsets.UTF_8)
    }

    /** Everything except the links, read in one pass. */
    data class Settings(
        val strictTlsVerify: Boolean,
        val selectedNodeTag: String?,
        val perAppMode: PerAppMode,
        val perAppPackages: Set<String>,
        val bypassDomains: List<String>,
        val lanShare: LanShare
    )

    /**
     * Start-up and every (re)connect need all of these. One call takes the cross-process file lock and
     * parses the state file once, where the individual getters would do so once each.
     */
    fun loadSettings(context: Context): Settings = withStateLock(context) { obj ->
        Settings(
            strictTlsVerify = obj.optBoolean(KEY_STRICT_TLS, true),
            selectedNodeTag = obj.optString(KEY_SELECTED_NODE, "").takeIf { it.isNotBlank() },
            perAppMode = PerAppMode.fromName(obj.optString(KEY_PER_APP_MODE, "").takeIf { it.isNotBlank() }),
            perAppPackages = readPerAppPackages(obj),
            bypassDomains = readBypassDomains(obj),
            lanShare = readLanShare(obj)
        )
    }

    private fun readLanShare(obj: JSONObject): LanShare = LanShare(
        enabled = obj.optBoolean(KEY_LAN_ENABLED, false),
        port = obj.optInt(KEY_LAN_PORT, LanShare.DEFAULT_PORT),
        requireAuth = obj.optBoolean(KEY_LAN_AUTH, true),
        username = obj.optString(KEY_LAN_USER, LanShare.DEFAULT_USER),
        // Unreadable (lost Keystore key) becomes empty, which fails closed when auth is required.
        password = runCatching { decrypt(obj.optString(KEY_LAN_PASSWORD, "")) }.getOrDefault("")
    )

    private fun readBypassDomains(obj: JSONObject): List<String> {
        val arr = obj.optJSONArray(KEY_BYPASS_DOMAINS) ?: return emptyList()
        return (0 until arr.length()).map { arr.optString(it, "") }.filter { it.isNotBlank() }
    }

    private fun readPerAppPackages(obj: JSONObject): Set<String> {
        val arr = obj.optJSONArray(KEY_PER_APP_PACKAGES) ?: return emptySet()
        return buildSet(arr.length()) {
            for (i in 0 until arr.length()) {
                arr.optString(i, "").takeIf { it.isNotBlank() }?.let(::add)
            }
        }
    }

    fun getLanShare(context: Context): LanShare = withStateLock(context) { obj -> readLanShare(obj) }

    fun setLanShare(context: Context, share: LanShare) {
        val password = Base64.encodeToString(encryptBytes(share.password.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        updateState(context) { obj ->
            obj.put(KEY_LAN_ENABLED, share.enabled)
            obj.put(KEY_LAN_PORT, share.port)
            obj.put(KEY_LAN_AUTH, share.requireAuth)
            obj.put(KEY_LAN_USER, share.username)
            obj.put(KEY_LAN_PASSWORD, password)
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

        updateState(context) { obj ->
            obj.put(KEY_ENCRYPTED_LINKS, Base64.encodeToString(combined, Base64.NO_WRAP))
            obj.remove(LEGACY_PLAINTEXT_KEY)
        }
    }

    fun loadLinks(context: Context): String = withStateLock(context) { obj ->
        val legacy = obj.optString(LEGACY_PLAINTEXT_KEY, "")
        if (legacy.isNotBlank()) {
            val plain = legacy.trim().toByteArray(Charsets.UTF_8)
            val combined = runCatching { encryptBytes(plain) }.getOrElse {
                getOrCreateKey(forceRegenerate = true)
                encryptBytes(plain)
            }
            obj.put(KEY_ENCRYPTED_LINKS, Base64.encodeToString(combined, Base64.NO_WRAP))
            obj.remove(LEGACY_PLAINTEXT_KEY)
            writeStateAtomic(context, obj)
            return@withStateLock legacy.trim()
        }

        val encoded = obj.optString(KEY_ENCRYPTED_LINKS, "")
        if (encoded.isBlank()) return@withStateLock ""

        runCatching { decrypt(encoded) }.getOrElse {
            getOrCreateKey(forceRegenerate = true)
            obj.remove(KEY_ENCRYPTED_LINKS)
            obj.remove(LEGACY_PLAINTEXT_KEY)
            obj.remove(KEY_SELECTED_NODE)
            writeStateAtomic(context, obj)
            ""
        }
    }

    fun hasSavedLinks(context: Context): Boolean = withStateLock(context) { obj ->
        obj.optString(KEY_ENCRYPTED_LINKS, "").isNotBlank() ||
            obj.optString(LEGACY_PLAINTEXT_KEY, "").isNotBlank()
    }

    fun wipeLinks(context: Context) {
        updateState(context) { obj ->
            obj.remove(KEY_ENCRYPTED_LINKS)
            obj.remove(LEGACY_PLAINTEXT_KEY)
            obj.remove(KEY_SELECTED_NODE)
        }
    }

    fun getSelectedNodeTag(context: Context): String? = withStateLock(context) { obj ->
        obj.optString(KEY_SELECTED_NODE, "").takeIf { it.isNotBlank() }
    }

    fun setSelectedNodeTag(context: Context, tag: String?) {
        updateState(context) { obj ->
            if (tag.isNullOrBlank()) obj.remove(KEY_SELECTED_NODE) else obj.put(KEY_SELECTED_NODE, tag)
        }
    }

    fun isStrictTlsVerify(context: Context): Boolean = withStateLock(context) { obj ->
        obj.optBoolean(KEY_STRICT_TLS, true)
    }

    fun setStrictTlsVerify(context: Context, enabled: Boolean) {
        updateState(context) { obj ->
            obj.put(KEY_STRICT_TLS, enabled)
        }
    }

    fun getBypassDomains(context: Context): List<String> = withStateLock(context) { obj -> readBypassDomains(obj) }

    fun setBypassDomains(context: Context, domains: List<String>) {
        updateState(context) { obj ->
            obj.put(KEY_BYPASS_DOMAINS, JSONArray().apply { domains.forEach { put(it) } })
        }
    }

    internal fun getPerAppModeName(context: Context): String? = withStateLock(context) { obj ->
        obj.optString(KEY_PER_APP_MODE, "").takeIf { it.isNotBlank() }
    }

    internal fun getPerAppPackageSet(context: Context): Set<String> = withStateLock(context) { obj ->
        readPerAppPackages(obj)
    }

    internal fun savePerAppSettings(context: Context, modeName: String, packages: Set<String>) {
        updateState(context) { obj ->
            obj.put(KEY_PER_APP_MODE, modeName)
            obj.put(KEY_PER_APP_PACKAGES, JSONArray().apply { packages.forEach { put(it) } })
        }
    }
}
