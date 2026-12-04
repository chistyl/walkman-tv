package com.walkman.tv.source

import android.util.Log
import com.walkman.tv.data.model.Quality
import com.walkman.tv.data.model.ScriptCapabilities
import com.walkman.tv.data.model.SourceID
import com.walkman.tv.data.model.Track
import com.walkman.tv.data.model.UserScript
import com.walkman.tv.source.builtin.BuiltInResolver
import com.walkman.tv.source.js.JsScriptRuntime
import com.walkman.tv.source.js.ScriptHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Owns loaded user scripts and resolves play URLs, ported from iOS `SourceManager`.
 * Resolve order: user script (with quality cascade) → other-source search → built-in direct.
 */
class SourceManager(
    private val preload: String,
    private val http: ScriptHttpClient,
    private val otherSourceFinder: OtherSourceFinder,
    private val builtIn: BuiltInResolver,
) {
    data class LoadedScript(
        val script: UserScript,
        val runtime: JsScriptRuntime,
        val capabilities: ScriptCapabilities,
    )

    private val _loaded = MutableStateFlow<List<LoadedScript>>(emptyList())
    val loaded: StateFlow<List<LoadedScript>> = _loaded.asStateFlow()

    @Volatile var fallbackEnabled: Boolean = true

    private val healthRegistry = SourceHealthRegistry()

    /** PlaybackController reports only actual ExoPlayer outcomes, not URL-resolution success. */
    fun reportPlaybackSuccess(url: String) = healthRegistry.reportSuccess(url)

    fun reportPlaybackFailure(url: String) = healthRegistry.reportFailure(url)

    private fun checkedPlayUrl(raw: String?): String {
        val url = PlayUrlValidator.requireHttpUrl(raw)
        if (healthRegistry.isCoolingDown(url)) {
            throw SourceException("此播放網址近期播放失敗，暫時略過並改試其他來源")
        }
        return url
    }

    class SourceException(message: String) : Exception(message)

    suspend fun load(script: UserScript): Result<ScriptCapabilities> {
        return try {
            val runtime = JsScriptRuntime(script, preload, http)
            val caps = runtime.load()
            // Replace the previous runtime only after the new script has loaded successfully.
            // Always tear down the old QuickJS context; otherwise repeated source edits/reloads
            // leak native contexts and their dedicated executors for the lifetime of the process.
            val previous = _loaded.value.filter { it.script.id == script.id }
            _loaded.value = _loaded.value.filter { it.script.id != script.id } +
                LoadedScript(script, runtime, caps)
            previous.forEach { old ->
                runCatching { old.runtime.destroy() }
                    .onFailure { Log.w(TAG, "replaced runtime '${old.script.name}' teardown failed: ${it.message}") }
            }
            Result.success(caps)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "load failed: ${e.message}")
            Result.failure(e)
        }
    }

    fun unload(scriptId: String) {
        // Remove the runtime from discovery first so no new playback/lyric request can acquire it.
        // Existing QuickJS work is then drained and its native context is destroyed on its own
        // single-thread dispatcher by JsScriptRuntime.destroy().
        val removed = _loaded.value.filter { it.script.id == scriptId }
        _loaded.value = _loaded.value.filter { it.script.id != scriptId }
        removed.forEach { loaded ->
            runCatching { loaded.runtime.destroy() }
                .onFailure { Log.w(TAG, "unload '${loaded.script.name}' failed: ${it.message}") }
        }
    }

    private suspend fun <T> attempt(block: suspend () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }

    private fun scriptsFor(source: SourceID, action: String): List<LoadedScript> =
        _loaded.value.filter { it.capabilities.sources[source]?.actions?.contains(action) == true }

    private fun scriptFor(source: SourceID, action: String): LoadedScript? =
        scriptsFor(source, action).firstOrNull()

    /** Resolve a play URL — mirrors `resolveMusicURL`. */
    suspend fun resolveMusicURL(track: Track, quality: Quality? = null): ResolvedTrack {
        val preferred = quality ?: Quality.K320

        val scripts = scriptsFor(track.source, "musicUrl")
        scripts.forEachIndexed { scriptIdx, ls ->
            val scriptQs = ls.capabilities.sources[track.source]?.qualities?.toSet() ?: emptySet()
            val first = pickPlayQuality(preferred, track.qualities.toSet(), scriptQs)
            val cascade = qualityCascade(first, track.qualities.toSet(), scriptQs)
            for ((idx, q) in cascade.withIndex()) {
                var timedOut = false
                attempt { resolveViaScript(track, q, ls) }
                    .onSuccess { url ->
                        val warn = when {
                            scriptIdx > 0 -> "已切換至音源「${ls.script.name}」"
                            idx > 0 -> "${first.displayName} 遠端不支援，已降低至 ${q.displayName}"
                            else -> null
                        }
                        return ResolvedTrack(url, ResolveOrigin.Script(ls.script.name), q, warn)
                    }
                    .onFailure {
                        Log.d(TAG, "script '${ls.script.name}' @${q.key} failed: ${it.message}")
                        timedOut = it is JsScriptRuntime.ScriptTimeoutException
                    }
                // An unresponsive script won't answer at a lower tier either; don't wait out the
                // timeout once per tier (that was up to a minute of silence per song).
                if (timedOut) break
            }
        }

        tryOtherSources(track, preferred)?.let { return it }

        // Treat the built-in public endpoints as automatic providers, not as a user-toggle
        // fallback. This lets KW/WY tracks play without asking the user to import a script.
        // A DRM/entitlement placeholder is never accepted as a playable URL.
        val qForFallback = if (track.qualities.contains(preferred)) preferred else (track.qualities.firstOrNull() ?: Quality.K128)
        attempt {
            builtIn.resolve(track, qForFallback).also { result ->
                if (result.warning?.contains("DRM", ignoreCase = true) == true) {
                    throw SourceException("此曲目沒有可用的免費播放串流")
                }
            }.let { result ->
                result.copy(url = checkedPlayUrl(result.url))
            }
        }.getOrNull()?.let { res ->
            return ResolvedTrack(res.url, ResolveOrigin.DirectFallback, res.actualQuality ?: qForFallback, res.warning)
        }

        if (scriptFor(track.source, "musicUrl") == null) {
            throw SourceException("目前找不到可用的 ${track.source.displayName} 播放解析來源，系統已自動搜尋其他已啟用平台")
        }
        throw SourceException("這首 ${track.source.displayName} 歌曲目前沒有可用的播放串流，請改試其他歌曲或其他已啟用的平台")
    }

    /** Enabled online providers are supplied by the global settings switch. */
    @Volatile private var enabledSources: Set<SourceID> = SourceID.onlineSources.toSet()

    fun updateEnabledSources(sources: Set<SourceID>) {
        enabledSources = sources
    }

    private suspend fun tryOtherSources(track: Track, preferred: Quality): ResolvedTrack? {
        val alternatives = otherSourceFinder.findMatches(track, allowedSources = enabledSources)
        if (alternatives.isEmpty()) return null
        for (alt in alternatives.take(5)) {
            val altLS = scriptFor(alt.source, "musicUrl")
            if (altLS != null) {
                val q = pickPlayQuality(
                    preferred,
                    alt.qualities.toSet(),
                    altLS.capabilities.sources[alt.source]?.qualities?.toSet() ?: emptySet(),
                )
                attempt { resolveViaScript(alt, q, altLS) }.getOrNull()?.let { url ->
                    val warn = "原本的 ${track.source.displayName} 音源無法取得播放網址，已切換至 ${alt.source.displayName}"
                    return ResolvedTrack(url, ResolveOrigin.OtherSource(alt.source), q, warn)
                }
            }

            // Try built-in endpoints on matching alternative results as well. This covers
            // KW/WY/KG/TX without requiring an imported provider script.
            val altQuality = alt.qualities.firstOrNull() ?: Quality.K128
            attempt {
                builtIn.resolve(alt, altQuality).also { result ->
                    if (result.warning?.contains("DRM", ignoreCase = true) == true) {
                        throw SourceException("alternative source returned a restricted placeholder")
                    }
                }.let { result -> result.copy(url = checkedPlayUrl(result.url)) }
            }.getOrNull()?.let { resolved ->
                val warn = "原本的 ${track.source.displayName} 音源無法取得播放網址，已自動切換至 ${alt.source.displayName}"
                return ResolvedTrack(
                    resolved.url,
                    ResolveOrigin.OtherSource(alt.source),
                    resolved.actualQuality ?: altQuality,
                    resolved.warning ?: warn,
                )
            }
        }
        return null
    }

    private suspend fun resolveViaScript(track: Track, quality: Quality, ls: LoadedScript): String {
        val info = JSONObject()
            .put("type", quality.key)
            .put("musicInfo", makeOldMusicInfo(track))
        val result = ls.runtime.requestAction(track.source, "musicUrl", info)
        val obj = result as? JSONObject
        val url = obj?.optJSONObject("data")?.optString("url")?.ifEmpty { null }
            ?: obj?.optString("url")?.ifEmpty { null }
        return checkedPlayUrl(url)
    }

    /** Ask a user script for lyric data — raw `{lyric, tlyric, rlyric, lxlyric}` (iOS `requestLyric`). */
    suspend fun requestLyric(track: Track): JSONObject? {
        val scripts = scriptsFor(track.source, "lyric")
        if (scripts.isEmpty()) {
            throw SourceException("沒有指令碼提供 ${track.source.displayName} 歌詞")
        }
        val info = JSONObject().put("type", "").put("musicInfo", makeOldMusicInfo(track))
        for (ls in scripts) {
            val result = try {
                ls.runtime.requestAction(track.source, "lyric", info, timeoutMs = 10_000) as? JSONObject
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "lyric script '${ls.script.name}' failed: ${e.message}")
                null
            } ?: continue

            // A script may advertise lyric support but return an empty payload for a
            // particular song. Continue to the next matching script instead of stopping.
            val hasLyrics = listOf("lyric", "lxlyric", "tlyric")
                .any { result.optString(it).isNotBlank() }
            if (hasLyrics) return result
            Log.d(TAG, "lyric script '${ls.script.name}' returned no lyric data")
        }
        return null
    }

    fun availableQualities(source: SourceID): List<Quality> {
        val set = mutableSetOf<Quality>()
        _loaded.value.forEach { it.capabilities.sources[source]?.qualities?.forEach(set::add) }
        return Quality.entries.filter { set.contains(it) }
    }

    fun supportedSources(): List<SourceID> {
        val set = mutableSetOf<SourceID>()
        _loaded.value.forEach { ls ->
            ls.capabilities.sources.forEach { (src, cap) -> if (cap.actions.contains("musicUrl")) set.add(src) }
        }
        return SourceID.entries.filter { set.contains(it) }
    }

    /** Build the v4 "old format" musicInfo a script expects (iOS `makeOldMusicInfo`). */
    fun makeOldMusicInfo(track: Track): JSONObject {
        val types = JSONArray()
        val typesObj = JSONObject()
        Quality.orderedHighToLow.filter { track.qualities.contains(it) }.forEach { q ->
            types.put(JSONObject().put("type", q.key).put("size", ""))
            typesObj.put(q.key, JSONObject().put("size", ""))
        }
        val info = JSONObject()
            .put("name", track.name)
            .put("singer", track.singer)
            .put("source", track.source.key)
            .put("songmid", track.songmid)
            .put("interval", track.intervalText)
            .put("albumName", track.albumName ?: "")
            .put("img", track.picURL ?: "")
            .put("typeUrl", JSONObject())
            .put("albumId", track.albumId ?: "")
            .put("types", types)
            .put("_types", typesObj)
        track.extras.forEach { (k, v) -> info.put(k, v) }
        return info
    }

    companion object {
        private const val TAG = "SourceManager"

        /**
         * Pick the effective playback tier — spec §3.
         *
         * Walks [Quality.orderedHighToLow] starting at [preferred], returns the first tier
         * that satisfies the per-tier eligibility rule. Falls through to [Quality.K128] —
         * the universal floor — when nothing higher passes.
         *
         * Eligibility:
         *  - Regular tiers (128k/320k/flac/flac24bit): script declares it AND the search
         *    metadata listed it.
         *  - Extended tiers (hires/atmos/atmos_plus/master): script declares it. Catalog
         *    metadata almost never reports these, so the trackQs check is bypassed.
         */
        fun pickPlayQuality(preferred: Quality, trackQs: Set<Quality>, scriptQs: Set<Quality>): Quality {
            val full = Quality.orderedHighToLow
            val startIdx = full.indexOf(preferred).coerceAtLeast(0)
            for (i in startIdx until full.size) {
                val q = full[i]
                if (q == Quality.K128) return Quality.K128 // always reachable
                if (scriptQs.contains(q) && (q.isExtendedTier || trackQs.contains(q))) return q
            }
            return Quality.K128
        }

        /**
         * Build the descending cascade from [first] to [Quality.K128] — spec §3 last paragraph.
         * Each step uses the same per-tier rule as [pickPlayQuality]; 128k is appended
         * unconditionally so we always have a final fallback to try.
         */
        fun qualityCascade(first: Quality, trackQs: Set<Quality>, scriptQs: Set<Quality>): List<Quality> {
            val full = Quality.orderedHighToLow
            val startIdx = full.indexOf(first).coerceAtLeast(0)
            val out = mutableListOf<Quality>()
            for (i in startIdx until full.size) {
                val q = full[i]
                val eligible = q == Quality.K128 ||
                    (scriptQs.contains(q) && (q.isExtendedTier || trackQs.contains(q)))
                if (eligible) out.add(q)
            }
            return out.ifEmpty { listOf(first) }
        }
    }
}
