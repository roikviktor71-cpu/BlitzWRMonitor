package com.blitzwr.monitor

import java.util.Locale

/**
 * Parses a Blitz roster row on either team:
 * [optional clan tag] nickname tank name [camouflage / cosmetic label]
 *
 * Tank names are matched from the START of the text after the nickname.
 * Anything after the recognised tank name is retained as a cosmetic suffix
 * and is never added to the nickname or tank name.
 */
object NicknameRowParser {
    data class ParsedRow(
        val nickname: String,
        val clanTag: String?,
        val tankName: String,
        val camouflageLabel: String? = null
    )

    private val clanAtStart = Regex("^\\s*\\[([A-Za-z0-9_-]{1,12})]\\s*")
    private val nicknameToken = Regex("^[A-Za-z0-9_.-]{3,24}$")
    private val edgePunctuation = Regex("^[|:;,.]+|[|:;,.]+$")

    private fun cleanToken(value: String): String =
        value.trim().replace(edgePunctuation, "").trim()

    private fun words(value: String): List<String> =
        value.trim().replace(Regex("\\s+"), " ")
            .split(' ')
            .map(::cleanToken)
            .filter { it.isNotEmpty() }

    fun parse(
        rawLine: String,
        knownTankNames: Collection<String>
    ): ParsedRow? {
        var line = rawLine.trim().replace(Regex("\\s+"), " ")
        if (line.isBlank()) return null

        val clanMatch = clanAtStart.find(line)
        val clan = clanMatch?.groupValues?.getOrNull(1)
        if (clanMatch != null) {
            line = line.substring(clanMatch.range.last + 1).trim()
        }

        val rowWords = words(line)
        if (rowWords.size < 2) return null

        // In the Blitz roster the nickname precedes the tank name on BOTH sides.
        val nickname = rowWords.first()
        if (!nickname.matches(nicknameToken) || nickname.none(Char::isLetter)) return null

        val tail = rowWords.drop(1)
        val catalog = knownTankNames.mapNotNull { rawName ->
            val displayName = rawName.trim().replace(Regex("\\s+"), " ")
            if (displayName.isBlank()) return@mapNotNull null
            val tankWords = words(displayName)
            if (tankWords.isEmpty()) return@mapNotNull null
            Triple(displayName, tankWords, tankWords.size)
        }.distinctBy { it.first.lowercase(Locale.ROOT) }
            .sortedWith(compareByDescending<Triple<String, List<String>, Int>> { it.third }
                .thenByDescending { it.first.length })

        // Match a catalogue entry at the beginning of the post-nickname text.
        // Longest match first supports multi-word vehicle names.
        val match = catalog.firstOrNull { (_, tankWords, _) ->
            tail.size >= tankWords.size &&
                tankWords.indices.all { i ->
                    tail[i].equals(tankWords[i], ignoreCase = true)
                }
        } ?: return null

        val camouflage = tail.drop(match.third).joinToString(" ")
            .takeIf { it.isNotBlank() }

        return ParsedRow(
            nickname = nickname,
            clanTag = clan,
            tankName = match.first,
            camouflageLabel = camouflage
        )
    }

    /** ML Kit word elements must be supplied in left-to-right screen order. */
    fun parseTokens(
        tokensInScreenOrder: List<String>,
        knownTankNames: Collection<String>
    ): ParsedRow? = parse(tokensInScreenOrder.joinToString(" "), knownTankNames)
}
