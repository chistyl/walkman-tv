package com.walkman.tv.source

import java.security.MessageDigest

/**
 * In-memory cooldown for URLs that resolved but failed in ExoPlayer.
 * A successful READY event clears the cooldown. URLs are stored as hashes so signed
 * query parameters are not retained in this registry.
 */
internal class SourceHealthRegistry(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
) {
    private val failedUntil = mutableMapOf<String, Long>()

    @Synchronized
    fun isCoolingDown(url: String): Boolean {
        val key = key(url)
        val until = failedUntil[key] ?: return false
        if (nowMs() >= until) {
            failedUntil.remove(key)
            return false
        }
        return true
    }

    @Synchronized
    fun reportFailure(url: String) {
        failedUntil[key(url)] = nowMs() + cooldownMs
    }

    @Synchronized
    fun reportSuccess(url: String) {
        failedUntil.remove(key(url))
    }

    private fun key(url: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    companion object {
        const val DEFAULT_COOLDOWN_MS = 3 * 60 * 1000L
    }
}
