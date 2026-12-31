package com.streamapp.receiver

import org.json.JSONObject

data class SimpleWaveUpdate(
    val versionCode: Long,
    val versionName: String,
    val downloadUrl: String,
    val sha256: String
)

object SimpleWaveUpdateManifest {
    fun parse(json: String, expectedPackage: String, installedVersion: Long): SimpleWaveUpdate {
        val manifest = JSONObject(json)
        require(manifest.getString("packageName") == expectedPackage) {
            "The update is for a different Android app."
        }
        val versionCode = manifest.getLong("versionCode")
        require(versionCode > installedVersion) { "No update is available." }
        val downloadUrl = manifest.getString("downloadUrl")
        require(downloadUrl.startsWith("https://", ignoreCase = true)) {
            "The update download must use HTTPS."
        }
        val sha256 = manifest.getString("sha256")
        require(sha256.matches(Regex("[a-fA-F0-9]{64}"))) {
            "The update manifest has an invalid SHA-256 checksum."
        }
        return SimpleWaveUpdate(
            versionCode = versionCode,
            versionName = manifest.getString("versionName"),
            downloadUrl = downloadUrl,
            sha256 = sha256.lowercase()
        )
    }
}
