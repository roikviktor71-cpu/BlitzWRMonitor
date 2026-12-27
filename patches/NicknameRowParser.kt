package com.blitzwr.monitor

import java.util.Locale

/**
 * Blitz roster row:
 * [optional clan tag] nickname tank name [camouflage / cosmetic label]
 *
 * The clan tag is removed first. The tank catalogue marks the exact boundary:
 * all OCR tokens before the tank become the nickname; all tokens after the
 * tank are camouflage/cosmetic text and are discarded for account lookup.
 */
object NicknameRowParser {
    data class ParsedRow(
        val nickname: String,
        val clanTag: String?,
        val tankName: String
    )

    private val clanAtStart = Regex("^\\s*\\[([A-Za-z0-9_-]{1,12})]\\s*")
    private val nicknamePattern = Regex("^[A-Za-z0-9_.-]{3,24}$")
    private val edgePunctuation = Regex("^[|:;,.]+|[|:;,.]+$")

    private fun words(value: String): List<String> =
        value.trim().replace(Regex("\\s+"), " ")
            .split(' ')
            .map { it.trim().replace(edgePunctuation, "").trim() }
            .filter { it.isNotEmpty() }

    fun parse(rawLine: String, knownTankNames: Collection<String>): ParsedRow? {
        var line = rawLine.trim().replace(Regex("\\s+"), " ")
        if (line.isBlank()) return null

        // Clan tags may be at either edge depending on which team column is read.
        val clanMatches = Regex("\\[([^\\]]{1,20})]").findAll(line).toList()
        val clan = clanMatches.firstOrNull()?.groupValues?.getOrNull(1)
        line = Regex("\\[[^\\]]{1,20}]").replace(line, " ").trim()

        val rowWords = words(line)
        if (rowWords.size < 2) return null

        val catalog = knownTankNames.mapNotNull { rawName ->
            val displayName = rawName.trim().replace(Regex("\\s+"), " ")
            if (displayName.isBlank()) return@mapNotNull null
            val tankWords = words(displayName)
            if (tankWords.isEmpty()) return@mapNotNull null
            Triple(displayName, tankWords, tankWords.size)
        }.distinctBy { it.first.lowercase(Locale.ROOT) }
            .sortedWith(compareByDescending<Triple<String, List<String>, Int>> { it.third }
                .thenByDescending { it.first.length })

        // Team columns are mirrored: left rows commonly read nickname -> tank,
        // right rows commonly read tank -> nickname. Support both layouts.
        for (tankStart in rowWords.indices) {
            val match = catalog.firstOrNull { (_, tankWords, _) ->
                tankStart + tankWords.size <= rowWords.size &&
                    tankWords.indices.all { i -> rowWords[tankStart + i].equals(tankWords[i], true) }
            } ?: continue

            val before = rowWords.take(tankStart)
            val after = rowWords.drop(tankStart + match.second.size)
            val candidateTokens = if (before.isNotEmpty()) before else after
            if (candidateTokens.isEmpty()) continue

            // Remove trailing camouflage/cosmetic words by accepting a valid
            // player-name token only, never the tank or its suffix.
            val nickname = if (before.isNotEmpty()) {
                before.joinToString("")
            } else {
                candidateTokens.firstOrNull { it.matches(nicknamePattern) } ?: ""
            }
            if (!nickname.matches(nicknamePattern) || nickname.none(Char::isLetter)) continue

            return ParsedRow(nickname, clan, match.first)
        }
        return null
    }

    /** ML Kit word elements must be supplied in left-to-right screen order. */
    fun parseTokens(
        tokensInScreenOrder: List<String>,
        knownTankNames: Collection<String>
    ): ParsedRow? = parse(tokensInScreenOrder.joinToString(" "), knownTankNames)
}
