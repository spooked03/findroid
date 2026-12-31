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

suspend fun MediaSourceInfo.toFindroidSource(
    jellyfinRepository: JellyfinRepository,
    itemId: UUID,
    includePath: Boolean = false,
    allowTranscoding: Boolean = false,
    playSessionId: String? = null,
): FindroidSource {
    val shouldTranscode =
        includePath && allowTranscoding && !supportsDirectPlay && !transcodingUrl.isNullOrBlank()
    val path =
        if (shouldTranscode) {
            val baseUrl = jellyfinRepository.getBaseUrl().trimEnd('/')
            val relativeUrl = transcodingUrl!!.trimStart('/')
            Timber.tag("MediaSource")
                .i(
                    "MediaSource id=%s: using TRANSCODING stream (supportsDirectPlay=%s, supportsTranscoding=%s, url=%s)",
                    id,
                    supportsDirectPlay,
                    supportsTranscoding,
                    transcodingUrl,
                )
            "$baseUrl/$relativeUrl"
        } else {
            if (includePath) {
                Timber.tag("MediaSource")
                    .i(
                        "MediaSource id=%s: using DIRECT_PLAY stream (supportsDirectPlay=%s, allowTranscoding=%s, hasTranscodingUrl=%s)",
                        id,
                        supportsDirectPlay,
                        allowTranscoding,
                        !transcodingUrl.isNullOrBlank(),
                    )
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
