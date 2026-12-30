package com.remotestream.camera.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.provider.BaseColumns
import android.provider.CallLog.Calls
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

internal object CallHistoryReader {
    private const val PAGE_SIZE = 50

    @SuppressLint("MissingPermission")
    fun read(context: Context, beforeDate: Long, beforeId: Long): JSONObject {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            return JSONObject().put("status", "permission-required")
        }
        val uri = Calls.CONTENT_URI.buildUpon()
            .appendQueryParameter(Calls.LIMIT_PARAM_KEY, (PAGE_SIZE + 1).toString())
            .build()
        val projection = arrayOf(
            BaseColumns._ID, Calls.DATE, Calls.DURATION, Calls.TYPE, Calls.NUMBER,
            Calls.CACHED_NAME, Calls.NUMBER_PRESENTATION
        )
        val selection = if (beforeDate > 0L) "(${Calls.DATE} < ? OR (${Calls.DATE} = ? AND ${BaseColumns._ID} < ?))" else null
        val args = if (selection == null) null else arrayOf(beforeDate.toString(), beforeDate.toString(), beforeId.toString())
        return try {
            context.contentResolver.query(uri, projection, selection, args, "${Calls.DATE} DESC, ${BaseColumns._ID} DESC")?.use { rows ->
                val calls = JSONArray()
                while (calls.length() < PAGE_SIZE && rows.moveToNext()) {
                    val numberVisible = rows.getInt(6) == Calls.PRESENTATION_ALLOWED
                    calls.put(JSONObject().apply {
                        put("id", rows.getLong(0))
                        put("date", rows.getLong(1))
                        put("duration", rows.getLong(2).coerceAtLeast(0L))
                        put("type", rows.getInt(3))
                        if (numberVisible) {
                            put("number", rows.getString(4)?.take(80))
                            put("name", rows.getString(5)?.take(160))
                        }
                    })
                }
                JSONObject().put("status", "ok").put("calls", calls)
                    .put("hasMore", calls.length() == PAGE_SIZE && rows.moveToNext())
            } ?: JSONObject().put("status", "unavailable")
        } catch (_: SecurityException) {
            JSONObject().put("status", "permission-required")
        } catch (_: RuntimeException) {
            JSONObject().put("status", "unavailable")
        }
    }
}
