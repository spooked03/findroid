package dev.jdtech.jellyfin.models

import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.repository.JellyfinRepository
import java.io.File
import java.util.UUID
import org.jellyfin.sdk.model.api.MediaProtocol
import org.jellyfin.sdk.model.api.MediaSourceInfo
import timber.log.Timber

data class FindroidSource(
    val id: String,
    val name: String,
    val type: FindroidSourceType,
    val path: String,
    val size: Long,
    val mediaStreams: List<FindroidMediaStream>,
    val downloadId: Long? = null,
    val defaultAudioStreamIndex: Int? = null,
    val defaultSubtitleStreamIndex: Int? = null,
    val isTranscoding: Boolean = false,
    val playSessionId: String? = null,
)

private val SENSITIVE_QUERY_PARAM_REGEX = Regex("(?i)([?&](?:api_key|token)=)[^&]*")

internal fun resolveServerUrl(baseUrl: String, pathOrUrl: String): String {
    return if (
        pathOrUrl.startsWith("http://", ignoreCase = true) ||
            pathOrUrl.startsWith("https://", ignoreCase = true)
    ) {
        pathOrUrl
    } else {
        "${baseUrl.trimEnd('/')}/${pathOrUrl.trimStart('/')}"
    }
}

private fun sanitizeUrlForLogging(url: String): String =
    SENSITIVE_QUERY_PARAM_REGEX.replace(url, "$1<redacted>")

suspend fun MediaSourceInfo.toFindroidSource(
    jellyfinRepository: JellyfinRepository,
    itemId: UUID,
    includePath: Boolean = false,
    allowTranscoding: Boolean = false,
    playSessionId: String? = null,
): FindroidSource {
    val rawTranscodingUrl = transcodingUrl?.takeIf { it.isNotBlank() }
    val shouldTranscode =
        includePath && allowTranscoding && !supportsDirectPlay && rawTranscodingUrl != null
    val path =
        if (shouldTranscode) {
            val resolvedUrl = resolveServerUrl(jellyfinRepository.getBaseUrl(), rawTranscodingUrl)
            Timber.tag("MediaSource")
                .i(
                    "MediaSource id=%s: using TRANSCODING stream (supportsDirectPlay=%s, supportsTranscoding=%s, protocol=%s, url=%s)",
                    id,
                    supportsDirectPlay,
                    supportsTranscoding,
                    transcodingSubProtocol,
                    sanitizeUrlForLogging(rawTranscodingUrl),
                )
            resolvedUrl
        } else {
            if (includePath) {
                if (allowTranscoding && !supportsDirectPlay && rawTranscodingUrl == null) {
                    Timber.tag("MediaSource")
                        .w(
                            "MediaSource id=%s: server rejected Direct Play but provided no transcodingUrl (supportsTranscoding=%s); falling back to direct stream",
                            id,
                            supportsTranscoding,
                        )
                } else {
                    Timber.tag("MediaSource")
                        .i(
                            "MediaSource id=%s: using DIRECT_PLAY stream (supportsDirectPlay=%s, allowTranscoding=%s, hasTranscodingUrl=%s)",
                            id,
                            supportsDirectPlay,
                            allowTranscoding,
                            rawTranscodingUrl != null,
                        )
                }
            }
            when (protocol) {
                MediaProtocol.FILE -> {
                    try {
                        if (includePath) jellyfinRepository.getStreamUrl(itemId, id.orEmpty())
                        else ""
                    } catch (_: Exception) {
                        ""
                    }
                }
                MediaProtocol.HTTP -> this.path.orEmpty()
                else -> ""
            }
        }
    return FindroidSource(
        id = id.orEmpty(),
        name = name.orEmpty(),
        type = FindroidSourceType.REMOTE,
        path = path,
        size = size ?: 0,
        mediaStreams =
            mediaStreams?.map { it.toFindroidMediaStream(jellyfinRepository) } ?: emptyList(),
        defaultAudioStreamIndex = defaultAudioStreamIndex,
        defaultSubtitleStreamIndex = defaultSubtitleStreamIndex,
        isTranscoding = shouldTranscode,
        playSessionId = playSessionId?.takeIf { it.isNotBlank() },
    )
}

suspend fun FindroidSourceDto.toFindroidSource(
    serverDatabaseDao: ServerDatabaseDao,
): FindroidSource {
    return FindroidSource(
        id = id,
        name = name,
        type = type,
        path = path,
        size = File(path).length(),
        mediaStreams =
            serverDatabaseDao.getMediaStreamsBySourceId(id).map { it.toFindroidMediaStream() },
        downloadId = downloadId,
    )
}

enum class FindroidSourceType {
    REMOTE,
    LOCAL,
}
