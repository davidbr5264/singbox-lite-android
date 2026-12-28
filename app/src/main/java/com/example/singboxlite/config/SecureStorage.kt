package com.example.singboxlite.config

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.SecureRandom
import java.security.UnrecoverableKeyException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Small settings live in one JSON file. The links of each profile are encrypted into a file of their
 * own, so that reading a setting never parses a large subscription and typing in the link box rewrites
 * only that profile's file.
 */
object SecureStorage {
    private const val LEGACY_PREFS_NAME = "singbox_prefs"
    private const val STATE_FILE_NAME = "app_state_v1.json"
    private const val LOCK_FILE_NAME = "app_state_v1.lock"
    private const val PROFILE_DIR = "profiles"

    private const val KEY_ALIAS = "singbox_lite_aes256_gcm_v1"
    private const val KEY_ENCRYPTED_LINKS = "enc_last_links_v1" // before profiles: base64 inside the state file
    private const val LEGACY_PLAINTEXT_KEY = "last_links"
    private const val KEY_STRICT_TLS = "strict_tls_verify"
    private const val KEY_SELECTED_NODE = "selected_node_tag" // before profiles: one selection for everything
    private const val KEY_PER_APP_MODE = "per_app_mode"
    private const val KEY_PER_APP_PACKAGES = "per_app_packages"
    private const val KEY_BYPASS_DOMAINS = "bypass_domains"
    private const val KEY_PROFILE_SETTINGS_VERSION = "profile_settings_version"
    private const val PROFILE_SETTINGS_VERSION = 1

    private const val KEY_PROFILES = "profiles"
    private const val KEY_ACTIVE_PROFILE = "active_profile"
    private const val PROFILE_ID = "id"
    private const val PROFILE_NAME = "name"
    private const val PROFILE_SELECTED = "sel"
    private const val PROFILE_STRICT_TLS = "tls"
    private const val PROFILE_PER_APP_MODE = "app_mode"
    private const val PROFILE_PER_APP_PACKAGES = "app_packages"
    private const val PROFILE_BYPASS_DOMAINS = "bypass_domains"
    const val DEFAULT_PROFILE_NAME = "Default"
    const val MAX_PROFILES = 20
    private const val MAX_PROFILE_NAME = 40
    private val profileIdRegex = Regex("[0-9a-f]{8}")

    private const val KEY_AUTO_BOOT = "auto_boot"
    private const val KEY_AUTO_WIFI = "auto_untrusted_wifi"
    private const val KEY_AUTO_SSIDS = "auto_trusted_ssids"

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
    private fun blobFile(context: Context, id: String): File = File(File(context.filesDir, PROFILE_DIR), "$id.bin")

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
                    val profilesChanged = ensureProfiles(context, obj)
                    val settingsMigrated = migrateProfileSettings(obj)
                    if (profilesChanged || settingsMigrated) {
                        writeStateAtomic(context, obj)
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
        writeSynced(tmp, obj.toString().toByteArray(Charsets.UTF_8))
        if (!tmp.renameTo(target)) {
            target.writeText(obj.toString(), Charsets.UTF_8)
            tmp.delete()
        }
    }

    /** On disk before the rename, so that a power cut cannot leave an empty file in place of the old one. */
    private fun writeSynced(file: File, bytes: ByteArray) {
        FileOutputStream(file).use {
            it.write(bytes)
            it.fd.sync()
        }
    }

    private fun writeBlob(context: Context, id: String, bytes: ByteArray) {
        val dir = File(context.filesDir, PROFILE_DIR).apply { mkdirs() }
        val target = File(dir, "$id.bin")
        val tmp = File(dir, "$id.bin.${android.os.Process.myPid()}.tmp")
        writeSynced(tmp, bytes)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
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

    // ---- Keystore ---------------------------------------------------------------------------------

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

    private fun decryptBytes(combined: ByteArray): String {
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

    private fun decrypt(encoded: String): String = decryptBytes(Base64.decode(encoded, Base64.NO_WRAP))

    /** True when the data can never be read again with this device's key (as opposed to a passing Keystore error). */
    private fun isKeyLoss(error: Throwable): Boolean =
        error is BadPaddingException || error is InvalidKeyException || error is UnrecoverableKeyException

    // ---- Profiles ---------------------------------------------------------------------------------

    private fun readProfiles(obj: JSONObject): List<Profile> {
        val arr = obj.optJSONArray(KEY_PROFILES) ?: return emptyList()
        val result = ArrayList<Profile>(arr.length())
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            val id = p.optString(PROFILE_ID, "")
            if (!profileIdRegex.matches(id)) continue
            result.add(Profile(id, p.optString(PROFILE_NAME, "").ifBlank { DEFAULT_PROFILE_NAME }))
        }
        return result
    }

    private fun activeId(obj: JSONObject): String {
        val all = readProfiles(obj)
        val wanted = obj.optString(KEY_ACTIVE_PROFILE, "")
        return all.firstOrNull { it.id == wanted }?.id ?: all.first().id // ensureProfiles keeps the list non-empty
    }

    private fun profileJson(obj: JSONObject, id: String): JSONObject? {
        val arr = obj.optJSONArray(KEY_PROFILES) ?: return null
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i)
            if (p != null && p.optString(PROFILE_ID, "") == id) return p
        }
        return null
    }

    private fun activeProfile(obj: JSONObject): JSONObject? =
        profileJson(obj, activeId(obj))

    private fun migrateProfileSettings(obj: JSONObject): Boolean {
        if (obj.optInt(KEY_PROFILE_SETTINGS_VERSION, 0) >= PROFILE_SETTINGS_VERSION) return false
        val profile = activeProfile(obj) ?: return false

        if (!profile.has(PROFILE_STRICT_TLS)) {
            profile.put(PROFILE_STRICT_TLS, obj.optBoolean(KEY_STRICT_TLS, true))
        }
        if (!profile.has(PROFILE_PER_APP_MODE)) {
            profile.put(PROFILE_PER_APP_MODE, obj.optString(KEY_PER_APP_MODE, PerAppMode.ALL.name))
        }
        if (!profile.has(PROFILE_PER_APP_PACKAGES)) {
            profile.put(PROFILE_PER_APP_PACKAGES, obj.optJSONArray(KEY_PER_APP_PACKAGES) ?: JSONArray())
        }
        if (!profile.has(PROFILE_BYPASS_DOMAINS)) {
            profile.put(PROFILE_BYPASS_DOMAINS, obj.optJSONArray(KEY_BYPASS_DOMAINS) ?: JSONArray())
        }
        if (!profile.has(PROFILE_SELECTED)) {
            obj.optString(KEY_SELECTED_NODE, "").takeIf { it.isNotBlank() }
                ?.let { profile.put(PROFILE_SELECTED, it) }
        }

        obj.remove(KEY_STRICT_TLS)
        obj.remove(KEY_PER_APP_MODE)
        obj.remove(KEY_PER_APP_PACKAGES)
        obj.remove(KEY_BYPASS_DOMAINS)
        obj.remove(KEY_SELECTED_NODE)
        obj.put(KEY_PROFILE_SETTINGS_VERSION, PROFILE_SETTINGS_VERSION)
        return true
    }

    private fun newProfileId(taken: Set<String>): String {
        val random = SecureRandom()
        while (true) {
            val id = "%08x".format(random.nextInt())
            if (id !in taken) return id
        }
    }

    private fun cleanName(raw: String, fallback: String): String =
        raw.trim().replace(Regex("\\s+"), " ").take(MAX_PROFILE_NAME).ifEmpty { fallback }

    /** Creates the first profile (adopting links stored by earlier versions). Returns true when it changed the state. */
    private fun ensureProfiles(context: Context, obj: JSONObject): Boolean {
        if (readProfiles(obj).isNotEmpty()) return false
        val id = newProfileId(emptySet())
        val legacyEncoded = obj.optString(KEY_ENCRYPTED_LINKS, "")
        val legacyPlain = obj.optString(LEGACY_PLAINTEXT_KEY, "")
        val blob: ByteArray? = when {
            legacyEncoded.isNotBlank() -> runCatching { Base64.decode(legacyEncoded, Base64.NO_WRAP) }.getOrNull()
            legacyPlain.isNotBlank() -> runCatching { encryptBytes(legacyPlain.trim().toByteArray(Charsets.UTF_8)) }.getOrNull()
            else -> null
        }
        if (blob != null && blob.isNotEmpty()) writeBlob(context, id, blob)
        val profile = JSONObject().put(PROFILE_ID, id).put(PROFILE_NAME, DEFAULT_PROFILE_NAME)
        obj.optString(KEY_SELECTED_NODE, "").takeIf { it.isNotBlank() }?.let { profile.put(PROFILE_SELECTED, it) }
        obj.put(KEY_PROFILES, JSONArray().put(profile))
        obj.put(KEY_ACTIVE_PROFILE, id)
        obj.remove(KEY_ENCRYPTED_LINKS)
        obj.remove(LEGACY_PLAINTEXT_KEY)
        obj.remove(KEY_SELECTED_NODE)
        return true
    }

    fun loadProfiles(context: Context): ProfileState = withStateLock(context) { obj ->
        ProfileState(readProfiles(obj), activeId(obj))
    }

    fun setActiveProfile(context: Context, id: String): Boolean = withStateLock(context) { obj ->
        if (readProfiles(obj).none { it.id == id }) {
            false
        } else {
            obj.put(KEY_ACTIVE_PROFILE, id)
            writeStateAtomic(context, obj)
            true
        }
    }

    /** Adds an empty profile (not activated). Null when the limit is reached. */
    fun addProfile(context: Context, name: String): Profile? = withStateLock(context) { obj ->
        val existing = readProfiles(obj)
        if (existing.size >= MAX_PROFILES) {
            null
        } else {
            val profile = Profile(
                newProfileId(existing.mapTo(HashSet()) { it.id }),
                cleanName(name, "Profile ${existing.size + 1}")
            )
            val arr = obj.optJSONArray(KEY_PROFILES) ?: JSONArray().also { obj.put(KEY_PROFILES, it) }
            arr.put(JSONObject().put(PROFILE_ID, profile.id).put(PROFILE_NAME, profile.name))
            writeStateAtomic(context, obj)
            profile
        }
    }

    fun renameProfile(context: Context, id: String, name: String) {
        updateState(context) { obj ->
            profileJson(obj, id)?.put(PROFILE_NAME, cleanName(name, DEFAULT_PROFILE_NAME))
        }
    }

    /** Deletes a profile and its links. Returns the active profile's id afterwards, or null if it was the last one. */
    fun deleteProfile(context: Context, id: String): String? = withStateLock(context) { obj ->
        val all = readProfiles(obj)
        if (all.size <= 1 || all.none { it.id == id }) {
            null
        } else {
            val wasActive = activeId(obj) == id
            val kept = JSONArray()
            val arr = obj.optJSONArray(KEY_PROFILES)
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val p = arr.optJSONObject(i) ?: continue
                    if (p.optString(PROFILE_ID, "") != id) kept.put(p)
                }
            }
            obj.put(KEY_PROFILES, kept)
            if (wasActive) obj.put(KEY_ACTIVE_PROFILE, all.first { it.id != id }.id)
            writeStateAtomic(context, obj)
            runCatching { blobFile(context, id).delete() }
            activeId(obj)
        }
    }

    // ---- Settings ---------------------------------------------------------------------------------

    /** Everything except the links, read in one pass. */
    data class Settings(
        val strictTlsVerify: Boolean,
        val selectedNodeTag: String?,
        val perAppMode: PerAppMode,
        val perAppPackages: Set<String>,
        val bypassDomains: List<String>,
        val lanShare: LanShare,
        val autoConnect: AutoConnect
    )

    /**
     * Start-up and every (re)connect need all of these. One call takes the cross-process file lock and
     * parses the state file once, where the individual getters would do so once each.
     */
    fun loadSettings(context: Context): Settings = withStateLock(context) { obj ->
        val profile = activeProfile(obj) ?: JSONObject()
        Settings(
            strictTlsVerify = profile.optBoolean(PROFILE_STRICT_TLS, true),
            selectedNodeTag = readSelectedNode(profile),
            perAppMode = PerAppMode.fromName(profile.optString(PROFILE_PER_APP_MODE, PerAppMode.ALL.name)),
            perAppPackages = readPerAppPackages(profile),
            bypassDomains = readStringList(profile, PROFILE_BYPASS_DOMAINS),
            lanShare = readLanShare(obj),
            autoConnect = readAutoConnect(obj)
        )
    }

    private fun readSelectedNode(obj: JSONObject): String? =
        obj.optString(PROFILE_SELECTED, "").takeIf { it.isNotBlank() }

    private fun readLanShare(obj: JSONObject): LanShare = LanShare(
        enabled = obj.optBoolean(KEY_LAN_ENABLED, false),
        port = obj.optInt(KEY_LAN_PORT, LanShare.DEFAULT_PORT),
        requireAuth = obj.optBoolean(KEY_LAN_AUTH, true),
        username = obj.optString(KEY_LAN_USER, LanShare.DEFAULT_USER),
        // Unreadable (lost Keystore key) becomes empty, which fails closed when auth is required.
        password = runCatching { decrypt(obj.optString(KEY_LAN_PASSWORD, "")) }.getOrDefault("")
    )

    private fun readAutoConnect(obj: JSONObject): AutoConnect = AutoConnect(
        onBoot = obj.optBoolean(KEY_AUTO_BOOT, false),
        onUntrustedWifi = obj.optBoolean(KEY_AUTO_WIFI, false),
        trustedSsids = readStringList(obj, KEY_AUTO_SSIDS)
    )

    private fun readStringList(obj: JSONObject, key: String): List<String> {
        val arr = obj.optJSONArray(key) ?: return emptyList()
        return (0 until arr.length()).map { arr.optString(it, "") }.filter { it.isNotBlank() }
    }

    private fun readPerAppPackages(obj: JSONObject): Set<String> {
        val arr = obj.optJSONArray(PROFILE_PER_APP_PACKAGES) ?: return emptySet()
        return buildSet(arr.length()) {
            for (i in 0 until arr.length()) {
                arr.optString(i, "").takeIf { it.isNotBlank() }?.let(::add)
            }
        }
    }

    fun getAutoConnect(context: Context): AutoConnect = withStateLock(context) { obj -> readAutoConnect(obj) }

    fun setAutoConnect(context: Context, value: AutoConnect) {
        updateState(context) { obj ->
            obj.put(KEY_AUTO_BOOT, value.onBoot)
            obj.put(KEY_AUTO_WIFI, value.onUntrustedWifi)
            obj.put(KEY_AUTO_SSIDS, JSONArray().apply { value.trustedSsids.forEach { put(it) } })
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

    // ---- Links of the active profile --------------------------------------------------------------

    /** Returns false, leaving what was stored untouched, when the links could not be saved. */
    fun saveLinks(context: Context, rawLinks: String): Boolean = runCatching {
        val trimmed = rawLinks.trim()
        if (trimmed.isEmpty()) {
            wipeLinks(context)
            return@runCatching
        }

        val plain = trimmed.toByteArray(Charsets.UTF_8)
        var keyReplaced = false
        val combined = try {
            encryptBytes(plain)
        } catch (e: Exception) {
            // A passing Keystore error must not destroy the key that every profile depends on.
            if (!isKeyLoss(e)) throw e
            getOrCreateKey(forceRegenerate = true)
            keyReplaced = true
            encryptBytes(plain)
        }

        withStateLock(context) { obj ->
            if (keyReplaced) {
                wipeAllLinksLocked(context, obj) // unreadable with the new key
                writeStateAtomic(context, obj)
            }
            writeBlob(context, activeId(obj), combined)
        }
    }.isSuccess

    /**
     * "" when there are none or they cannot be decrypted. Reading never deletes anything: one damaged
     * file looks the same as a lost key, and must not take the other profiles with it.
     */
    fun loadLinks(context: Context): String = withStateLock(context) { obj ->
        val file = blobFile(context, activeId(obj))
        if (!file.isFile || file.length() == 0L) return@withStateLock ""
        runCatching { decryptBytes(file.readBytes()) }.getOrDefault("")
    }

    fun hasSavedLinks(context: Context): Boolean = withStateLock(context) { obj ->
        val file = blobFile(context, activeId(obj))
        file.isFile && file.length() > 0L
    }

    /** Wipes the links (and node selection) of the active profile. */
    fun wipeLinks(context: Context) {
        withStateLock(context) { obj ->
            val id = activeId(obj)
            runCatching { blobFile(context, id).delete() }
            profileJson(obj, id)?.remove(PROFILE_SELECTED)
            writeStateAtomic(context, obj)
        }
    }

    /** Wipes the links of every profile; the profiles themselves stay. */
    fun wipeAllLinks(context: Context) {
        withStateLock(context) { obj ->
            wipeAllLinksLocked(context, obj)
            writeStateAtomic(context, obj)
        }
    }

    private fun wipeAllLinksLocked(context: Context, obj: JSONObject) {
        for (profile in readProfiles(obj)) {
            runCatching { blobFile(context, profile.id).delete() }
            profileJson(obj, profile.id)?.remove(PROFILE_SELECTED)
        }
    }

    fun getSelectedNodeTag(context: Context): String? = withStateLock(context) { obj ->
        activeProfile(obj)?.let(::readSelectedNode)
    }

    fun setSelectedNodeTag(context: Context, tag: String?) {
        updateState(context) { obj ->
            val profile = activeProfile(obj)
            if (tag.isNullOrBlank()) profile?.remove(PROFILE_SELECTED) else profile?.put(PROFILE_SELECTED, tag)
        }
    }

    fun isStrictTlsVerify(context: Context): Boolean = withStateLock(context) { obj ->
        activeProfile(obj)?.optBoolean(PROFILE_STRICT_TLS, true) ?: true
    }

    fun setStrictTlsVerify(context: Context, enabled: Boolean) {
        updateState(context) { obj ->
            activeProfile(obj)?.put(PROFILE_STRICT_TLS, enabled)
        }
    }

    fun getBypassDomains(context: Context): List<String> = withStateLock(context) { obj ->
        activeProfile(obj)?.let { readStringList(it, PROFILE_BYPASS_DOMAINS) }.orEmpty()
    }

    fun setBypassDomains(context: Context, domains: List<String>) {
        updateState(context) { obj ->
            activeProfile(obj)?.put(PROFILE_BYPASS_DOMAINS, JSONArray().apply { domains.forEach { put(it) } })
        }
    }

    internal fun getPerAppModeName(context: Context): String? = withStateLock(context) { obj ->
        activeProfile(obj)?.optString(PROFILE_PER_APP_MODE, "")?.takeIf { it.isNotBlank() }
    }

    internal fun getPerAppPackageSet(context: Context): Set<String> = withStateLock(context) { obj ->
        activeProfile(obj)?.let(::readPerAppPackages).orEmpty()
    }

    internal fun savePerAppSettings(context: Context, modeName: String, packages: Set<String>) {
        updateState(context) { obj ->
            activeProfile(obj)?.apply {
                put(PROFILE_PER_APP_MODE, modeName)
                put(PROFILE_PER_APP_PACKAGES, JSONArray().apply { packages.forEach { put(it) } })
            }
        }
    }
}
