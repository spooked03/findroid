package dev.jdtech.jellyfin.player.local.domain

import androidx.media3.common.C
import androidx.media3.common.Tracks
import dev.jdtech.jellyfin.player.core.domain.models.ExternalSubtitle
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.player.core.domain.models.PlayerStream
import java.util.Locale
import java.util.MissingResourceException

sealed interface ResolvedTrackSelection {
    data class Select(val groupIndex: Int) : ResolvedTrackSelection

    data object Disable : ResolvedTrackSelection

    data object Defer : ResolvedTrackSelection

    data object KeepDefault : ResolvedTrackSelection
}

object TrackSelectionResolver {
    const val EXTERNAL_SUBTITLE_ID_PREFIX = "jellyfin-ext:"
    const val EXTERNAL_SUBTITLE_POS_PREFIX = "jellyfin-ext-pos:"
    const val EXTERNAL_SUBTITLE_MPV_PREFIX = "jellyfin-ext-mpv:"

    private val WHITESPACE_REGEX = Regex("\\s+")

    private val DTS_CODECS =
        setOf(
            "dts",
            "dca",
            "dtsc",
            "dtse",
            "dtsh",
            "dtsl",
            "audio/vnd.dts",
            "audio/vnd.dts.hd",
        )

    private val LEGACY_ISO1_MAP = mapOf("iw" to "he", "in" to "id", "ji" to "yi")

    private val BIBLIOGRAPHIC_TO_ISO1 =
        mapOf(
            "alb" to "sq",
            "arm" to "hy",
            "baq" to "eu",
            "bur" to "my",
            "chi" to "zh",
            "cze" to "cs",
            "dut" to "nl",
            "fre" to "fr",
            "geo" to "ka",
            "ger" to "de",
            "gre" to "el",
            "ice" to "is",
            "mac" to "mk",
            "mao" to "mi",
            "may" to "ms",
            "per" to "fa",
            "rum" to "ro",
            "slo" to "sk",
            "tib" to "bo",
            "wel" to "cy",
        )

    private val iso3ToIso1: Map<String, String> by lazy {
        buildMap {
            for (iso1 in Locale.getISOLanguages()) {
                val canonicalIso1 = LEGACY_ISO1_MAP[iso1] ?: iso1
                try {
                    val iso3 =
                        Locale.forLanguageTag(canonicalIso1).isO3Language.lowercase(Locale.ROOT)
                    if (iso3.isNotBlank()) {
                        put(iso3, canonicalIso1)
                    }
                } catch (_: MissingResourceException) {}
            }
            putAll(BIBLIOGRAPHIC_TO_ISO1)
        }
    }

    private data class NormalizedLanguage(val primary: String, val full: String)

    private data class ExternalMarker(
        val isExternal: Boolean,
        val streamIndex: Int? = null,
        val externalPos: Int? = null,
    )

    private data class CandidateTrack(
        val groupIndex: Int,
        val language: String?,
        val label: String?,
        val codec: String?,
        val streamIndex: Int?,
        val isExternal: Boolean,
        val isDefault: Boolean,
        val isForced: Boolean,
        val embeddedOrdinal: Int?,
        val externalOrdinal: Int?,
    )

    fun buildExternalSubtitleId(subtitle: ExternalSubtitle, externalIndex: Int): String {
        return if (subtitle.streamIndex != null) {
            "$EXTERNAL_SUBTITLE_ID_PREFIX${subtitle.streamIndex}"
        } else {
            "$EXTERNAL_SUBTITLE_POS_PREFIX$externalIndex"
        }
    }

    fun createRememberedSelection(
        trackType: @C.TrackType Int,
        item: PlayerItem,
        availableGroups: List<Tracks.Group>,
        selectedIndex: Int,
    ): RememberedTrackSelection {
        val candidates = buildCandidates(trackType, item, availableGroups)
        val candidate =
            candidates.firstOrNull { it.groupIndex == selectedIndex }
                ?: return RememberedTrackSelection(disabled = false, trackIndex = selectedIndex)
        return RememberedTrackSelection(
            disabled = false,
            language = candidate.language,
            label = candidate.label,
            codec = candidate.codec,
            streamIndex = candidate.streamIndex,
            trackIndex = selectedIndex,
            isExternal = candidate.isExternal,
            isForced = candidate.isForced,
        )
    }

    fun resolveTrackSelection(
        trackType: @C.TrackType Int,
        item: PlayerItem,
        availableGroups: List<Tracks.Group>,
        rememberedSelection: RememberedTrackSelection?,
        preferredLanguage: String?,
        expectAsyncExternalSubtitles: Boolean = false,
    ): ResolvedTrackSelection {
        val candidates = buildCandidates(trackType, item, availableGroups)
        val hasPendingExternalSubtitles =
            expectAsyncExternalSubtitles &&
                trackType == C.TRACK_TYPE_TEXT &&
                candidates.count { it.isExternal } < item.externalSubtitles.size

        // Priority 1: Locally remembered selection for seriesId (episodes) or itemId (movies)
        if (rememberedSelection != null) {
            if (rememberedSelection.disabled) {
                return ResolvedTrackSelection.Disable
            }
            val matched = matchRemembered(trackType, rememberedSelection, candidates)
            if (matched != null) {
                if (
                    rememberedSelection.isExternal &&
                        !matched.isExternal &&
                        hasPendingExternalSubtitles
                ) {
                    return ResolvedTrackSelection.Defer
                }
                return ResolvedTrackSelection.Select(matched.groupIndex)
            }
            if (hasPendingExternalSubtitles) {
                return ResolvedTrackSelection.Defer
            }
        }

        val defaultStream = getServerDefaultStream(trackType, item)
        val defaultCandidate = defaultStream?.let {
            matchStreamToCandidate(trackType, item, it, candidates)
        }

        // Priority 2: Findroid's local preferred audio / subtitle language
        val normalizedPreferred = normalizeLanguage(preferredLanguage)
        if (normalizedPreferred != null) {
            val preferredMatch =
                matchPreferredLanguage(
                    trackType = trackType,
                    preferredLanguage = normalizedPreferred,
                    candidates = candidates,
                    defaultCandidateIndex = defaultCandidate?.groupIndex,
                )
            if (preferredMatch != null) {
                val waitingForPreferredExternalDefault =
                    hasPendingExternalSubtitles &&
                        defaultStream != null &&
                        defaultStream.isExternal &&
                        defaultCandidate == null &&
                        normalizeLanguage(defaultStream.language)?.primary ==
                            normalizedPreferred.primary
                val waitingForNonForcedExternal =
                    hasPendingExternalSubtitles &&
                        trackType == C.TRACK_TYPE_TEXT &&
                        preferredMatch.isForced &&
                        item.subtitleStreams.any { stream ->
                            stream.isExternal &&
                                !stream.isForced &&
                                normalizeLanguage(stream.language)?.primary ==
                                    normalizedPreferred.primary &&
                                candidates.none { c ->
                                    c.isExternal &&
                                        stream.index != null &&
                                        c.streamIndex == stream.index
                                }
                        }
                if (waitingForPreferredExternalDefault || waitingForNonForcedExternal) {
                    return ResolvedTrackSelection.Defer
                }
                return ResolvedTrackSelection.Select(preferredMatch.groupIndex)
            }
            if (hasPendingExternalSubtitles) {
                return ResolvedTrackSelection.Defer
            }
        }

        // Priority 3: Jellyfin server defaults
        if (item.hasServerDefaults) {
            if (trackType == C.TRACK_TYPE_TEXT) {
                val defaultIndex = item.defaultSubtitleStreamIndex
                if (defaultIndex == null || defaultIndex < 0) {
                    return if (candidates.isNotEmpty() || item.externalSubtitles.isNotEmpty()) {
                        ResolvedTrackSelection.Disable
                    } else {
                        ResolvedTrackSelection.KeepDefault
                    }
                }
                if (defaultCandidate != null) {
                    return ResolvedTrackSelection.Select(defaultCandidate.groupIndex)
                }
                if (hasPendingExternalSubtitles && defaultStream?.isExternal == true) {
                    return ResolvedTrackSelection.Defer
                }
            } else if (trackType == C.TRACK_TYPE_AUDIO && defaultCandidate != null) {
                return ResolvedTrackSelection.Select(defaultCandidate.groupIndex)
            }
        }

        return ResolvedTrackSelection.KeepDefault
    }

    private fun getServerDefaultStream(
        trackType: @C.TrackType Int,
        item: PlayerItem,
    ): PlayerStream? {
        return when (trackType) {
            C.TRACK_TYPE_AUDIO -> {
                val defaultIndex = item.defaultAudioStreamIndex ?: return null
                if (defaultIndex < 0) return null
                item.audioStreams.firstOrNull { it.index == defaultIndex }
            }
            C.TRACK_TYPE_TEXT -> {
                val defaultIndex = item.defaultSubtitleStreamIndex ?: return null
                if (defaultIndex < 0) return null
                item.subtitleStreams.firstOrNull { it.index == defaultIndex }
            }
            else -> null
        }
    }

    private fun buildCandidates(
        trackType: @C.TrackType Int,
        item: PlayerItem,
        availableGroups: List<Tracks.Group>,
    ): List<CandidateTrack> {
        val streams =
            when (trackType) {
                C.TRACK_TYPE_AUDIO -> item.audioStreams
                C.TRACK_TYPE_TEXT -> item.subtitleStreams
                else -> emptyList()
            }
        val embeddedStreams = streams.filter { !it.isExternal }
        val externalStreams = streams.filter { it.isExternal }

        var supportedIndex = 0
        var embeddedOrdinalCounter = 0
        var externalOrdinalCounter = 0

        val candidates = mutableListOf<CandidateTrack>()
        for (group in availableGroups) {
            val format = group.mediaTrackGroup.getFormat(0)
            val marker = parseExternalMarker(group)
            val isExternal = trackType == C.TRACK_TYPE_TEXT && marker.isExternal

            val embeddedOrdinal: Int?
            val externalOrdinal: Int?

            if (isExternal) {
                embeddedOrdinal = null
                externalOrdinal = externalOrdinalCounter++
            } else {
                embeddedOrdinal = embeddedOrdinalCounter++
                externalOrdinal = null
            }

            if (!group.isSupported) continue

            val groupIndex = supportedIndex++
            val matchedStream: PlayerStream? =
                if (isExternal) {
                    val byIndex =
                        marker.streamIndex?.let { idx ->
                            externalStreams.firstOrNull { it.index == idx }
                        }
                    val byPos = marker.externalPos?.let { pos -> externalStreams.getOrNull(pos) }
                    byIndex ?: byPos ?: externalStreams.getOrNull(externalOrdinal!!)
                } else {
                    findMatchingEmbeddedStream(
                        formatLanguage = format.language,
                        formatLabel = format.label,
                        formatCodec = normalizeCodec(format.codecs, format.sampleMimeType),
                        formatForced = (format.selectionFlags and C.SELECTION_FLAG_FORCED) != 0,
                        formatDefault = (format.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0,
                        embeddedOrdinal = embeddedOrdinal!!,
                        embeddedStreams = embeddedStreams,
                    )
                }

            val language =
                format.language?.takeIf { normalizeLanguage(it) != null }
                    ?: matchedStream?.language?.takeIf { normalizeLanguage(it) != null }
            val label =
                if (isExternal && matchedStream != null) {
                    matchedStream.title.takeIf { it.isNotBlank() }
                } else {
                    format.label?.takeIf { it.isNotBlank() }
                        ?: matchedStream?.title?.takeIf { it.isNotBlank() }
                }
            val codec =
                normalizeCodec(format.codecs, format.sampleMimeType)
                    ?: normalizeCodec(matchedStream?.codec, null)
            val isDefault =
                ((format.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0) ||
                    (matchedStream?.isDefault == true)
            val isForced =
                ((format.selectionFlags and C.SELECTION_FLAG_FORCED) != 0) ||
                    (matchedStream?.isForced == true)

            candidates.add(
                CandidateTrack(
                    groupIndex = groupIndex,
                    language = language,
                    label = label,
                    codec = codec,
                    streamIndex = marker.streamIndex ?: matchedStream?.index,
                    isExternal = isExternal,
                    isDefault = isDefault,
                    isForced = isForced,
                    embeddedOrdinal = embeddedOrdinal,
                    externalOrdinal = externalOrdinal,
                ),
            )
        }
        return candidates
    }

    private fun parseExternalMarker(group: Tracks.Group): ExternalMarker {
        val ids = listOfNotNull(group.mediaTrackGroup.id, group.mediaTrackGroup.getFormat(0).id)
        for (id in ids) {
            when {
                id.startsWith(EXTERNAL_SUBTITLE_ID_PREFIX) -> {
                    val streamIndex = id.removePrefix(EXTERNAL_SUBTITLE_ID_PREFIX).toIntOrNull()
                    return ExternalMarker(isExternal = true, streamIndex = streamIndex)
                }
                id.startsWith(EXTERNAL_SUBTITLE_POS_PREFIX) -> {
                    val pos = id.removePrefix(EXTERNAL_SUBTITLE_POS_PREFIX).toIntOrNull()
                    return ExternalMarker(isExternal = true, externalPos = pos)
                }
                id.startsWith(EXTERNAL_SUBTITLE_MPV_PREFIX) -> {
                    return ExternalMarker(isExternal = true)
                }
            }
        }
        return ExternalMarker(isExternal = false)
    }

    private fun findMatchingEmbeddedStream(
        formatLanguage: String?,
        formatLabel: String?,
        formatCodec: String?,
        formatForced: Boolean,
        formatDefault: Boolean,
        embeddedOrdinal: Int,
        embeddedStreams: List<PlayerStream>,
    ): PlayerStream? {
        if (embeddedStreams.isEmpty()) return null
        val targetLang = normalizeLanguage(formatLanguage)
        val targetLabel = normalizeLabel(formatLabel)

        var bestStream: PlayerStream? = null
        var bestScore = Int.MIN_VALUE

        embeddedStreams.forEachIndexed { streamOrdinal, stream ->
            var score = 0
            if (streamOrdinal == embeddedOrdinal) {
                score += 400
            }

            val streamLang = normalizeLanguage(stream.language)
            if (targetLang != null && streamLang != null) {
                score +=
                    when {
                        targetLang.full == streamLang.full -> 300
                        targetLang.primary == streamLang.primary -> 250
                        else -> -500
                    }
            }

            val streamLabel = normalizeLabel(stream.title)
            if (targetLabel != null && streamLabel != null) {
                score +=
                    when {
                        targetLabel == streamLabel -> 250
                        targetLabel.contains(streamLabel) || streamLabel.contains(targetLabel) ->
                            100
                        else -> -150
                    }
            }

            val streamCodec = normalizeCodec(stream.codec, null)
            if (formatCodec != null && streamCodec != null) {
                score += if (formatCodec == streamCodec) 100 else -100
            }

            if (formatForced == stream.isForced) score += 40
            if (formatDefault == stream.isDefault) score += 20

            if (score > bestScore) {
                bestScore = score
                bestStream = stream
            }
        }

        return if (bestScore > 0) bestStream else null
    }

    private fun matchStreamToCandidate(
        trackType: @C.TrackType Int,
        item: PlayerItem,
        stream: PlayerStream,
        candidates: List<CandidateTrack>,
    ): CandidateTrack? {
        if (candidates.isEmpty()) return null

        // Exact external subtitle ID match
        if (stream.isExternal && stream.index != null) {
            val exactExternal = candidates.firstOrNull {
                it.isExternal && it.streamIndex == stream.index
            }
            if (exactExternal != null) return exactExternal
        }

        val streams =
            if (trackType == C.TRACK_TYPE_AUDIO) item.audioStreams else item.subtitleStreams
        val expectedOrdinal =
            if (stream.isExternal) {
                streams.filter { it.isExternal }.indexOfFirst { it.index == stream.index }
            } else {
                streams.filter { !it.isExternal }.indexOfFirst { it.index == stream.index }
            }

        val targetLang = normalizeLanguage(stream.language)
        val targetLabel = normalizeLabel(stream.title)
        val targetCodec = normalizeCodec(stream.codec, null)

        var bestCandidate: CandidateTrack? = null
        var bestScore = Int.MIN_VALUE

        for (candidate in candidates) {
            if (candidate.isExternal != stream.isExternal) continue

            var score = 0
            val candidateOrdinal =
                if (stream.isExternal) candidate.externalOrdinal else candidate.embeddedOrdinal
            if (expectedOrdinal >= 0 && candidateOrdinal == expectedOrdinal) {
                score += 400
            }

            if (stream.index != null && candidate.streamIndex == stream.index) {
                score += 350
            }

            val candidateLang = normalizeLanguage(candidate.language)
            if (targetLang != null && candidateLang != null) {
                score +=
                    when {
                        targetLang.full == candidateLang.full -> 300
                        targetLang.primary == candidateLang.primary -> 250
                        else -> -500
                    }
            }

            val candidateLabel = normalizeLabel(candidate.label)
            if (targetLabel != null && candidateLabel != null) {
                score +=
                    when {
                        targetLabel == candidateLabel -> 250
                        targetLabel.contains(candidateLabel) ||
                            candidateLabel.contains(targetLabel) -> 100
                        else -> -100
                    }
            }

            if (targetCodec != null && candidate.codec != null) {
                score += if (targetCodec == candidate.codec) 100 else -50
            }

            if (stream.isForced == candidate.isForced) score += 50
            if (stream.isDefault == candidate.isDefault) score += 30

            if (score > bestScore) {
                bestScore = score
                bestCandidate = candidate
            }
        }

        return if (bestScore > 0) bestCandidate else null
    }

    private fun matchRemembered(
        trackType: @C.TrackType Int,
        remembered: RememberedTrackSelection,
        candidates: List<CandidateTrack>,
    ): CandidateTrack? {
        if (candidates.isEmpty()) return null

        val rememberedLang = normalizeLanguage(remembered.language)
        val rememberedLabel = normalizeLabel(remembered.label)
        val rememberedCodec = normalizeCodec(remembered.codec, null)

        var bestCandidate: CandidateTrack? = null
        var bestScore = Int.MIN_VALUE

        for (candidate in candidates) {
            val candidateLang = normalizeLanguage(candidate.language)
            val candidateLabel = normalizeLabel(candidate.label)

            // Do not match a track with a different language when a language was remembered
            if (rememberedLang != null) {
                if (candidateLang != null && candidateLang.primary != rememberedLang.primary) {
                    continue
                }
                if (
                    candidateLang == null &&
                        (rememberedLabel == null || candidateLabel != rememberedLabel)
                ) {
                    continue
                }
            }

            var score = 0
            var hasStrongAnchor = false

            if (rememberedLang != null && candidateLang != null) {
                hasStrongAnchor = true
                score += if (rememberedLang.full == candidateLang.full) 1000 else 800
            }

            if (rememberedLabel != null && candidateLabel != null) {
                when {
                    rememberedLabel == candidateLabel -> {
                        hasStrongAnchor = true
                        score += 500
                    }
                    rememberedLabel.contains(candidateLabel) ||
                        candidateLabel.contains(rememberedLabel) -> {
                        score += 200
                    }
                    else -> {
                        score -= 100
                    }
                }
            }

            if (remembered.isExternal == candidate.isExternal) {
                score += 120
            }

            if (trackType == C.TRACK_TYPE_TEXT && remembered.isForced == candidate.isForced) {
                score += 100
            }

            if (rememberedCodec != null && candidate.codec != null) {
                if (rememberedCodec == candidate.codec) {
                    score += 80
                }
            }

            val labelsConflict =
                rememberedLabel != null &&
                    candidateLabel != null &&
                    rememberedLabel != candidateLabel &&
                    !rememberedLabel.contains(candidateLabel) &&
                    !candidateLabel.contains(rememberedLabel)

            if (remembered.streamIndex != null && candidate.streamIndex == remembered.streamIndex) {
                if (rememberedLang == null && candidateLang == null && !labelsConflict) {
                    hasStrongAnchor = true
                }
                score += 60
            }

            if (remembered.trackIndex != null && candidate.groupIndex == remembered.trackIndex) {
                if (rememberedLang == null && candidateLang == null && !labelsConflict) {
                    hasStrongAnchor = true
                }
                score += 40
            }

            if (!hasStrongAnchor) continue

            if (score > bestScore) {
                bestScore = score
                bestCandidate = candidate
            }
        }

        return if (bestScore > 0) bestCandidate else null
    }

    private fun matchPreferredLanguage(
        trackType: @C.TrackType Int,
        preferredLanguage: NormalizedLanguage,
        candidates: List<CandidateTrack>,
        defaultCandidateIndex: Int?,
    ): CandidateTrack? {
        var bestCandidate: CandidateTrack? = null
        var bestScore = Int.MIN_VALUE

        for (candidate in candidates) {
            val candidateLang = normalizeLanguage(candidate.language) ?: continue
            if (candidateLang.primary != preferredLanguage.primary) continue

            var score = if (candidateLang.full == preferredLanguage.full) 1000 else 800
            if (defaultCandidateIndex != null && candidate.groupIndex == defaultCandidateIndex) {
                score += 300
            }
            if (candidate.isDefault) {
                score += 100
            }
            if (trackType == C.TRACK_TYPE_TEXT && !candidate.isForced) {
                score += 150
            }
            // Prefer earlier tracks as a deterministic tiebreaker
            score -= candidate.groupIndex

            if (score > bestScore) {
                bestScore = score
                bestCandidate = candidate
            }
        }

        return bestCandidate
    }

    private fun normalizeLanguage(raw: String?): NormalizedLanguage? {
        val cleaned = raw?.trim()?.lowercase(Locale.ROOT)?.replace('_', '-') ?: return null
        if (cleaned.isBlank() || cleaned in setOf("und", "unknown", "none", "null")) {
            return null
        }

        val rawParts = cleaned.split('-').filter { it.isNotBlank() }
        if (rawParts.isEmpty()) return null

        val parts =
            if (rawParts.first() == "und" && rawParts.size > 1) {
                rawParts.drop(1)
            } else {
                rawParts
            }

        val rawPrimary = parts.first()
        if (rawPrimary in setOf("und", "unknown", "none", "null")) {
            return null
        }

        val canonicalPrimary = LEGACY_ISO1_MAP[rawPrimary] ?: iso3ToIso1[rawPrimary] ?: rawPrimary
        val full =
            if (parts.size > 1) {
                "$canonicalPrimary-${parts.drop(1).joinToString("-")}"
            } else {
                canonicalPrimary
            }
        return NormalizedLanguage(primary = canonicalPrimary, full = full)
    }

    private fun normalizeLabel(raw: String?): String? {
        return raw?.trim()?.replace(WHITESPACE_REGEX, " ")?.lowercase(Locale.ROOT)?.takeIf {
            it.isNotBlank()
        }
    }

    internal fun normalizeCodec(codecs: String?, sampleMimeType: String?): String? {
        return normalizeSingleCodec(codecs) ?: normalizeSingleCodec(sampleMimeType)
    }

    private fun normalizeSingleCodec(raw: String?): String? {
        val cleaned = raw?.trim()?.lowercase(Locale.ROOT)?.substringBefore(',')
        val value =
            cleaned?.takeIf { it.isNotBlank() && it != "null" && it != "unknown" } ?: return null

        return when {
            value in setOf("subrip", "srt", "application/x-subrip") -> "srt"
            value in setOf("ass", "ssa", "text/x-ssa") -> "ass"
            value in setOf("webvtt", "vtt", "text/vtt") -> "vtt"
            value in setOf("pgs", "pgssub", "hdmv_pgs_subtitle", "application/pgs") -> "pgs"
            value in setOf("dvdsub", "dvd_subtitle", "vobsub", "application/vobsub") -> "dvdsub"
            value in setOf("dvbsub", "dvb_subtitle", "application/dvbsubs") -> "dvbsub"
            value in setOf("mov_text", "tx3g", "application/x-quicktime-tx3g") -> "tx3g"
            value == "aac" ||
                value == "mp4a" ||
                value.startsWith("mp4a.") ||
                value == "audio/mp4a-latm" -> "aac"
            value in setOf("ac3", "ac-3", "audio/ac3") -> "ac3"
            value in setOf("eac3", "ec-3", "ec+3", "audio/eac3", "audio/eac3-joc") -> "eac3"
            value in DTS_CODECS -> "dts"
            value in setOf("truehd", "mlpa", "audio/true-hd") -> "truehd"
            value in setOf("opus", "audio/opus") -> "opus"
            value in setOf("flac", "audio/flac") -> "flac"
            value in setOf("vorbis", "audio/vorbis") -> "vorbis"
            value in setOf("mp3", "audio/mpeg") -> "mp3"
            value.startsWith("audio/") || value.startsWith("text/") ->
                value.substringAfter('/').takeIf {
                    it.isNotBlank() && it != "null" && it != "unknown"
                }
            else -> value
        }
    }
}
