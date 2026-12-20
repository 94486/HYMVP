package com.hymvp.player.net

import android.content.Context
import android.net.Uri
import android.provider.Settings
import com.hymvp.player.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlin.math.min

class JellyfinHttpException(val status: Int, val serverMessage: String?) :
    IOException("HTTP $status${if (serverMessage.isNullOrBlank()) "" else ": $serverMessage"}")

class JellyfinAuthException(message: String) : IOException(message)

data class JellyfinServerInfo(
    val id: String,
    val name: String,
    val version: String,
)

data class JellyfinAuthResult(
    val accessToken: String,
    val userId: String,
    val userName: String,
    val serverId: String,
    val serverName: String,
    val serverVersion: String,
)

data class JellyfinQuickConnect(
    val secret: String,
    val code: String,
)

data class JellyfinPosterRef(
    val itemId: String,
    val imageType: String,
    val tag: String,
)

data class JellyfinItem(
    val id: String,
    val name: String,
    val type: String,
    val overview: String = "",
    val productionYear: Int = 0,
    val seriesId: String = "",
    val seriesName: String = "",
    val seasonId: String = "",
    val seasonName: String = "",
    val indexNumber: Int = 0,
    val parentIndexNumber: Int = 0,
    val durationMs: Long = 0L,
    val positionMs: Long = 0L,
    val playedPercentage: Double = 0.0,
    val container: String = "",
    val primaryImageTag: String = "",
    val primaryImageAspectRatio: Float = 0f,
    val seriesPrimaryImageTag: String = "",
    val backdropImageTag: String = "",
    val parentBackdropItemId: String = "",
    val parentBackdropImageTag: String = "",
) {
    /** Best available artwork for a portrait poster card (prefers the item's own Primary image). */
    fun posterRef(): JellyfinPosterRef? {
        if (primaryImageTag.isNotBlank()) return JellyfinPosterRef(id, "Primary", primaryImageTag)
        if (seriesId.isNotBlank() && seriesPrimaryImageTag.isNotBlank()) {
            return JellyfinPosterRef(seriesId, "Primary", seriesPrimaryImageTag)
        }
        if (backdropImageTag.isNotBlank()) return JellyfinPosterRef(id, "Backdrop", backdropImageTag)
        if (parentBackdropItemId.isNotBlank() && parentBackdropImageTag.isNotBlank()) {
            return JellyfinPosterRef(parentBackdropItemId, "Backdrop", parentBackdropImageTag)
        }
        return null
    }
    val isFolder: Boolean
        get() = type.equals("CollectionFolder", true) ||
            type.equals("Folder", true) ||
            type.equals("Series", true) ||
            type.equals("Season", true) ||
            type.equals("BoxSet", true)
    val isPlayable: Boolean
        get() = type.equals("Movie", true) ||
            type.equals("Episode", true) ||
            type.equals("Video", true) ||
            type.equals("Audio", true) ||
            type.equals("MusicVideo", true) ||
            type.equals("AudioBook", true)

    fun playerTitle(): String {
        if (type.equals("Episode", true)) {
            val series = seriesName.ifBlank { "剧集" }
            val season = if (parentIndexNumber > 0) parentIndexNumber else 0
            val ep = if (indexNumber > 0) indexNumber else 0
            val code = if (season > 0 || ep > 0) " S%02dE%02d".format(season, ep) else ""
            return "$series$code · $name"
        }
        return name
    }

    fun subtitle(durationFormat: (Long) -> String): String {
        val parts = ArrayList<String>()
        when {
            type.equals("Movie", true) || type.equals("Video", true) -> {
                parts += "电影"
                if (productionYear > 0) parts += productionYear.toString()
            }
            type.equals("Series", true) -> parts += "剧集"
            type.equals("Season", true) -> parts += "季"
            type.equals("Episode", true) -> {
                parts += "剧集"
                if (parentIndexNumber > 0 || indexNumber > 0) {
                    parts += "S%02dE%02d".format(parentIndexNumber, indexNumber)
                }
            }
            type.equals("Audio", true) || type.equals("AudioBook", true) -> parts += "音频"
            type.equals("CollectionFolder", true) -> parts += "媒体库"
            type.equals("Folder", true) -> parts += "文件夹"
            type.equals("BoxSet", true) -> parts += "合集"
            else -> parts += type
        }
        if (durationMs > 0) parts += durationFormat(durationMs)
        if (playedPercentage > 0.5 && playedPercentage < 98.0 && durationMs > 0) {
            parts += "看到 ${durationFormat(positionMs)}"
        } else if (container.isNotBlank()) {
            parts += container.uppercase()
        }
        return parts.joinToString(" · ")
    }
}

data class JellyfinPlayback(
    val url: String,
    val itemId: String,
    val title: String,
    val isDirectPlay: Boolean,
    val isHls: Boolean,
    val startPositionMs: Long,
    val durationMs: Long,
    val mediaSourceId: String = "",
    val playSessionId: String = "",
)

/**
 * Minimal, dependency-free Jellyfin REST client (API 10.8+ compatible).
 * Uses HttpURLConnection so the app stays free of extra networking libraries.
 * Credentials/tokens are never placed in stream URLs; authentication is sent
 * as MediaBrowser/Token headers by [AppDataSourceFactory] once the media
 * source is registered in [JellyfinServerStore].
 */
object JellyfinClient {
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val MAX_BITRATE = 120_000_000

    private val DEVICE_ID: String by lazy {
        var id = "hymvp-android"
        try {
            val cr = AppContextHolder.context?.contentResolver
            if (cr != null) {
                val raw = Settings.Secure.getString(cr, Settings.Secure.ANDROID_ID)
                if (!raw.isNullOrBlank()) id = "hymvp-$raw"
            }
        } catch (_: Throwable) {
        }
        sanitizeHeader(id, "hymvp-android")
    }

    private fun sanitizeHeader(value: String, fallback: String): String {
        val ascii = value.replace(Regex("[^\\x20-\\x7E]"), " ")
        val cleaned = ascii
            .replace("\"", "")
            .replace("\\", "")
            .replace(",", " ")
            .replace(Regex("[\\r\\n\\t]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return cleaned.ifEmpty { fallback }
    }

    fun normalizeServerUrl(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) throw IllegalArgumentException("请输入 Jellyfin 服务器地址")
        if (!s.startsWith("http://", true) && !s.startsWith("https://", true)) {
            s = "http://$s"
        }
        val uri = try {
            Uri.parse(s)
        } catch (_: Throwable) {
            throw IllegalArgumentException("服务器地址格式不正确")
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") throw IllegalArgumentException("仅支持 http:// 或 https:// 地址")
        val host = uri.host
        if (host.isNullOrBlank()) throw IllegalArgumentException("服务器地址缺少主机名或 IP")
        if (!uri.userInfo.isNullOrBlank()) throw IllegalArgumentException("请不要把账号密码写在服务器地址中")
        val port = if (uri.port > 0) ":${uri.port}" else ""
        val authority = if (host.contains(":") && !host.startsWith("[")) "[$host]$port" else "$host$port"
        val path = uri.path.orEmpty().trimEnd('/')
        return "$scheme://$authority$path"
    }

    fun authHeaderValue(context: Context?, accessToken: String?): String {
        val device = sanitizeHeader(android.os.Build.MODEL ?: "Android", "Android")
        val client = "HYPlayer"
        val version = sanitizeHeader(BuildConfig.VERSION_NAME, "0.0.0")
        val sb = StringBuilder(
            "MediaBrowser Client=\"$client\", Device=\"$device\", DeviceId=\"$DEVICE_ID\", Version=\"$version\""
        )
        if (!accessToken.isNullOrBlank()) {
            val token = accessToken.replace("\"", "").replace("\r", "").replace("\n", "")
            sb.append(", Token=\"$token\"")
        }
        return sb.toString()
    }

    fun authHeaders(context: Context, accessToken: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        out["Authorization"] = authHeaderValue(context.applicationContext, accessToken)
        if (accessToken.isNotBlank()) out["X-Emby-Token"] = accessToken
        return out
    }

    private fun urlFor(serverUrl: String, path: String, query: Map<String, String>? = null): String {
        val base = serverUrl.trimEnd('/')
        val p = if (path.startsWith("/")) path else "/$path"
        val q = if (query.isNullOrEmpty()) "" else "?" + query.entries.joinToString("&") { (k, v) ->
            "${enc(k)}=${enc(v)}"
        }
        return "$base$p$q"
    }

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8").replace("+", "%20")

    private fun encodePath(v: String): String = enc(v).replace("%2F", "/")

    private fun bodyString(obj: JSONObject?): ByteArray = (obj?.toString() ?: "{}").toByteArray(Charsets.UTF_8)

    private fun readResponseBody(conn: HttpURLConnection): String {
        val stream = try {
            if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        } catch (_: Throwable) {
            null
        }
        return try {
            stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun parseServerMessage(body: String): String? {
        if (body.isBlank()) return null
        return try {
            val o = JSONObject(body)
            o.optString("Message").ifBlank { o.optString("error").ifBlank { o.optString("title") } }.ifBlank { null }
        } catch (_: Throwable) {
            body.trim().take(160).ifBlank { null }
        }
    }

    private fun rawRequest(
        serverUrl: String,
        method: String,
        path: String,
        query: Map<String, String>? = null,
        token: String? = null,
        body: JSONObject? = null,
        context: Context? = null,
    ): String {
        val urlStr = urlFor(serverUrl, path, query)
        val conn = try {
            (URL(urlStr).openConnection() as HttpURLConnection)
        } catch (t: Throwable) {
            throw IOException("无法连接服务器：${t.message}", t)
        }
        try {
            conn.requestMethod = method
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.useCaches = false
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("Authorization", authHeaderValue(context ?: AppContextHolder.context, token))
            if (!token.isNullOrBlank()) conn.setRequestProperty("X-Emby-Token", token)
            conn.setRequestProperty("Accept", "application/json")
            if (body != null) {
                val bytes = bodyString(body)
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setRequestProperty("Content-Length", bytes.size.toString())
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val text = readResponseBody(conn)
            if (code !in 200..299) {
                throw JellyfinHttpException(code, parseServerMessage(text))
            }
            return text
        } finally {
            try { conn.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun jsonObject(text: String): JSONObject = try {
        JSONObject(text)
    } catch (t: Throwable) {
        throw IOException("服务器返回了无法解析的数据", t)
    }

    fun fetchPublicInfo(serverUrl: String): JellyfinServerInfo {
        val body = jsonObject(rawRequest(serverUrl, "GET", "/System/Info/Public"))
        return JellyfinServerInfo(
            id = body.optString("Id"),
            name = body.optString("ServerName").ifBlank { body.optString("Name").ifBlank { "Jellyfin" } },
            version = body.optString("Version"),
        )
    }

    private fun parseAuth(body: JSONObject, info: JellyfinServerInfo, fallbackName: String): JellyfinAuthResult {
        val token = body.optString("AccessToken")
        val user = body.optJSONObject("User")
        val userId = user?.optString("Id")?.ifBlank { null } ?: body.optString("UserId")
        val userName = user?.optString("Name")?.ifBlank { null } ?: fallbackName
        if (token.isBlank() || userId.isBlank()) {
            throw JellyfinAuthException("登录失败：服务器未返回有效的访问令牌")
        }
        val sid = body.optString("ServerId").ifBlank { info.id }
        return JellyfinAuthResult(
            accessToken = token,
            userId = userId,
            userName = userName,
            serverId = sid,
            serverName = info.name,
            serverVersion = info.version,
        )
    }

    fun loginWithPassword(serverUrl: String, username: String, password: String): JellyfinAuthResult {
        val info = fetchPublicInfo(serverUrl)
        val body = jsonObject(
            rawRequest(
                serverUrl,
                "POST",
                "/Users/AuthenticateByName",
                body = JSONObject().put("Username", username).put("Pw", password),
            )
        )
        return parseAuth(body, info, username)
    }

    fun initiateQuickConnect(serverUrl: String): JellyfinQuickConnect {
        val body = jsonObject(rawRequest(serverUrl, "POST", "/QuickConnect/Initiate"))
        val secret = body.optString("Secret")
        val code = body.optString("Code")
        if (secret.isBlank() || code.isBlank()) {
            throw JellyfinAuthException("此服务器未启用快速连接（Quick Connect）")
        }
        return JellyfinQuickConnect(secret, code)
    }

    fun checkQuickConnect(serverUrl: String, secret: String): Boolean {
        val body = jsonObject(
            rawRequest(serverUrl, "GET", "/QuickConnect/Connect", query = mapOf("Secret" to secret))
        )
        return body.optBoolean("Authenticated", false)
    }

    fun loginWithQuickConnect(serverUrl: String, secret: String): JellyfinAuthResult {
        val info = fetchPublicInfo(serverUrl)
        val body = jsonObject(
            rawRequest(
                serverUrl,
                "POST",
                "/Users/AuthenticateWithQuickConnect",
                body = JSONObject().put("Secret", secret),
            )
        )
        return parseAuth(body, info, "")
    }

    private fun parseItem(o: JSONObject): JellyfinItem? {
        val id = o.optString("Id").ifBlank { return null }
        val userData = o.optJSONObject("UserData")
        val positionTicks = userData?.optLong("PlaybackPositionTicks", 0L) ?: 0L
        val playedPct = userData?.optDouble("PlayedPercentage", 0.0) ?: 0.0
        val runTicks = o.optLong("RunTimeTicks", 0L)
        val imageTags = o.optJSONObject("ImageTags")
        val primaryTag = imageTags?.optString("Primary").orEmpty()
        val backdropTags = o.optJSONArray("BackdropImageTags")
        val backdropTag = if (backdropTags != null && backdropTags.length() > 0) {
            backdropTags.optString(0)
        } else ""
        val parentBackdropTags = o.optJSONArray("ParentBackdropImageTags")
        val parentBackdropTag = if (parentBackdropTags != null && parentBackdropTags.length() > 0) {
            parentBackdropTags.optString(0)
        } else ""
        return JellyfinItem(
            id = id,
            name = o.optString("Name").ifBlank { "未命名" },
            type = o.optString("Type", "Video"),
            overview = o.optString("Overview"),
            productionYear = o.optInt("ProductionYear", 0),
            seriesId = o.optString("SeriesId"),
            seriesName = o.optString("SeriesName"),
            seasonId = o.optString("SeasonId"),
            seasonName = o.optString("SeasonName"),
            indexNumber = o.optInt("IndexNumber", 0),
            parentIndexNumber = o.optInt("ParentIndexNumber", 0),
            durationMs = runTicks / 10_000L,
            positionMs = positionTicks / 10_000L,
            playedPercentage = playedPct,
            container = o.optString("Container"),
            primaryImageTag = primaryTag,
            primaryImageAspectRatio = o.optDouble("PrimaryImageAspectRatio", 0.0).toFloat(),
            seriesPrimaryImageTag = o.optString("SeriesPrimaryImageTag"),
            backdropImageTag = backdropTag,
            parentBackdropItemId = o.optString("ParentBackdropItemId"),
            parentBackdropImageTag = parentBackdropTag,
        )
    }

    private fun parseItems(body: JSONObject): List<JellyfinItem> {
        val arr = body.optJSONArray("Items") ?: JSONArray()
        val out = ArrayList<JellyfinItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            parseItem(o)?.let { out.add(it) }
        }
        return out
    }

    /** Builds an authenticated artwork URL; the access token is sent via headers, never in this URL. */
    fun imageUrl(
        serverUrl: String,
        ref: JellyfinPosterRef,
        maxWidth: Int,
        quality: Int = 85,
    ): String {
        val query = LinkedHashMap<String, String>()
        query["maxWidth"] = maxWidth.toString()
        query["quality"] = quality.toString()
        if (ref.tag.isNotBlank()) query["tag"] = ref.tag
        return urlFor(
            serverUrl,
            "/Items/${encodePath(ref.itemId)}/Images/${encodePath(ref.imageType)}",
            query,
        )
    }

    fun fetchViews(serverUrl: String, token: String, userId: String): List<JellyfinItem> {
        val body = jsonObject(
            rawRequest(
                serverUrl, "GET", "/Users/${encodePath(userId)}/Views",
                query = mapOf("userId" to userId),
                token = token,
            )
        )
        return parseItems(body)
    }

    fun fetchResume(serverUrl: String, token: String, userId: String, limit: Int = 12): List<JellyfinItem> {
        val body = jsonObject(
            rawRequest(
                serverUrl, "GET", "/Users/${encodePath(userId)}/Items/Resume",
                query = mapOf(
                    "userId" to userId,
                    "limit" to limit.toString(),
                    "recursive" to "true",
                    "mediaTypes" to "Video,Audio",
                    "fields" to "Overview,PrimaryImageAspectRatio",
                ),
                token = token,
            )
        )
        return parseItems(body).map {
            if (it.playedPercentage <= 0.0 && it.durationMs > 0 && it.positionMs > 0) {
                it.copy(playedPercentage = it.positionMs * 100.0 / it.durationMs)
            } else it
        }
    }

    fun fetchChildren(
        serverUrl: String,
        token: String,
        userId: String,
        parentId: String,
        parentType: String,
        seriesId: String = "",
    ): List<JellyfinItem> {
        val path: String
        val query = LinkedHashMap<String, String>()
        when {
            parentType.equals("Series", true) -> {
                path = "/Shows/${encodePath(parentId)}/Seasons"
                query["userId"] = userId
                query["fields"] = "Overview,PrimaryImageAspectRatio"
            }
            parentType.equals("Season", true) && seriesId.isNotBlank() -> {
                path = "/Shows/${encodePath(seriesId)}/Episodes"
                query["seasonId"] = parentId
                query["userId"] = userId
                query["fields"] = "Overview,PrimaryImageAspectRatio"
            }
            else -> {
                path = "/Users/${encodePath(userId)}/Items"
                query["parentId"] = parentId
                query["userId"] = userId
                query["recursive"] = "false"
                query["sortBy"] = "SortName"
                query["sortOrder"] = "Ascending"
                query["fields"] = "Overview,PrimaryImageAspectRatio"
                query["limit"] = "200"
            }
        }
        val body = jsonObject(rawRequest(serverUrl, "GET", path, query = query, token = token))
        return parseItems(body)
    }

    private fun permissiveProfile(): JSONObject {
        val directVideo = JSONObject()
            .put("Container", "mp4,m4v,mov,mkv,webm,avi,ts,m2ts,flv,wmv,mpg,mpeg,3gp,ogv")
            .put("Type", "Video")
            .put("VideoCodec", "h264,hevc,vp8,vp9,av1,mpeg2video,mpeg4,wmv3,vc1")
            .put("AudioCodec", "aac,mp3,ac3,eac3,dts,truehd,flac,opus,vorbis,alac,pcm_s16le,pcm_s24le,pcm_s32le,wmav2")
        val directAudio = JSONObject()
            .put("Container", "mp3,aac,m4a,m4b,flac,alac,wav,ogg,opus,wma")
            .put("Type", "Audio")
            .put("AudioCodec", "aac,mp3,flac,alac,opus,vorbis,pcm_s16le,pcm_s24le,pcm_s32le,wmav2")
        val transVideo = JSONObject()
            .put("Container", "ts")
            .put("Type", "Video")
            .put("VideoCodec", "h264")
            .put("AudioCodec", "aac")
            .put("Protocol", "hls")
            .put("Context", "Streaming")
            .put("MaxAudioChannels", "2")
            .put("BreakOnNonKeyFrames", true)
        val transAudio = JSONObject()
            .put("Container", "mp3")
            .put("Type", "Audio")
            .put("AudioCodec", "mp3")
            .put("Protocol", "http")
            .put("Context", "Streaming")
        val subVtt = JSONObject().put("Format", "vtt").put("Method", "External")
        val subSrt = JSONObject().put("Format", "srt").put("Method", "External")
        return JSONObject()
            .put("Name", "HYPlayer")
            .put("MaxStreamingBitrate", MAX_BITRATE)
            .put("DirectPlayProfiles", JSONArray().put(directVideo).put(directAudio))
            .put("TranscodingProfiles", JSONArray().put(transVideo).put(transAudio))
            .put("CodecProfiles", JSONArray())
            .put("SubtitleProfiles", JSONArray().put(subVtt).put(subSrt))
    }

    private fun playbackInfoBody(userId: String, withProfile: Boolean): JSONObject {
        val o = JSONObject()
            .put("UserId", userId)
            .put("MaxStreamingBitrate", MAX_BITRATE)
            .put("EnableDirectPlay", true)
            .put("EnableDirectStream", true)
            .put("EnableTranscoding", true)
            .put("AutoOpenLiveStream", true)
        if (withProfile) o.put("DeviceProfile", permissiveProfile())
        return o
    }

    private fun buildAbsoluteUrl(serverUrl: String, raw: String): String {
        if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) return raw
        return serverUrl.trimEnd('/') + (if (raw.startsWith("/")) raw else "/$raw")
    }

    fun resolvePlayback(
        serverUrl: String,
        token: String,
        userId: String,
        itemId: String,
        item: JellyfinItem?,
        requestedStartMs: Long = 0L,
    ): JellyfinPlayback {
        val path = "/Items/${encodePath(itemId)}/PlaybackInfo"
        val query = mapOf("userId" to userId)
        val bodyText: String = try {
            rawRequest(serverUrl, "POST", path, query = query, token = token, body = playbackInfoBody(userId, true))
        } catch (e: JellyfinHttpException) {
            // Older/newer servers occasionally reject parts of a client profile;
            // retry once without the profile and let Jellyfin use defaults.
            if (e.status == 400 || e.status == 422) {
                rawRequest(serverUrl, "POST", path, query = query, token = token, body = playbackInfoBody(userId, false))
            } else throw e
        }
        val root = jsonObject(bodyText)
        root.optString("ErrorCode").takeIf { it.isNotBlank() }?.let {
            throw IOException("服务器拒绝播放：$it")
        }
        val sources = root.optJSONArray("MediaSources") ?: JSONArray()
        if (sources.length() == 0) throw IOException("此媒体没有可播放的媒体源")
        var chosen: JSONObject? = null
        var chosenIdx = 0
        for (i in 0 until sources.length()) {
            val s = sources.optJSONObject(i) ?: continue
            if (s.optBoolean("SupportsDirectPlay", false)) {
                chosen = s
                chosenIdx = i
                break
            }
        }
        if (chosen == null) {
            for (i in 0 until sources.length()) {
                val s = sources.optJSONObject(i) ?: continue
                if (s.optBoolean("SupportsDirectStream", false) && !s.optString("DirectStreamUrl").isNullOrBlank()) {
                    chosen = s
                    chosenIdx = i
                    break
                }
            }
        }
        if (chosen == null) {
            chosen = sources.optJSONObject(0)
            chosenIdx = 0
        }
        val src = chosen ?: throw IOException("此媒体没有可播放的媒体源")
        val sourceId = src.optString("Id").ifBlank { itemId }
        val playSessionId = root.optString("PlaySessionId")
        val container = src.optString("Container").ifBlank { item?.container.orEmpty() }
        val isAudio = item?.type.equals("Audio", true) || item?.type.equals("AudioBook", true) ||
            !hasVideoStream(src)
        val supportsDirect = src.optBoolean("SupportsDirectPlay", false)
        val directStreamUrl = src.optString("DirectStreamUrl")
        val transcodeUrl = src.optString("TranscodingUrl")
        val supportsTranscode = src.optBoolean("SupportsTranscoding", false)

        var url: String
        var isDirect: Boolean
        var isHls: Boolean
        if (supportsDirect) {
            val q = LinkedHashMap<String, String>()
            q["MediaSourceId"] = sourceId
            if (container.isNotBlank()) q["Container"] = container.split(",").first().trim()
            q["Static"] = "true"
            if (playSessionId.isNotBlank()) q["PlaySessionId"] = playSessionId
            val route = if (isAudio) "/Audio/${encodePath(itemId)}/stream" else "/Videos/${encodePath(itemId)}/stream"
            url = urlFor(serverUrl, route, q)
            isDirect = true
            isHls = false
        } else if (directStreamUrl.isNotBlank() && src.optBoolean("SupportsDirectStream", false)) {
            url = buildAbsoluteUrl(serverUrl, directStreamUrl)
            isDirect = true
            isHls = isHlsUrl(url)
        } else if (transcodeUrl.isNotBlank() && supportsTranscode) {
            url = buildAbsoluteUrl(serverUrl, transcodeUrl)
            isDirect = false
            isHls = isHlsUrl(url) || src.optString("Protocol").equals("hls", true)
        } else if (directStreamUrl.isNotBlank()) {
            url = buildAbsoluteUrl(serverUrl, directStreamUrl)
            isDirect = true
            isHls = isHlsUrl(url)
        } else if (transcodeUrl.isNotBlank()) {
            url = buildAbsoluteUrl(serverUrl, transcodeUrl)
            isDirect = false
            isHls = isHlsUrl(url)
        } else {
            val q = LinkedHashMap<String, String>()
            q["MediaSourceId"] = sourceId
            if (container.isNotBlank()) q["Container"] = container.split(",").first().trim()
            q["Static"] = "true"
            val route = if (isAudio) "/Audio/${encodePath(itemId)}/stream" else "/Videos/${encodePath(itemId)}/stream"
            url = urlFor(serverUrl, route, q)
            isDirect = true
            isHls = false
        }

        val durationTicks = src.optLong("RunTimeTicks", 0L)
        val durationMs = if (durationTicks > 0) durationTicks / 10_000L else (item?.durationMs ?: 0L)
        var startMs = requestedStartMs.coerceAtLeast(0L)
        if (item != null && item.positionMs > 0 && item.durationMs > 0) {
            val pct = item.positionMs * 100.0 / item.durationMs
            if (pct > 0.5 && pct < 98.0 && requestedStartMs <= 0L) startMs = item.positionMs
        }
        val displayTitle = item?.playerTitle() ?: "Jellyfin 视频"
        return JellyfinPlayback(
            url = url,
            itemId = itemId,
            title = displayTitle,
            isDirectPlay = isDirect,
            isHls = isHls || url.contains(".m3u8", true),
            startPositionMs = startMs,
            durationMs = durationMs,
            mediaSourceId = sourceId,
            playSessionId = playSessionId,
        ).also {
            // chosenIdx is kept for future multi-version selection UI.
            if (chosenIdx < 0) Unit
        }
    }

    private fun hasVideoStream(source: JSONObject): Boolean {
        val streams = source.optJSONArray("MediaStreams") ?: return true
        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            if (s.optString("Type").equals("Video", true)) return true
        }
        return false
    }

    fun isHlsUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains(".m3u8")
    }

    /** True when this URL is a Jellyfin direct-play file (seekable, pre-generable). */
    fun isDirectPlayUri(context: Context, uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return false
        if (isHlsUrl(uri.toString())) return false
        if (!JellyfinServerStore.ownsUri(context, uri)) return false
        val raw = uri.toString()
        val path = uri.path.orEmpty().lowercase()
        val isStream = (path.contains("/videos/") || path.contains("/audio/")) && path.contains("/stream")
        if (!isStream) return false
        val q = uri.getQueryParameter("Static") ?: uri.getQueryParameter("static")
        return q.equals("true", true) || raw.contains("static=true", true)
    }

    fun friendlyError(t: Throwable): String {
        return when (t) {
            is JellyfinHttpException -> when (t.status) {
                400, 422 -> "服务器无法处理请求（${t.serverMessage ?: t.status}）"
                401 -> "登录凭据已失效，请重新登录"
                403 -> "当前账号没有访问此内容的权限"
                404 -> "服务器未找到内容，请确认地址是 Jellyfin 服务器"
                429 -> "请求过于频繁，请稍后再试"
                500, 502, 503, 504 -> "Jellyfin 服务器暂时不可用（${t.status}）"
                else -> "服务器返回 ${t.status}${if (t.serverMessage.isNullOrBlank()) "" else "：${t.serverMessage}"}"
            }
            is UnknownHostException -> "找不到服务器，请检查地址和网络连接"
            is SocketTimeoutException -> "连接超时，请确认服务器已启动且在同一网络"
            is ConnectException -> "无法连接服务器，请检查地址和端口"
            is SSLException -> "HTTPS 证书不受信任；可改用 http:// 或使用受信任证书"
            else -> t.message?.takeIf { it.isNotBlank() } ?: "连接失败"
        }
    }
}

/** Lightweight application context holder for header construction. */
object AppContextHolder {
    @Volatile var context: Context? = null
        private set

    fun init(context: Context) {
        this.context = context.applicationContext
    }
}