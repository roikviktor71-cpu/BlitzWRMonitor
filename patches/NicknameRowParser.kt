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

        val clanMatch = clanAtStart.find(line)
        val clan = clanMatch?.groupValues?.getOrNull(1)
        if (clanMatch != null) {
            line = line.substring(clanMatch.range.last + 1).trim()
        }

        val rowWords = words(line)
        if (rowWords.size < 2) return null

        val catalog = knownTankNames.mapNotNull { rawName ->
            val displayName = rawName.trim().replace(Regex("\\s+"), " ")
            if (displayName.isBlank()) return@mapNotNull null
            val tankWords = words(displayName)
            if (tankWords.isEmpty()) return@mapNotNull null
            Triple(displayName, tankWords, tankWords.size)
        }.distinctBy { it.first.lowercase(Locale.ROOT) }
            .sortedWith(
                compareByDescending<Triple<String, List<String>, Int>> { it.third }
                    .thenByDescending { it.first.length }
            )

        // Find the earliest point at which a known tank name begins.
        // This naturally makes everything before it the nickname, and ignores
        // every suffix after the tank (camouflage labels, decorations, etc.).
        for (tankStart in 1 until rowWords.size) {
            val nickname = rowWords.take(tankStart).joinToString("")
            if (!nickname.matches(nicknamePattern) || nickname.none(Char::isLetter)) continue

            val tail = rowWords.drop(tankStart)
            val match = catalog.firstOrNull { (_, tankWords, _) ->
                tail.size >= tankWords.size &&
                    tankWords.indices.all { i ->
                        tail[i].equals(tankWords[i], ignoreCase = true)
                    }
            } ?: continue

            return ParsedRow(
                nickname = nickname,
                clanTag = clan,
                tankName = match.first
            )
        }
        return null
    }

    /** ML Kit word elements must be supplied in left-to-right screen order. */
    fun parseTokens(
        tokensInScreenOrder: List<String>,
        knownTankNames: Collection<String>
    ): ParsedRow? = parse(tokensInScreenOrder.joinToString(" "), knownTankNames)
}
