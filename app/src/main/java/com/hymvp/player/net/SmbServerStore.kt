package com.hymvp.player.net

import android.content.Context
import android.content.SharedPreferences
import com.hymvp.player.data.CredentialCipher
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

data class SmbServerProfile(
    val host: String,
    val user: String = "",
    val domain: String = "",
    /** Last browsed directory inside the server, without leading/trailing slashes. Empty = share root. */
    val share: String = "",
    val allowSmb1: Boolean = false,
    /** True when the last successful login used guest access (no username/password). */
    val guest: Boolean = false,
    val lastUsedAt: Long = 0L,
)

/**
 * Per-server SMB profiles plus Keystore-encrypted remembered passwords.
 * Non-secret metadata lives in a JSON array in the app's private prefs; each
 * password is stored separately under a hash of its host, encrypted with
 * Android Keystore AES-256-GCM via [CredentialCipher].
 */
object SmbServerStore {
    private const val PREFS = "hymvp"
    private const val KEY_SERVERS = "smb.servers.v1"
    private const val SECRET_PREFIX = "smb.secret."

    // Legacy single-server keys from 0.2.2 and earlier; migrated once, then removed.
    private const val LEGACY_HOST = "smb.host"
    private const val LEGACY_SHARE = "smb.share"
    private const val LEGACY_USER = "smb.user"
    private const val LEGACY_DOMAIN = "smb.domain"
    private const val LEGACY_PASS = "smb.pass"
    private const val LEGACY_PASS_ENC = "smb.pass.enc"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun secretKey(host: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(host.lowercase().toByteArray(Charsets.UTF_8))
        val hex = buildString {
            for (b in digest) append(String.format("%02x", b))
        }
        return SECRET_PREFIX + hex.take(24)
    }

    @Synchronized
    fun profiles(context: Context): List<SmbServerProfile> {
        val p = prefs(context)
        migrateIfNeeded(p)
        val raw = p.getString(KEY_SERVERS, "[]") ?: "[]"
        val out = ArrayList<SmbServerProfile>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val host = o.optString("host", "").trim()
                if (host.isEmpty()) continue
                out.add(
                    SmbServerProfile(
                        host = host,
                        user = o.optString("user", ""),
                        domain = o.optString("domain", ""),
                        share = o.optString("share", ""),
                        allowSmb1 = o.optBoolean("allowSmb1", false),
                        guest = o.optBoolean("guest", false),
                        lastUsedAt = o.optLong("lastUsedAt", 0L),
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out.sortedWith(compareByDescending<SmbServerProfile> { it.lastUsedAt }.thenBy { it.host })
    }

    fun find(context: Context, host: String): SmbServerProfile? {
        val target = runCatching { SmbManager.normalizeHost(host) }.getOrNull() ?: host.lowercase()
        return profiles(context).firstOrNull { it.host.equals(target, ignoreCase = true) }
    }

    @Synchronized
    fun hasSavedPassword(context: Context, host: String): Boolean {
        val p = prefs(context)
        migrateIfNeeded(p)
        return !p.getString(secretKey(host), null).isNullOrEmpty()
    }

    /** Returns the decrypted saved password, or null when absent or Keystore decryption fails. */
    @Synchronized
    fun rememberedPassword(context: Context, host: String): String? {
        val p = prefs(context)
        migrateIfNeeded(p)
        val enc = p.getString(secretKey(host), null) ?: return null
        if (enc.isEmpty()) return null
        return CredentialCipher.decryptOrNull(enc)
    }

    /**
     * Saves a server profile only after a connection succeeded. When [rememberPassword]
     * is false (or password is empty), any previously stored secret for this host is deleted.
     * Returns true if a password was encrypted and stored.
     */
    @Synchronized
    fun saveAfterConnect(
        context: Context,
        host: String,
        user: String,
        domain: String,
        share: String,
        allowSmb1: Boolean,
        password: String,
        rememberPassword: Boolean,
    ): Boolean {
        val p = prefs(context)
        migrateIfNeeded(p)
        val normalizedHost = runCatching { SmbManager.normalizeHost(host) }.getOrDefault(host.trim())
        val normalizedShare = runCatching { SmbManager.normalizeSharePath(share) }.getOrDefault("")
        val list = profiles(context).filter { !it.host.equals(normalizedHost, ignoreCase = true) }.toMutableList()
        val now = System.currentTimeMillis()
        val profile = SmbServerProfile(
            host = normalizedHost,
            user = user.trim(),
            domain = domain.trim(),
            share = normalizedShare,
            allowSmb1 = allowSmb1,
            guest = user.isBlank() && password.isEmpty(),
            lastUsedAt = now,
        )
        list.add(0, profile)
        writeProfiles(p, list)

        val sk = secretKey(normalizedHost)
        var stored = false
        if (rememberPassword && password.isNotEmpty()) {
            val enc = CredentialCipher.encrypt(password)
            if (enc.isNotEmpty()) {
                p.edit().putString(sk, enc).apply()
                stored = true
            } else {
                p.edit().remove(sk).apply()
            }
        } else {
            p.edit().remove(sk).apply()
        }
        return stored
    }

    /** Updates lastUsedAt and (optionally) the last browsed directory after a successful list. */
    @Synchronized
    fun touch(context: Context, host: String, share: String? = null) {
        val p = prefs(context)
        migrateIfNeeded(p)
        val list = profiles(context).toMutableList()
        val idx = list.indexOfFirst { it.host.equals(host, ignoreCase = true) }
        if (idx < 0) return
        val cur = list[idx]
        list[idx] = cur.copy(
            share = if (share != null) share else cur.share,
            lastUsedAt = System.currentTimeMillis(),
        )
        writeProfiles(p, list)
    }

    @Synchronized
    fun remove(context: Context, host: String) {
        val p = prefs(context)
        migrateIfNeeded(p)
        val list = profiles(context).filter { !it.host.equals(host, ignoreCase = true) }
        writeProfiles(p, list)
        p.edit().remove(secretKey(host)).apply()
    }

    @Synchronized
    fun clearAll(context: Context) {
        val p = prefs(context)
        migrateIfNeeded(p)
        val edit = p.edit()
        for (profile in profiles(context)) edit.remove(secretKey(profile.host))
        edit.putString(KEY_SERVERS, "[]")
        edit.remove(LEGACY_HOST).remove(LEGACY_SHARE).remove(LEGACY_USER)
            .remove(LEGACY_DOMAIN).remove(LEGACY_PASS).remove(LEGACY_PASS_ENC)
        edit.apply()
    }

    private fun writeProfiles(p: SharedPreferences, list: List<SmbServerProfile>) {
        val arr = JSONArray()
        for (item in list) {
            arr.put(
                JSONObject()
                    .put("host", item.host)
                    .put("user", item.user)
                    .put("domain", item.domain)
                    .put("share", item.share)
                    .put("allowSmb1", item.allowSmb1)
                    .put("guest", item.guest)
                    .put("lastUsedAt", item.lastUsedAt)
            )
        }
        p.edit().putString(KEY_SERVERS, arr.toString()).apply()
    }

    private fun migrateIfNeeded(p: SharedPreferences) {
        if (p.contains(KEY_SERVERS)) return
        val legacyHost = p.getString(LEGACY_HOST, "").orEmpty().trim()
        val edit = p.edit()
        if (legacyHost.isNotEmpty()) {
            val host = runCatching { SmbManager.normalizeHost(legacyHost) }.getOrNull()
            if (host != null) {
                val user = p.getString(LEGACY_USER, "").orEmpty().trim()
                val domain = p.getString(LEGACY_DOMAIN, "").orEmpty().trim()
                val share = runCatching {
                    SmbManager.normalizeSharePath(p.getString(LEGACY_SHARE, "").orEmpty())
                }.getOrDefault("")
                val legacyEnc = p.getString(LEGACY_PASS_ENC, null)
                val legacyPlain = p.getString(LEGACY_PASS, null).orEmpty()
                var hasSavedSecret = false
                if (!legacyEnc.isNullOrEmpty()) {
                    // Move the existing Keystore ciphertext as-is; the Keystore alias is unchanged.
                    edit.putString(secretKey(host), legacyEnc)
                    hasSavedSecret = true
                } else if (legacyPlain.isNotEmpty()) {
                    val enc = CredentialCipher.encrypt(legacyPlain)
                    if (enc.isNotEmpty()) {
                        edit.putString(secretKey(host), enc)
                        hasSavedSecret = true
                    }
                }
                val profile = SmbServerProfile(
                    host = host,
                    user = user,
                    domain = domain,
                    share = share,
                    allowSmb1 = false,
                    guest = user.isBlank() && !hasSavedSecret,
                    lastUsedAt = System.currentTimeMillis(),
                )
                val arr = JSONArray().put(
                    JSONObject()
                        .put("host", profile.host)
                        .put("user", profile.user)
                        .put("domain", profile.domain)
                        .put("share", profile.share)
                        .put("allowSmb1", profile.allowSmb1)
                        .put("guest", profile.guest)
                        .put("lastUsedAt", profile.lastUsedAt)
                )
                edit.putString(KEY_SERVERS, arr.toString())
            } else {
                edit.putString(KEY_SERVERS, "[]")
            }
        } else {
            edit.putString(KEY_SERVERS, "[]")
        }
        edit.remove(LEGACY_HOST).remove(LEGACY_SHARE).remove(LEGACY_USER)
            .remove(LEGACY_DOMAIN).remove(LEGACY_PASS).remove(LEGACY_PASS_ENC)
        edit.apply()
    }
}