package com.blitzstats.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

private const val APP_ID = "2c817d61e950c2e819e27e0c032e7fcb"
private const val API = "https://api.wotblitz.eu/wotb/"

data class BlitzProfile(
    val nickname: String,
    val accountId: Long,
    val battles: Long,
    val wins: Long,
    val losses: Long,
    val damage: Long,
    val avgXp: Long,
    val lastBattle: Long
) {
    val winRate: String get() = if (battles > 0) String.format(Locale.US, "%.2f%%", wins * 100.0 / battles) else "—"
    val avgDamage: String get() = if (battles > 0) String.format(Locale.US, "%.0f", damage.toDouble() / battles) else "—"
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { BlitzStatsApp() }
    }
}

@Composable
private fun BlitzStatsApp() {
    var dark by remember { mutableStateOf(true) }
    var nickname by remember { mutableStateOf("") }
    var profile by remember { mutableStateOf<BlitzProfile?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val bg = if (dark) Color(0xFF090D14) else Color(0xFFF2F4F8)
    val panel = if (dark) Color(0xFF151C27) else Color.White
    val fg = if (dark) Color(0xFFF4F6FA) else Color(0xFF172033)
    val muted = if (dark) Color(0xFF9AA7B8) else Color(0xFF64748B)
    val red = Color(0xFFFF343F)

    MaterialTheme(colorScheme = if (dark) darkColorScheme(primary = red, background = bg, surface = panel) else lightColorScheme(primary = Color(0xFFD92332), background = bg, surface = panel)) {
        Surface(modifier = Modifier.fillMaxSize(), color = bg) {
            LazyColumn(contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Column {
                            Text("BLITZ", color = fg, fontSize = 30.sp, fontWeight = FontWeight.Black, letterSpacing = 2.sp)
                            Text("STATS  /  PLAYER ANALYTICS", color = red, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp)
                        }
                        IconButton(onClick = { dark = !dark }) {
                            Icon(if (dark) Icons.Default.LightMode else Icons.Default.DarkMode, contentDescription = "Переключить тему", tint = fg)
                        }
                    }
                }
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = panel), shape = RoundedCornerShape(20.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("НАЙТИ ИГРОКА", color = muted, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                            OutlinedTextField(
                                value = nickname, onValueChange = { nickname = it; error = null },
                                modifier = Modifier.fillMaxWidth(), singleLine = true,
                                label = { Text("Игровой никнейм") },
                                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None),
                                colors = OutlinedTextFieldDefaults.colors(focusedTextColor = fg, unfocusedTextColor = fg)
                            )
                            Button(onClick = {
                                if (nickname.trim().length < 3) { error = "Введите никнейм (минимум 3 символа)"; return@Button }
                                loading = true; error = null; profile = null
                                scope.launch {
                                    try { profile = withContext(Dispatchers.IO) { loadProfile(nickname.trim()) } }
                                    catch (e: Exception) { error = e.message ?: "Не удалось загрузить профиль" }
                                    finally { loading = false }
                                }
                            }, modifier = Modifier.fillMaxWidth(), enabled = !loading) {
                                if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Color.White)
                                else Text("НАЙТИ ПРОФИЛЬ", fontWeight = FontWeight.Bold)
                            }
                            error?.let { Text(it, color = Color(0xFFFF6872), fontSize = 13.sp) }
                        }
                    }
                }
                item {
                    Text("СТАТИСТИКА ИГРОКА", color = muted, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                    if (profile == null) {
                        Card(colors = CardDefaults.cardColors(containerColor = panel), shape = RoundedCornerShape(18.dp)) {
                            Text("Найди игрока, чтобы увидеть его показатели.", color = muted, modifier = Modifier.padding(18.dp))
                        }
                    } else {
                        val p = profile!!
                        Text(p.nickname, color = fg, fontSize = 23.sp, fontWeight = FontWeight.Bold)
                        Text("EU SERVER  •  ID ${p.accountId}", color = muted, fontSize = 11.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            StatCard("ПОБЕДЫ", p.winRate, red, panel, muted, Modifier.weight(1f))
                            StatCard("БОИ", p.battles.toString(), fg, panel, muted, Modifier.weight(1f))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            StatCard("ПОБЕДЫ", p.wins.toString(), fg, panel, muted, Modifier.weight(1f))
                            StatCard("ПОРАЖЕНИЯ", p.losses.toString(), fg, panel, muted, Modifier.weight(1f))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            StatCard("СРЕДНИЙ УРОН", p.avgDamage, fg, panel, muted, Modifier.weight(1f))
                            StatCard("СРЕДНИЙ XP", p.avgXp.toString(), fg, panel, muted, Modifier.weight(1f))
                        }
                        Card(colors = CardDefaults.cardColors(containerColor = panel), shape = RoundedCornerShape(18.dp)) {
                            Column(Modifier.padding(16.dp)) {
                                Text("АКТИВНОСТЬ", color = red, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                Spacer(Modifier.height(8.dp))
                                Text("Сегодня · Вчера · Позавчера", color = fg, fontWeight = FontWeight.SemiBold)
                                Text("Счётчик по дням появится после включения локальной истории наблюдений. API аккаунта не предоставляет полную историю боёв по датам.", color = muted, fontSize = 12.sp)
                            }
                        }
                    }
                }
                item {
                    Text("BLITZ STATS  •  VERSION 0.1.0", color = muted, fontSize = 10.sp, modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun StatCard(label: String, value: String, valueColor: Color, panel: Color, muted: Color, modifier: Modifier = Modifier) {
    Card(modifier = modifier, colors = CardDefaults.cardColors(containerColor = panel), shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(14.dp)) {
            Text(label, color = muted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            Text(value, color = valueColor, fontSize = 23.sp, fontWeight = FontWeight.ExtraBold)
        }
    }
}

private fun loadProfile(nickname: String): BlitzProfile {
    val encoded = URLEncoder.encode(nickname, "UTF-8")
    val list = getJson(API + "account/list/?application_id=$APP_ID&search=$encoded&type=exact&limit=1")
    check(list.optString("status") == "ok") { apiMessage(list) }
    val first = list.optJSONArray("data")?.optJSONObject(0) ?: error("Игрок с таким никнеймом не найден на EU.")
    val id = first.optLong("account_id")
    check(id > 0) { "Не удалось получить ID аккаунта." }
    val info = getJson(API + "account/info/?application_id=$APP_ID&account_id=$id&fields=nickname%2Cstatistics.all.battles%2Cstatistics.all.wins%2Cstatistics.all.losses%2Cstatistics.all.damage_dealt%2Cstatistics.all.xp%2Clast_battle_time")
    check(info.optString("status") == "ok") { apiMessage(info) }
    val player = info.optJSONObject("data")?.optJSONObject(id.toString()) ?: error("Профиль не найден.")
    val stats = player.optJSONObject("statistics")?.optJSONObject("all") ?: JSONObject()
    return BlitzProfile(
        player.optString("nickname", nickname), id,
        stats.optLong("battles"), stats.optLong("wins"), stats.optLong("losses"),
        stats.optLong("damage_dealt"), if (stats.optLong("battles") > 0) stats.optLong("xp") / stats.optLong("battles") else 0,
        player.optLong("last_battle_time")
    )
}

private fun getJson(url: String): JSONObject {
    val connection = URL(url).openConnection() as HttpURLConnection
    connection.connectTimeout = 8000
    connection.readTimeout = 8000
    connection.setRequestProperty("Accept", "application/json")
    return try {
        val stream = if (connection.responseCode in 200..299) connection.inputStream else connection.errorStream
        JSONObject(stream.bufferedReader(Charsets.UTF_8).use { it.readText() })
    } finally { connection.disconnect() }
}

private fun apiMessage(json: JSONObject): String =
    json.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() } ?: "Ошибка API Wargaming"
