package com.walkman.tv.source.builtin

import android.util.Log
import com.walkman.tv.data.model.Quality
import com.walkman.tv.data.model.SourceID
import com.walkman.tv.data.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Direct public playback endpoints used as a last-resort fallback.
 *
 * The KG/TX request shapes are adapted from the public-provider implementations in
 * MoTeam-cn/Music-Api (Apache-2.0): https://github.com/MoTeam-cn/Music-Api
 * Only a URL returned by the platform endpoint is accepted. Empty/restricted responses
 * fail closed; this resolver does not synthesize protected URLs or bypass entitlements.
 */
class BuiltInResolver(client: OkHttpClient) {

    data class ResolvedURL(
        val url: String,
        val warning: String? = null,
        val actualQuality: Quality? = null,
    )
    class ResolveException(message: String) : Exception(message)

    private val client = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    suspend fun resolve(track: Track, quality: Quality): ResolvedURL = withContext(Dispatchers.IO) {
        when (track.source) {
            SourceID.KW -> resolveKuwo(track.songmid, quality)
            SourceID.WY -> ResolvedURL(resolveNetEase(track.songmid), actualQuality = quality)
            SourceID.KG -> resolveKugou(track, quality)
            SourceID.TX -> resolveQQMusic(track.songmid, quality)
            else -> throw ResolveException("內建直連暫不支援 ${track.source.displayName}")
        }
    }

    // MARK: Kuwo

    private fun kuwoBR(q: Quality) = when (q) {
        Quality.K128 -> "128kmp3"
        Quality.K320 -> "320kmp3"
        Quality.FLAC -> "2000kflac"
        Quality.FLAC24, Quality.HIRES, Quality.ATMOS, Quality.ATMOS_PLUS, Quality.MASTER -> "4000khires"
    }

    private fun resolveKuwo(songmid: String, quality: Quality): ResolvedURL {
        val preferred = kuwoBR(quality)
        var lastDRM: String? = null
        for (br in orderedKuwoBRs(preferred)) {
            runCatching { kuwoConvertURL3(songmid, br) }.getOrNull()?.let { u ->
                if (isKuwoDRMPlaceholder(u)) lastDRM = u else return ResolvedURL(u, actualQuality = qualityForKuwoBR(br))
            }
        }
        runCatching { kuwoConvertURLLegacy(songmid, preferred) }.getOrNull()?.let { u ->
            if (isKuwoDRMPlaceholder(u)) lastDRM = u else return ResolvedURL(u, actualQuality = quality)
        }
        lastDRM?.let {
            return ResolvedURL(it, "酷我對未授權的請求只會回傳 DRM 佔位音訊。")
        }
        throw ResolveException("此曲目可能是 VIP 或受限制的歌曲")
    }

    private fun qualityForKuwoBR(br: String): Quality = when (br) {
        "128kmp3" -> Quality.K128
        "320kmp3" -> Quality.K320
        "2000kflac" -> Quality.FLAC
        else -> Quality.HIRES
    }

    private fun orderedKuwoBRs(br: String): List<String> {
        val cascade = listOf("4000khires", "2000kflac", "320kmp3", "128kmp3")
        val idx = cascade.indexOf(br)
        return if (idx < 0) listOf(br) + cascade else cascade.subList(idx, cascade.size) + cascade.subList(0, idx)
    }

    private fun kuwoConvertURL3(songmid: String, br: String): String? {
        val url = "http://antiserver.kuwo.cn/anti.s?type=convert_url3&format=mp3&response=url&rid=$songmid&br=$br"
        val body = get(url) ?: return null
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (json.optInt("code", 200) != 200) return null
        return json.optString("url").ifEmpty { null }
    }

    private fun kuwoConvertURLLegacy(songmid: String, br: String): String? {
        val text = get("http://antiserver.kuwo.cn/anti.s?format=mp3&rid=$songmid&type=convert_url&response=url&br=$br")?.trim()
            ?: return null
        return if (text.startsWith("http")) text else null
    }

    private fun isKuwoDRMPlaceholder(url: String): Boolean =
        url.substringAfterLast('/').substringBefore('?') in KUWO_DRM_PLACEHOLDERS

    // MARK: Kugou — public mobile playInfo endpoint; only accepts returned free URLs.

    private fun resolveKugou(track: Track, quality: Quality): ResolvedURL {
        val hash = track.extras["hash"]?.takeIf { it.isNotBlank() }
            ?: track.songmid.takeIf { it.isNotBlank() }
            ?: throw ResolveException("酷狗曲目缺少 FileHash")
        val url = "http://m.kugou.com/app/i/getSongInfo.php?cmd=playInfo&hash=$hash"
        val json = runCatching { JSONObject(get(url) ?: throw ResolveException("酷狗沒有回傳播放資料")) }
            .getOrElse { throw ResolveException("酷狗播放解析失敗：${it.message}") }
        if (json.optInt("pay_type", 0) != 0) {
            throw ResolveException("此酷狗曲目需要會員或付費權限")
        }
        val playUrl = json.optString("url").ifEmpty { null }
            ?: throw ResolveException("酷狗未提供可播放的免費串流")
        val bitrate = json.optInt("bitRate", 128)
        val actual = if (bitrate >= 256) Quality.K320 else Quality.K128
        return ResolvedURL(playUrl, actualQuality = actual)
    }

    // MARK: QQ Music — public vkey endpoint. Blank purl means unavailable to this session.

    private fun resolveQQMusic(songmid: String, quality: Quality): ResolvedURL {
        if (songmid.isBlank()) throw ResolveException("QQ 音樂曲目缺少 songmid")
        val candidates = when (quality) {
            Quality.K128 -> listOf("M500" to Quality.K128)
            Quality.K320 -> listOf("M800" to Quality.K320, "M500" to Quality.K128)
            Quality.FLAC, Quality.FLAC24, Quality.HIRES, Quality.ATMOS, Quality.ATMOS_PLUS, Quality.MASTER ->
                listOf("F000" to Quality.FLAC, "M800" to Quality.K320, "M500" to Quality.K128)
        }
        var lastError = "QQ 音樂沒有回傳可播放串流"
        for ((fileType, actualQuality) in candidates) {
            val guid = (System.currentTimeMillis() % 1_000_000_000L).toString()
            // QQ's vkey endpoint needs the requested file name as well as songmid.
            // Without it, M500/M800/F000 retries send identical requests and the server
            // may return an empty purl even when a lower public tier is available.
            val extension = if (fileType == "F000") "flac" else "mp3"
            val fileName = "$fileType$songmid$songmid.$extension"
            val param = JSONObject()
                .put("guid", guid)
                .put("songmid", JSONArray().put(songmid))
                .put("songtype", JSONArray().put(0))
                .put("filename", JSONArray().put(fileName))
                .put("uin", "0")
                .put("loginflag", 1)
                .put("platform", "20")
            val requestJson = JSONObject()
                .put("comm", JSONObject().put("ct", 24).put("cv", 0))
                .put("req_1", JSONObject()
                    .put("module", "vkey.GetVkeyServer")
                    .put("method", "CgiGetVkey")
                    .put("param", param)
                )
            val response = try {
                postJson(QQ_VKEY_URL, requestJson.toString())
            } catch (error: Exception) {
                lastError = "QQ 音樂連線失敗：${error.message}"
                continue
            }
            val data = runCatching {
                JSONObject(response).optJSONObject("req_1")?.optJSONObject("data")
            }.getOrNull()
            val info = data?.optJSONArray("midurlinfo")?.optJSONObject(0)
            val purl = info?.optString("purl").orEmpty()
            if (purl.isBlank()) {
                lastError = "QQ 音樂此音質目前無法公開播放"
                continue
            }
            val sip = data?.optJSONArray("sip")?.optString(0).orEmpty()
                .ifBlank { "https://dl.stream.qqmusic.qq.com/" }
            val playUrl = if (purl.startsWith("http://") || purl.startsWith("https://")) purl else sip + purl
            return ResolvedURL(playUrl, actualQuality = actualQuality)
        }
        throw ResolveException(lastError)
    }

    // MARK: NetEase

    private fun resolveNetEase(songmid: String): String {
        val req = Request.Builder()
            .url("https://music.163.com/song/media/outer/url?id=$songmid.mp3")
            .header("User-Agent", UA)
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code in REDIRECT_CODES) {
                val location = resp.header("Location") ?: throw ResolveException("網易雲轉址未提供 Location")
                val resolved = resolveRedirectUrl(resp.request.url, location)
                if (resolved.contains("/404")) throw ResolveException("此曲目可能是 VIP 或受限制的歌曲")
                return resolved
            }
            // Some edge/CDN responses serve the audio directly instead of redirecting.
            val contentType = resp.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
            if (resp.isSuccessful && (contentType.startsWith("audio/") || contentType == "application/octet-stream")) {
                return resp.request.url.toString()
            }
            throw ResolveException("網易雲播放解析 HTTP ${resp.code}（${contentType.ifBlank { "unknown content type" }}）")
        }
    }

    /**
     * Resolve API GET redirects explicitly. This client intentionally disables OkHttp's
     * automatic redirect handling so API responses can be inspected; without this loop,
     * Kuwo/Kugou endpoints returning 301/302/307/308 are mistaken for empty responses.
     */
    private fun get(url: String): String? {
        var currentUrl = url
        for (redirectCount in 0..MAX_REDIRECTS) {
            val req = Request.Builder().url(currentUrl).header("User-Agent", UA).build()
            client.newCall(req).execute().use { resp ->
                if (resp.code in REDIRECT_CODES) {
                    val location = resp.header("Location")
                        ?: throw ResolveException("${resp.request.url.host} 轉址未提供 Location")
                    if (redirectCount == MAX_REDIRECTS) {
                        throw ResolveException("${resp.request.url.host} 轉址次數超過上限")
                    }
                    currentUrl = resolveRedirectUrl(resp.request.url, location)
                    Log.d(TAG, "GET redirect ${resp.request.url.host} -> ${currentUrl.substringBefore('/', currentUrl)}")
                } else {
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "GET ${resp.request.url.host} failed with HTTP ${resp.code}")
                        return null
                    }
                    return resp.body?.string()
                }
            }
        }
        throw ResolveException("API 轉址次數超過上限")
    }

    private fun resolveRedirectUrl(base: okhttp3.HttpUrl, location: String): String {
        val target = base.resolve(location) ?: throw ResolveException("無效的轉址網址")
        if (target.scheme != "http" && target.scheme != "https") {
            throw ResolveException("不支援的轉址協定")
        }
        return target.toString()
    }

    private fun postJson(url: String, body: String): String {
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val requestBody = body.toRequestBody(mediaType)
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Referer", "https://y.qq.com/")
            .post(requestBody)
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw ResolveException("HTTP ${resp.code}")
            return resp.body?.string() ?: throw ResolveException("空白回應")
        }
    }

    private companion object {
        const val TAG = "BuiltInResolver"
        const val MAX_REDIRECTS = 5
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        const val UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X)"
        const val QQ_VKEY_URL = "https://u.y.qq.com/cgi-bin/musicu.fcg"
        val KUWO_DRM_PLACEHOLDERS = setOf("588957081.mp3")
    }
}
