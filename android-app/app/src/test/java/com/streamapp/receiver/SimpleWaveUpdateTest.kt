package com.streamapp.receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SimpleWaveUpdateTest {
    private val digest = "a".repeat(64)

    @Test
    fun acceptsNewHttpsUpdateForThisPackage() {
        val update = SimpleWaveUpdateManifest.parse(
            """{"packageName":"com.streamapp.receiver","versionCode":2,"versionName":"0.2.0","downloadUrl":"https://example.invalid/app.apk","sha256":"$digest"}""",
            "com.streamapp.receiver",
            1
        )

        assertEquals(2L, update.versionCode)
        assertEquals("0.2.0", update.versionName)
        assertEquals(digest, update.sha256)
    }

    @Test
    fun rejectsHttpDownloadsAndDowngrades() {
        val http = """{"packageName":"com.streamapp.receiver","versionCode":2,"versionName":"0.2.0","downloadUrl":"http://example.invalid/app.apk","sha256":"$digest"}"""
        val downgrade = """{"packageName":"com.streamapp.receiver","versionCode":1,"versionName":"0.1.0","downloadUrl":"https://example.invalid/app.apk","sha256":"$digest"}"""
        val badHash = """{"packageName":"com.streamapp.receiver","versionCode":2,"versionName":"0.2.0","downloadUrl":"https://example.invalid/app.apk","sha256":"not-a-digest"}"""

        assertThrows(IllegalArgumentException::class.java) {
            SimpleWaveUpdateManifest.parse(http, "com.streamapp.receiver", 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SimpleWaveUpdateManifest.parse(downgrade, "com.streamapp.receiver", 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SimpleWaveUpdateManifest.parse(badHash, "com.streamapp.receiver", 1)
        }
    }
}
