package com.blitzwr.monitor

import android.content.Context
import org.json.JSONObject
import java.util.Locale

/** Loads the full BlitzStars vehicle catalogue bundled into the APK at build time. */
object TankCatalog {
    @Volatile private var cached: List<String>? = null

    fun names(context: Context): List<String> {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val jsonText = context.assets.open("tankopedia.json")
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            val root = JSONObject(jsonText)
            val data = root.optJSONObject("data") ?: JSONObject()
            val found = linkedSetOf<String>()
            val keys = data.keys()
            while (keys.hasNext()) {
                val vehicle = data.optJSONObject(keys.next()) ?: continue
                val names = vehicle.optJSONObject("names")
                listOf("en", "ru", "uk").forEach { language ->
                    val value = names?.optString(language).orEmpty().trim()
                    if (value.isNotEmpty() && value != "null") found.add(value)
                }
                val canonical = vehicle.optString("name").trim()
                if (canonical.isNotEmpty() && canonical != "null") found.add(canonical)
            }
            return found.toList().also { cached = it }
        }
    }

    fun normalizedSet(context: Context): Set<String> =
        names(context).map { it.lowercase(Locale.ROOT) }.toSet()
}
