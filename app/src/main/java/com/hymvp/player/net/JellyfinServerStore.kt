package com.hymvp.player.net

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import com.hymvp.player.data.CredentialCipher
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

data class JellyfinServerProfile(
    val serverUrl: String,
    val serverId: String = "",
    val serverName: String = "",
    val userId: String,
    val userName: String = "",
    val lastUsedAt: Long = 0L,
)

/**
 * Saved Jellyfin servers plus Keystore-encrypted access tokens.
 * Server metadata lives in app-private prefs; each access token is stored in
 * its own pref key under a hash of the normalized server URL, encrypted with a
 * dedicated Android Keystore AES-256-GCM key.
 */
object JellyfinServerStore {
    private const val PREFS = "hymvp"
    private const val KEY_SERVERS = "jellyfin.servers.v1"
    private const val SECRET_PREFIX = "jellyfin.secret."
    private val tokenCache = ConcurrentHashMap<String, String>()

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun keyFor(serverUrl: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(serverUrl.trim().trimEnd('/').lowercase().toByteArray(Charsets.UTF_8))
        val hex = buildString {
            for (b in digest) append(String.format("%02x", b))
        }
        return SECRET_PREFIX + hex.take(24)
    }

    @Synchronized
    fun profiles(context: Context): List<JellyfinServerProfile> {
        val p = prefs(context)
        val raw = p.getString(KEY_SERVERS, "[]") ?: "[]"
        val out = ArrayList<JellyfinServerProfile>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val serverUrl = o.optString("serverUrl", "").trim().trimEnd('/')
                val userId = o.optString("userId", "").trim()
                if (serverUrl.isEmpty() || userId.isEmpty()) continue
                out.add(
                    JellyfinServerProfile(
                        serverUrl = serverUrl,
                        serverId = o.optString("serverId", ""),
                        serverName = o.optString("serverName", ""),
                        userId = userId,
                        userName = o.optString("userName", ""),
                        lastUsedAt = o.optLong("lastUsedAt", 0L),
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out.sortedWith(compareByDescending<JellyfinServerProfile> { it.lastUsedAt }.thenBy { it.serverUrl })
    }

    fun find(context: Context, serverUrl: String): JellyfinServerProfile? {
        val target = serverUrl.trim().trimEnd('/').lowercase()
        return profiles(context).firstOrNull { it.serverUrl.lowercase() == target }
    }

    @Synchronized
    fun hasToken(context: Context, serverUrl: String): Boolean {
        val p = prefs(context)
        return !p.getString(keyFor(serverUrl), null).isNullOrEmpty()
    }

    /** Returns the decrypted access token, or null if missing/expired key. */
    @Synchronized
    fun token(context: Context, serverUrl: String): String? {
        val key = serverUrl.trim().trimEnd('/').lowercase()
        tokenCache[key]?.let { return it }
        val p = prefs(context)
        val enc = p.getString(keyFor(serverUrl), null) ?: return null
        if (enc.isEmpty()) return null
        val plain = CredentialCipher.decryptJellyfinToken(enc) ?: return null
        tokenCache[key] = plain
        return plain
    }

    @Synchronized
    fun saveAfterLogin(
        context: Context,
        serverUrl: String,
        serverId: String,
        serverName: String,
        userId: String,
        userName: String,
        accessToken: String,
    ): Boolean {
        val p = prefs(context)
        val normalized = serverUrl.trim().trimEnd('/')
        val list = profiles(context).filter { !it.serverUrl.equals(normalized, ignoreCase = true) }.toMutableList()
        val profile = JellyfinServerProfile(
            serverUrl = normalized,
            serverId = serverId.trim(),
            serverName = serverName.trim(),
            userId = userId.trim(),
            userName = userName.trim(),
            lastUsedAt = System.currentTimeMillis(),
        )
        list.add(0, profile)
        writeProfiles(p, list)
        val enc = CredentialCipher.encryptJellyfinToken(accessToken)
        val sk = keyFor(normalized)
        if (enc.isNotEmpty()) {
            p.edit().putString(sk, enc).apply()
            tokenCache[normalized.lowercase()] = accessToken
        } else {
            p.edit().remove(sk).apply()
            // Keep the token in RAM so the current session still works even if
            // the Android Keystore cannot persist an encrypted copy.
            tokenCache[normalized.lowercase()] = accessToken
        }
        return enc.isNotEmpty()
    }

    @Synchronized
    fun touch(context: Context, serverUrl: String) {
        val p = prefs(context)
        val list = profiles(context).toMutableList()
        val idx = list.indexOfFirst { it.serverUrl.equals(serverUrl, ignoreCase = true) }
        if (idx < 0) return
        list[idx] = list[idx].copy(lastUsedAt = System.currentTimeMillis())
        writeProfiles(p, list)
    }

    @Synchronized
    fun remove(context: Context, serverUrl: String) {
        val p = prefs(context)
        val list = profiles(context).filter { !it.serverUrl.equals(serverUrl, ignoreCase = true) }
        writeProfiles(p, list)
        p.edit().remove(keyFor(serverUrl)).apply()
        tokenCache.remove(serverUrl.trim().trimEnd('/').lowercase())
    }

    @Synchronized
    fun clearAll(context: Context) {
        val p = prefs(context)
        val edit = p.edit()
        for (profile in profiles(context)) {
            edit.remove(keyFor(profile.serverUrl))
            tokenCache.remove(profile.serverUrl.lowercase())
        }
        edit.putString(KEY_SERVERS, "[]")
        edit.apply()
        tokenCache.clear()
    }

    private fun writeProfiles(p: SharedPreferences, list: List<JellyfinServerProfile>) {
        val arr = JSONArray()
        for (item in list) {
            arr.put(
                JSONObject()
                    .put("serverUrl", item.serverUrl)
                    .put("serverId", item.serverId)
                    .put("serverName", item.serverName)
                    .put("userId", item.userId)
                    .put("userName", item.userName)
                    .put("lastUsedAt", item.lastUsedAt)
            )
        }
        p.edit().putString(KEY_SERVERS, arr.toString()).apply()
    }

    /**
     * Finds a saved server whose base URL owns [uri]. Tokens are only ever sent
     * to the exact server base URL they were issued for (longest prefix wins).
     */
    fun authHeadersForUri(context: Context, uri: Uri): Map<String, String> {
        val raw = uri.toString()
        val candidates = profiles(context)
            .map { it.serverUrl to it.serverUrl.trimEnd('/') }
            .sortedByDescending { it.second.length }
        for ((profileUrl, base) in candidates) {
            if (!raw.startsWith(base + "/", ignoreCase = true) && !raw.equals(base, ignoreCase = true)) continue
            val token = token(context, profileUrl) ?: continue
            if (token.isBlank()) continue
            return JellyfinClient.authHeaders(context.applicationContext, token)
        }
        return emptyMap()
    }

    fun ownsUri(context: Context, uri: Uri): Boolean {
        return serverUrlForUri(context, uri) != null
    }

    /** Returns the saved server base URL that owns [uri], or null. */
    fun serverUrlForUri(context: Context, uri: Uri): String? {
        val raw = uri.toString()
        return profiles(context)
            .sortedByDescending { it.serverUrl.trimEnd('/').length }
            .firstOrNull { profile ->
                val base = profile.serverUrl.trimEnd('/')
                raw.startsWith(base + "/", ignoreCase = true) || raw.equals(base, ignoreCase = true)
            }
            ?.serverUrl
    }
}