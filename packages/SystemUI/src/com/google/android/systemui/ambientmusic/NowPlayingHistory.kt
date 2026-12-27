/*
 * Copyright (C) 2026 The ArcvelleOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.systemui.ambientmusic

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.UserHandle
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject

/** Called only on the controller's serialized history dispatcher after user unlock. */
internal class NowPlayingHistory(private val context: Context) :
    SQLiteOpenHelper(
        context.createCredentialProtectedStorageContext(),
        "now_playing_pending.db",
        null,
        1,
    ) {
    // While the relay is disconnected, inserting another item cannot change a full page.
    private var pageFull = false

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE pending (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "stamp INTEGER UNIQUE NOT NULL, entry TEXT NOT NULL)"
        )
        // Import the old newest-first history once, in playback order.
        val raw = readPage()
        if (raw.isNullOrBlank()) return
        val previous = runCatching { JSONArray(raw) }.getOrNull() ?: return
        val seen = mutableSetOf<Long>()
        for (i in previous.length() - 1 downTo 0) {
            val item = previous.optJSONObject(i) ?: continue
            val stamp = item.optLong("timestamp")
            if (!item.has("queueId") && stamp > 0 && seen.add(stamp)) {
                insert(db, item)
            }
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun append(entry: JSONObject) {
        insert(writableDatabase, entry)
        if (!pageFull) publish()
    }

    private fun insert(db: SQLiteDatabase, entry: JSONObject) {
        // Keep a single track well below the SettingsProvider string limit, even after escaping.
        for (field in listOf("title", "rawTitle", "artist", "album")) {
            entry.put(field, entry.optString(field).take(512))
        }
        for (field in listOf("url", "coverArt")) {
            if (entry.optString(field).length > 2048) entry.put(field, "")
        }
        if (entry.toString().length > MAX_CHARS - 128) {
            entry.put("coverArt", "").put("url", "")
        }
        val values = ContentValues().apply {
            put("stamp", entry.getLong("timestamp"))
            put("entry", entry.toString())
        }
        db.insertOrThrow("pending", null, values)
    }

    fun acknowledge(ids: LongArray) {
        if (ids.isEmpty() || ids.size > PAGE_SIZE) return
        // Never acknowledge by timestamp or high-water mark. A delayed reply may arrive
        // after the user cleared history or a newer page was published.
        delete("id", ids)
    }

    fun remove(timestamps: LongArray) = delete("stamp", timestamps)

    private fun delete(column: String, values: LongArray) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            values.toList().chunked(200).forEach { chunk ->
                val placeholders = chunk.joinToString(",") { "?" }
                val args = chunk.map { it.toString() }.toTypedArray()
                db.delete("pending", "$column IN ($placeholders)", args)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        publish()
    }

    fun clear() {
        writableDatabase.delete("pending", null, null)
        publish()
    }

    private fun readPage(): String? =
        Settings.Secure.getStringForUser(
            context.contentResolver,
            Settings.Secure.NOW_PLAYING_HISTORY,
            UserHandle.USER_SYSTEM,
        )

    // The setting is a bounded delivery window. The database owns every unconfirmed row.
    fun publish(refresh: Boolean = false) {
        pageFull = false
        var limited = false
        val page = JSONArray()
        var length = 2
        readableDatabase.rawQuery(
            "SELECT id, entry FROM pending ORDER BY id LIMIT $PAGE_SIZE", null
        ).use { rows ->
            while (rows.moveToNext()) {
                val item = JSONObject(rows.getString(1)).put("queueId", rows.getLong(0))
                length += item.toString().length + 1
                if (length > MAX_CHARS) {
                    limited = true
                    break
                }
                page.put(item)
            }
        }
        val value = page.toString()
        if (readPage() != value) {
            check(
                Settings.Secure.putStringForUser(
                    context.contentResolver,
                    Settings.Secure.NOW_PLAYING_HISTORY,
                    value,
                    UserHandle.USER_SYSTEM,
                )
            ) { "Unable to publish Now Playing history" }
        } else if (refresh && page.length() != 0) {
            // The relay may already be bound when SystemUI restarts.
            context.contentResolver.notifyChange(
                Settings.Secure.getUriFor(Settings.Secure.NOW_PLAYING_HISTORY), null
            )
        }
        pageFull = limited || page.length() == PAGE_SIZE
    }

    private companion object {
        const val MAX_CHARS = 24 * 1024
        const val PAGE_SIZE = 40
    }
}
