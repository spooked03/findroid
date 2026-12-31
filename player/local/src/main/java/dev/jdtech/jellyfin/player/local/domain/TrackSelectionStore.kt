package dev.jdtech.jellyfin.player.local.domain

import android.content.Context
import androidx.media3.common.C
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber

data class RememberedTrackSelection(
    val disabled: Boolean,
    val language: String? = null,
    val label: String? = null,
    val codec: String? = null,
    val streamIndex: Int? = null,
    val trackIndex: Int? = null,
    val isExternal: Boolean = false,
    val isForced: Boolean = false,
)

@Singleton
class TrackSelectionStore @Inject constructor(@ApplicationContext context: Context) {
    private val sharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getSelection(scopeKey: String, trackType: @C.TrackType Int): RememberedTrackSelection? {
        val preferenceKey = preferenceKey(scopeKey, trackType) ?: return null
        val raw = sharedPreferences.getString(preferenceKey, null) ?: return null
        return try {
            val json = JSONObject(raw)
            RememberedTrackSelection(
                disabled = json.optBoolean(KEY_DISABLED, false),
                language = json.optNullableString(KEY_LANGUAGE),
                label = json.optNullableString(KEY_LABEL),
                codec = json.optNullableString(KEY_CODEC),
                streamIndex = json.optNullableInt(KEY_STREAM_INDEX),
                trackIndex = json.optNullableInt(KEY_TRACK_INDEX),
                isExternal = json.optBoolean(KEY_IS_EXTERNAL, false),
                isForced = json.optBoolean(KEY_IS_FORCED, false),
            )
        } catch (e: JSONException) {
            Timber.w(e, "Failed to parse remembered track selection for %s", preferenceKey)
            null
        }
    }

    fun saveSelection(
        scopeKey: String,
        trackType: @C.TrackType Int,
        selection: RememberedTrackSelection,
    ) {
        val preferenceKey = preferenceKey(scopeKey, trackType) ?: return
        val now = System.currentTimeMillis()
        val json =
            JSONObject().apply {
                put(KEY_DISABLED, selection.disabled)
                selection.language?.let { put(KEY_LANGUAGE, it) }
                selection.label?.let { put(KEY_LABEL, it) }
                selection.codec?.let { put(KEY_CODEC, it) }
                selection.streamIndex?.let { put(KEY_STREAM_INDEX, it) }
                selection.trackIndex?.let { put(KEY_TRACK_INDEX, it) }
                put(KEY_IS_EXTERNAL, selection.isExternal)
                put(KEY_IS_FORCED, selection.isForced)
                put(KEY_UPDATED_AT, now)
            }
        val editor = sharedPreferences.edit().putString(preferenceKey, json.toString())
        val allEntries = sharedPreferences.all
        if (allEntries.size >= MAX_ENTRIES && !allEntries.containsKey(preferenceKey)) {
            val overflow = allEntries.size - MAX_ENTRIES + 1
            allEntries.entries
                .asSequence()
                .filter { it.key != preferenceKey }
                .map { (key, value) ->
                    val updatedAt =
                        (value as? String)?.let { raw ->
                            try {
                                JSONObject(raw).optLong(KEY_UPDATED_AT, 0L)
                            } catch (_: JSONException) {
                                0L
                            }
                        } ?: 0L
                    key to updatedAt
                }
                .sortedBy { it.second }
                .take(overflow)
                .forEach { (key, _) -> editor.remove(key) }
        }
        editor.apply()
    }

    private fun preferenceKey(scopeKey: String, trackType: @C.TrackType Int): String? {
        return when (trackType) {
            C.TRACK_TYPE_AUDIO -> "audio_$scopeKey"
            C.TRACK_TYPE_TEXT -> "subtitle_$scopeKey"
            else -> null
        }
    }

    companion object {
        private const val PREFS_NAME = "track_selection_preferences"
        private const val MAX_ENTRIES = 500
        private const val KEY_DISABLED = "disabled"
        private const val KEY_LANGUAGE = "language"
        private const val KEY_LABEL = "label"
        private const val KEY_CODEC = "codec"
        private const val KEY_STREAM_INDEX = "streamIndex"
        private const val KEY_TRACK_INDEX = "trackIndex"
        private const val KEY_IS_EXTERNAL = "isExternal"
        private const val KEY_IS_FORCED = "isForced"
        private const val KEY_UPDATED_AT = "updatedAt"

        private fun JSONObject.optNullableString(name: String): String? {
            return if (has(name) && !isNull(name)) {
                getString(name).takeIf { it.isNotBlank() }
            } else {
                null
            }
        }

        private fun JSONObject.optNullableInt(name: String): Int? {
            return if (has(name) && !isNull(name)) {
                getInt(name)
            } else {
                null
            }
        }
    }
}
