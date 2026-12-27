package com.blitzwr.monitor

import java.util.Locale

/**
 * Parses a single WoT Blitz roster row.
 *
 * Expected visual order on BOTH teams:
 *   [optional clan tag] nickname tank name
 *
 * Tank names are matched from the end, longest first, so multi-word names
 * can be supplied by the game-version-specific vehicle catalogue. A clan
 * tag is optional. We deliberately return null when the row cannot be
 * separated safely instead of forwarding a tank/clan fragment to the API.
 */
object NicknameRowParser {
    data class ParsedRow(
        val nickname: String,
        val clanTag: String?,
        val tankName: String
    )

    private val clanAtStart = Regex("^\\s*\\[([A-Za-z0-9_-]{1,12})]\\s*")
    private val nicknameToken = Regex("^[A-Za-z0-9_.-]{3,24}$")

    fun parse(
        rawLine: String,
        knownTankNames: Collection<String>
    ): ParsedRow? {
        var line = rawLine.trim().replace(Regex("\\s+"), " ")
        if (line.isBlank()) return null

        val clanMatch = clanAtStart.find(line)
        val clan = clanMatch?.groupValues?.getOrNull(1)
        if (clanMatch != null) line = line.substring(clanMatch.range.last + 1).trim()

        // OCR sometimes leaves punctuation between visual text groups.
        line = line.replace(Regex("^[|:;,.]+|[|:;,.]+$"), "").trim()
        if (line.isBlank()) return null

        val tank = knownTankNames
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .sortedByDescending { it.length }
            .firstOrNull { candidate ->
                line.endsWith(candidate, ignoreCase = true) &&
                    (line.length == candidate.length ||
                     line[line.length - candidate.length - 1].isWhitespace())
            } ?: return null

        val prefix = line.substring(0, line.length - tank.length).trim()
            .trimEnd('|', ':', ';', ',', '.')
            .trim()
        if (!prefix.matches(nicknameToken)) return null
        if (prefix.any { it.isLetter() }.not()) return null

        return ParsedRow(
            nickname = prefix,
            clanTag = clan,
            tankName = tank
        )
    }

    /**
     * Token/box fallback for OCR engines that split a row into word elements.
     * The caller must pass text in screen order and a tank catalogue.
     */
    fun parseTokens(
        tokensInScreenOrder: List<String>,
        knownTankNames: Collection<String>
    ): ParsedRow? = parse(tokensInScreenOrder.joinToString(" "), knownTankNames)
}
