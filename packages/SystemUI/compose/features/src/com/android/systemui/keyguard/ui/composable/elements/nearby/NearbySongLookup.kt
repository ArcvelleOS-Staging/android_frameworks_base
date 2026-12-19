/*
 * Copyright (C) 2026 The ArcvelleOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.systemui.keyguard.ui.composable.elements.nearby

import java.net.URI
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

/** Online matching for a locally computed signature. Never pass PCM or a stable device ID. */
internal object NearbySongLookup {
    fun find(signature: ShazamSignatureGenerator.SignatureResult, eligible: () -> Boolean): String? {
        val now = System.currentTimeMillis()
        val body = JSONObject()
            .put("signature", JSONObject()
                .put("samplems", signature.sampleMs)
                .put("timestamp", now)
                .put("uri", signature.uri))
            .put("timestamp", now)
            .toString().toByteArray(Charsets.UTF_8)
        val endpoint = "https://amp.shazam.com/discovery/v5/en/US/android/-/tag/" +
            UUID.randomUUID() + "/" + UUID.randomUUID() +
            "?sync=true&webv3=true&sampling=true&connected=&shazamapiversion=v3"
        val conn = URI.create(endpoint).toURL().openConnection() as HttpsURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.connectTimeout = 4000
            conn.readTimeout = 5000
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("User-Agent", "ArcvelleOS/1.0 (Android)")
            conn.setFixedLengthStreamingMode(body.size)
            if (!eligible()) return null
            conn.outputStream.use { out ->
                if (!eligible()) return null
                out.write(body)
            }
            if (conn.responseCode != 200) return null
            val text = conn.inputStream.bufferedReader().use { reader ->
                val response = StringBuilder()
                val buf = CharArray(4096)
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    if (response.length + n > 512 * 1024) return null
                    response.append(buf, 0, n)
                }
                response.toString()
            }
            return label(JSONObject(text))
        } finally {
            conn.disconnect()
        }
    }

    internal fun label(response: JSONObject): String? {
        val track = response.optJSONObject("track") ?: return null
        fun field(key: String) = (track.opt(key) as? String)
            ?.replace(Regex("[\\p{Cc}\\p{Cf}]+"), " ")?.trim()?.take(128).orEmpty()
        val title = field("title")
        if (title.isBlank()) return null
        val artist = field("subtitle")
        return if (artist.isBlank() || title == artist) title else "$title \u2013 $artist"
    }
}
