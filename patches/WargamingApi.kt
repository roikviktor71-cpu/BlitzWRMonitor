
package com.blitzwr.monitor

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object WargamingApi {
    private const val APPLICATION_ID = "2c817d61e950c2e819e27e0c032e7fcb"
    private const val BASE = "https://api.wotblitz.eu/wotb/"

    // One coordinator plus parallel exact-name lookups; resolving up to 14
    // players sequentially was too slow for the short battle-intro window.
    private val executor = Executors.newSingleThreadExecutor()
    private val lookupPool = Executors.newFixedThreadPool(6)
    private const val CACHE_TTL_MS = 6L * 60L * 60L * 1000L

    data class PlayerResult(
        val nickname: String,
        val winRate: String
    )

    fun lookup(
        context: Context,
        nicknames: List<String>,
        callback: (List<PlayerResult>, String?) -> Unit
    ) {
        val clean = nicknames.map { it.trim() }
            .filter { it.matches(Regex("[A-Za-z0-9_.-]{3,24}")) }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .take(14)

        if (clean.isEmpty()) {
            callback(emptyList(), "Нікнейми не знайдені")
            return
        }

        val cache = context.applicationContext.getSharedPreferences("wr_cache", Context.MODE_PRIVATE)
        val nowCached = System.currentTimeMillis()
        val cachedPlayers = clean.mapNotNull { nickname ->
            val key = nickname.lowercase(Locale.ROOT)
            val savedAt = cache.getLong("time_$key", 0L)
            if (savedAt <= 0L || nowCached - savedAt > CACHE_TTL_MS) return@mapNotNull null
            val savedName = cache.getString("name_$key", null) ?: return@mapNotNull null
            val savedWr = cache.getString("wr_$key", null) ?: return@mapNotNull null
            PlayerResult(savedName, savedWr)
        }
        // Display known results immediately while the live API refresh runs.
        if (cachedPlayers.isNotEmpty()) callback(cachedPlayers, null)

        executor.execute {
            try {
                val idToName = linkedMapOf<String, String>()

                val tasks = clean.map { nickname ->
                    java.util.concurrent.Callable<Pair<String, String>?> {
                        val query = Uri.Builder()
                            .appendQueryParameter("application_id", APPLICATION_ID)
                            .appendQueryParameter("search", nickname)
                            .appendQueryParameter("type", "exact")
                            .appendQueryParameter("limit", "1")
                            .build().encodedQuery

                        val json = getJson(BASE + "account/list/?$query")
                        if (json.optString("status") != "ok") {
                            throw IllegalStateException(apiError(json))
                        }

                        val data = json.optJSONArray("data") ?: return@Callable null
                        for (i in 0 until data.length()) {
                            val item = data.optJSONObject(i) ?: continue
                            val id = item.optLong("account_id", 0L)
                            val actualName = item.optString("nickname", "")
                            if (id > 0 && actualName.equals(nickname, ignoreCase = true)) {
                                return@Callable id.toString() to actualName
                            }
                        }
                        null
                    }
                }

                // Bound the entire account-name resolution phase, not each
                // Future separately. A slow API must never leave the overlay
                // stuck in its loading state indefinitely.
                val lookups = lookupPool.invokeAll(tasks, 8, TimeUnit.SECONDS)
                for (lookup in lookups) {
                    if (lookup.isCancelled) continue
                    try {
                        val match = lookup.get()
                        if (match != null) idToName[match.first] = match.second
                    } catch (_: Exception) {
                        // Keep other players even if one nickname lookup fails.
                    }
                }

                if (idToName.isEmpty()) {
                    callback(
                        cachedPlayers,
                        if (cachedPlayers.isEmpty()) "Не вдалося підтвердити жоден нік через точний пошук Wargaming EU" else null
                    )
                    return@execute
                }

                val infoQuery = Uri.Builder()
                    .appendQueryParameter("application_id", APPLICATION_ID)
                    .appendQueryParameter(
                        "account_id",
                        idToName.keys.joinToString(",")
                    )
                    .appendQueryParameter(
                        "fields",
                        "account_id,nickname,statistics.all.battles,statistics.all.wins"
                    )
                    .build().encodedQuery

                val infoJson = getJson(BASE + "account/info/?$infoQuery")

                check(infoJson.optString("status") == "ok") {
                    apiError(infoJson)
                }

                val info = infoJson.optJSONObject("data") ?: JSONObject()
                val wrByName = mutableMapOf<String, String>()

                for ((id, fallbackName) in idToName) {
                    val player = info.optJSONObject(id) ?: continue
                    val nickname = player.optString("nickname", fallbackName)

                    val stats = player.optJSONObject("statistics")
                        ?.optJSONObject("all")

                    val battles = stats?.optLong("battles", 0L) ?: 0L
                    val wins = stats?.optLong("wins", 0L) ?: 0L

                    val wr = if (battles > 0) {
                        String.format(
                            Locale.US,
                            "%.1f%%",
                            wins * 100.0 / battles
                        )
                    } else {
                        "—"
                    }

                    wrByName[nickname.lowercase(Locale.ROOT)] = wr
                }

                // Only return accounts that were confirmed by exact nickname
                // lookup. Never present unverified OCR fragments as real players.
                val verifiedPlayers = idToName.values.map { verifiedName ->
                    PlayerResult(
                        verifiedName,
                        wrByName[verifiedName.lowercase(Locale.ROOT)] ?: "—"
                    )
                }
                val unmatchedCount = clean.size - verifiedPlayers.size
                val editor = cache.edit()
                val savedAt = System.currentTimeMillis()
                verifiedPlayers.forEach { player ->
                    val key = player.nickname.lowercase(Locale.ROOT)
                    editor.putString("name_$key", player.nickname)
                    editor.putString("wr_$key", player.winRate)
                    editor.putLong("time_$key", savedAt)
                }
                editor.apply()
                callback(
                    verifiedPlayers,
                    if (unmatchedCount > 0) {
                        "Підтверджено ${verifiedPlayers.size}; не знайдено точних збігів: ${unmatchedCount}"
                    } else null
                )

            } catch (e: Exception) {
                // An API/network failure is not proof that OCR names are real.
                // Return no player rows rather than displaying unverified guesses.
                callback(
                    cachedPlayers,
                    if (cachedPlayers.isEmpty()) e.message ?: "Помилка API" else null
                )
            }
        }
    }

    private fun getJson(address: String): JSONObject {
        val connection =
            URL(address).openConnection() as HttpURLConnection

        connection.requestMethod = "GET"
        connection.connectTimeout = 4000
        connection.readTimeout = 5000
        connection.setRequestProperty("Accept", "application/json")

        return try {
            val stream =
                if (connection.responseCode in 200..299) {
                    connection.inputStream
                } else {
                    connection.errorStream
                }

            val body = stream.bufferedReader(Charsets.UTF_8)
                .use { it.readText() }

            JSONObject(body)
        } finally {
            connection.disconnect()
        }
    }

    private fun apiError(json: JSONObject): String {
        val error = json.optJSONObject("error")
        return error?.optString("message")
            ?.takeIf { it.isNotBlank() }
            ?: "Помилка Wargaming API"
    }
}
