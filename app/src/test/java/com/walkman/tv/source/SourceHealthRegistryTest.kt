package com.walkman.tv.source

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceHealthRegistryTest {
    @Test
    fun failedUrlIsSkippedUntilCooldownExpires() {
        var now = 1_000L
        val registry = SourceHealthRegistry(nowMs = { now }, cooldownMs = 5_000L)
        val url = "https://cdn.example.test/audio.mp3?token=private"

        assertFalse(registry.isCoolingDown(url))
        registry.reportFailure(url)
        assertTrue(registry.isCoolingDown(url))

        now += 4_999L
        assertTrue(registry.isCoolingDown(url))
        now += 1L
        assertFalse(registry.isCoolingDown(url))
    }

    @Test
    fun successfulPlaybackClearsFailureCooldown() {
        val registry = SourceHealthRegistry(nowMs = { 10_000L }, cooldownMs = 60_000L)
        val url = "https://cdn.example.test/audio.mp3"

        registry.reportFailure(url)
        assertTrue(registry.isCoolingDown(url))

        registry.reportSuccess(url)
        assertFalse(registry.isCoolingDown(url))
    }

    @Test
    fun cooldownIsScopedToExactUrl() {
        val registry = SourceHealthRegistry(nowMs = { 10_000L })
        registry.reportFailure("https://cdn.example.test/a.mp3")

        assertTrue(registry.isCoolingDown("https://cdn.example.test/a.mp3"))
        assertFalse(registry.isCoolingDown("https://cdn.example.test/b.mp3"))
    }
}
