package com.blitzstats.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.asImageBitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.net.Uri
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

private const val APP_ID = "2c817d61e950c2e819e27e0c032e7fcb"
private const val API = "https://api.wotblitz.eu/wotb/"

data class BlitzProfile(val nickname: String, val accountId: Long, val battles: Long, val wins: Long, val losses: Long, val damage: Long, val xp: Long, val lastBattle: Long) {
    val winRate get() = if (battles > 0) String.format(Locale.US, "%.2f%%", wins * 100.0 / battles) else "—"
    val avgDamage get() = if (battles > 0) String.format(Locale.US, "%.0f", damage.toDouble() / battles) else "—"
    val avgXp get() = if (battles > 0) (xp / battles).toString() else "—"
}
data class SessionRecord(val nickname: String, val battles: Long, val wins: Long, val losses: Long, val damage: Long, val xp: Long, val startedAt: Long) {
    val rate get() = if (battles > 0) String.format(Locale.US, "%.1f%%", wins * 100.0 / battles) else "0%"
    val avgDamage get() = if (battles > 0) (damage / battles).toString() else "—"
    val avgXp get() = if (battles > 0) (xp / battles).toString() else "—"
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); setContent { BlitzStatsApp() } }
}

@Composable
private fun BlitzStatsApp() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { context.getSharedPreferences("blitz_stats", android.content.Context.MODE_PRIVATE) }
    var dark by remember { mutableStateOf(true) }
    var tab by remember { mutableStateOf(0) }
    var nickname by remember { mutableStateOf("") }
    var players by remember { mutableStateOf<List<BlitzProfile>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var sessionName by remember { mutableStateOf("") }
    var baseline by remember { mutableStateOf<BlitzProfile?>(null) }
    var latest by remember { mutableStateOf<BlitzProfile?>(null) }
    var startedAt by remember { mutableLongStateOf(0L) }
    var sessionActive by remember { mutableStateOf(false) }
    var sessionName2 by remember { mutableStateOf("") }
    var baseline2 by remember { mutableStateOf<BlitzProfile?>(null) }
    var latest2 by remember { mutableStateOf<BlitzProfile?>(null) }
    var startedAt2 by remember { mutableLongStateOf(0L) }
    var sessionActive2 by remember { mutableStateOf(false) }
    var refreshing2 by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf<List<SessionRecord>>(emptyList()) }
    var avatarUri by remember { mutableStateOf(prefs.getString("avatar_uri", null)) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var refreshing by remember { mutableStateOf(false) }
    val avatarPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try { context.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) { }
            avatarUri = uri.toString(); prefs.edit().putString("avatar_uri", avatarUri).apply()
        }
    }
    val scope = rememberCoroutineScope()
    val bg = if (dark) Color(0xFF090D14) else Color(0xFFF2F4F8)
    val panel = if (dark) Color(0xFF151C27) else Color.White
    val fg = if (dark) Color(0xFFF4F6FA) else Color(0xFF172033)
    val muted = if (dark) Color(0xFF9AA7B8) else Color(0xFF64748B)
    val red = Color(0xFFFF343F)

    LaunchedEffect(Unit) {
        players = prefs.getString("players", "").orEmpty().split("|").filter { it.isNotBlank() }.mapNotNull {
            try { withContext(Dispatchers.IO) { loadProfile(it) } } catch (_: Exception) { null }
        }
    }
    LaunchedEffect(sessionActive, baseline?.accountId) {
        while (sessionActive && baseline != null) {
            delay(30_000)
            try { latest = withContext(Dispatchers.IO) { loadProfile(sessionName) } } catch (_: Exception) { }
        }
    }
    LaunchedEffect(sessionActive2, baseline2?.accountId) {
        while (sessionActive2 && baseline2 != null) {
            delay(30_000)
            try { latest2 = withContext(Dispatchers.IO) { loadProfile(sessionName2) } } catch (_: Exception) { }
        }
    }
    LaunchedEffect(sessionActive, sessionActive2) {
        while (sessionActive || sessionActive2) { now = System.currentTimeMillis(); delay(1_000) }
    }

    MaterialTheme(colorScheme = if (dark) darkColorScheme(primary = red, background = bg, surface = panel) else lightColorScheme(primary = Color(0xFFD92332), background = bg, surface = panel)) {
        Surface(Modifier.fillMaxSize(), color = bg) {
            Column(Modifier.fillMaxSize().padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column {
                        Text("BLITZ STATS", color = fg, fontSize = 27.sp, fontWeight = FontWeight.Black, letterSpacing = 1.5.sp)
                        Text("PLAYER ANALYTICS  /  EU", color = red, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val avatarBitmap = remember(avatarUri) { avatarUri?.let { try { context.contentResolver.openInputStream(Uri.parse(it))?.use { stream -> BitmapFactory.decodeStream(stream)?.asImageBitmap() } } catch (_: Exception) { null } } }
                        if (avatarBitmap != null) Image(bitmap = avatarBitmap, contentDescription = "Аватар приложения", modifier = Modifier.size(42.dp).clip(CircleShape), contentScale = ContentScale.Crop)
                        else Surface(modifier = Modifier.size(42.dp).clip(CircleShape), color = panel) { Box(contentAlignment = Alignment.Center) { Text("＋", color = fg, fontSize = 22.sp) } }
                        TextButton(onClick = { avatarPicker.launch(arrayOf("image/*")) }) { Text("АВАТАР", color = fg) }
                        TextButton(onClick = { dark = !dark }) { Text(if (dark) "СВЕТЛАЯ" else "ТЁМНАЯ", color = fg) }
                    }
                }
                Spacer(Modifier.height(12.dp))
                TabRow(selectedTabIndex = tab, containerColor = panel, contentColor = red) {
                    Tab(tab == 0, { tab = 0 }, text = { Text("ИГРОКИ") })
                    Tab(tab == 1, { tab = 1 }, text = { Text("СЕССИЯ") })
                }
                Spacer(Modifier.height(12.dp))
                if (tab == 0) {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        item {
                            Card(colors = CardDefaults.cardColors(containerColor = panel), shape = RoundedCornerShape(18.dp)) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text("ДОБАВИТЬ ИГРОКА", color = muted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    OutlinedTextField(nickname, { nickname = it; error = null }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Игровой никнейм") }, keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None))
                                    Button(enabled = !loading, onClick = {
                                        val name = nickname.trim()
                                        if (name.length < 3) { error = "Введите никнейм (минимум 3 символа)"; return@Button }
                                        loading = true; error = null
                                        scope.launch {
                                            try {
                                                val p = withContext(Dispatchers.IO) { loadProfile(name) }
                                                players = (players.filterNot { it.accountId == p.accountId } + p)
                                                prefs.edit().putString("players", players.joinToString("|") { it.nickname }).apply()
                                                nickname = ""
                                            } catch (e: Exception) { error = e.message ?: "Ошибка загрузки" }
                                            finally { loading = false }
                                        }
                                    }, modifier = Modifier.fillMaxWidth()) { Text(if (loading) "ЗАГРУЗКА…" else "ДОБАВИТЬ В СПИСОК") }
                                    error?.let { Text(it, color = red, fontSize = 12.sp) }
                                }
                            }
                        }
                        item { Text("СОХРАНЁННЫЕ ИГРОКИ · ${players.size}", color = muted, fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                        if (players.isEmpty()) item { Text("Добавь никнеймы — статистика всех игроков появится здесь.", color = muted) }
                        items(players, key = { it.accountId }) { p ->
                            Card(colors = CardDefaults.cardColors(containerColor = panel), shape = RoundedCornerShape(16.dp)) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                                        Column(Modifier.weight(1f)) {
                                            Text(p.nickname, color = fg, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                                            Text("EU · ID ${p.accountId}", color = muted, fontSize = 10.sp)
                                        }
                                        TextButton(onClick = {
                                            players = players.filterNot { it.accountId == p.accountId }
                                            prefs.edit().putString("players", players.joinToString("|") { it.nickname }).apply()
                                        }) { Text("УДАЛИТЬ", color = red) }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        StatCard("БОИ", p.battles.toString(), fg, panel, muted, Modifier.weight(1f))
                                        StatCard("ПОБЕДЫ", p.winRate, red, panel, muted, Modifier.weight(1f))
                                        StatCard("СР. УРОН", p.avgDamage, fg, panel, muted, Modifier.weight(1f))
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        StatCard("ПОБЕД", p.wins.toString(), fg, panel, muted, Modifier.weight(1f))
                                        StatCard("ПОРАЖЕНИЙ", p.losses.toString(), fg, panel, muted, Modifier.weight(1f))
                                        StatCard("СР. XP", p.avgXp, fg, panel, muted, Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        item {
                            Card(colors = CardDefaults.cardColors(containerColor = panel), shape = RoundedCornerShape(18.dp)) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text("ЛИЧНАЯ СЕССИЯ", color = red, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    OutlinedTextField(sessionName, { sessionName = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Твой никнейм на EU") }, enabled = !sessionActive)
                                    if (!sessionActive) {
                                        Button(enabled = !loading, onClick = {
                                            if (sessionName.trim().length < 3) { error = "Введи свой никнейм"; return@Button }
                                            loading = true; error = null
                                            scope.launch {
                                                try {
                                                    val p = withContext(Dispatchers.IO) { loadProfile(sessionName.trim()) }
                                                    baseline = p; latest = p; startedAt = System.currentTimeMillis(); sessionActive = true
                                                } catch (e: Exception) { error = e.message ?: "Не удалось начать сессию" }
                                                finally { loading = false }
                                            }
                                        }, modifier = Modifier.fillMaxWidth()) { Text("НАЧАТЬ СЕССИЮ") }
                                    } else {
                                        Button(onClick = {
                                            val a = baseline!!; val b = latest ?: a
                                            val record = SessionRecord(a.nickname, (b.battles-a.battles).coerceAtLeast(0), (b.wins-a.wins).coerceAtLeast(0), (b.losses-a.losses).coerceAtLeast(0), (b.damage-a.damage).coerceAtLeast(0), (b.xp-a.xp).coerceAtLeast(0), startedAt)
                                            history = listOf(record) + history
                                            baseline = null; latest = null; sessionActive = false
                                        }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = red)) { Text("ЗАВЕРШИТЬ СЕССИЮ") }
                                    }
                                    error?.let { Text(it, color = red, fontSize = 12.sp) }
                                }
                            }
                        }
                        if (sessionActive && baseline != null) {
                            val a = baseline!!; val b = latest ?: a
                            val battles = (b.battles-a.battles).coerceAtLeast(0)
                            val wins = (b.wins-a.wins).coerceAtLeast(0)
                            val losses = (b.losses-a.losses).coerceAtLeast(0)
                            item {
                                Text("СЕССИЯ АКТИВНА · АВТООБНОВЛЕНИЕ КАЖДЫЕ 30 СЕК.", color = muted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                OutlinedButton(enabled = !refreshing, onClick = {
                                    refreshing = true
                                    scope.launch { try { latest = withContext(Dispatchers.IO) { loadProfile(sessionName) } } catch (e: Exception) { error = e.message ?: "Ошибка обновления" } finally { refreshing = false } }
                                }, modifier = Modifier.fillMaxWidth()) { Text(if (refreshing) "ОБНОВЛЯЮ…" else "ОБНОВИТЬ СЕЙЧАС") }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    StatCard("БОИ", battles.toString(), fg, panel, muted, Modifier.weight(1f))
                                    StatCard("WR СЕССИИ", if (battles > 0) String.format(Locale.US, "%.1f%%", wins*100.0/battles) else "—", red, panel, muted, Modifier.weight(1f))
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    StatCard("ПОБЕДЫ", wins.toString(), fg, panel, muted, Modifier.weight(1f))
                                    StatCard("ПОРАЖЕНИЯ", losses.toString(), fg, panel, muted, Modifier.weight(1f))
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    StatCard("СР. УРОН", if (battles > 0) ((b.damage-a.damage).coerceAtLeast(0)/battles).toString() else "—", fg, panel, muted, Modifier.weight(1f))
                                    StatCard("СР. XP", if (battles > 0) ((b.xp-a.xp).coerceAtLeast(0)/battles).toString() else "—", fg, panel, muted, Modifier.weight(1f))
                                }
                                Text("Время с начала: ${((now-startedAt)/60000)} мин. ${((now-startedAt)/1000)%60} сек.", color = muted, fontSize = 12.sp)
                            }
                        }
                        item {
                            Card(colors = CardDefaults.cardColors(containerColor = panel), shape = RoundedCornerShape(18.dp)) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text("ВТОРОЙ ИГРОК · ПАРАЛЛЕЛЬНАЯ СЕССИЯ", color = red, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    OutlinedTextField(sessionName2, { sessionName2 = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Никнейм второго игрока на EU") }, enabled = !sessionActive2)
                                    if (!sessionActive2) {
                                        Button(enabled = !loading, onClick = {
                                            if (sessionName2.trim().length < 3) { error = "Введи никнейм второго игрока"; return@Button }
                                            loading = true; error = null
                                            scope.launch {
                                                try {
                                                    val p = withContext(Dispatchers.IO) { loadProfile(sessionName2.trim()) }
                                                    baseline2 = p; latest2 = p; startedAt2 = System.currentTimeMillis(); sessionActive2 = true
                                                } catch (e: Exception) { error = e.message ?: "Не удалось начать сессию второго игрока" }
                                                finally { loading = false }
                                            }
                                        }, modifier = Modifier.fillMaxWidth()) { Text("НАЧАТЬ СЕССИЮ ВТОРОГО ИГРОКА") }
                                    } else {
                                        val a2 = baseline2!!; val b2 = latest2 ?: a2
                                        val n2 = (b2.battles-a2.battles).coerceAtLeast(0)
                                        val w2 = (b2.wins-a2.wins).coerceAtLeast(0)
                                        val l2 = (b2.losses-a2.losses).coerceAtLeast(0)
                                        Text("СЕССИЯ АКТИВНА · ОБНОВЛЕНИЕ 30 СЕК.", color = muted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                        OutlinedButton(enabled = !refreshing2, onClick = {
                                            refreshing2 = true
                                            scope.launch { try { latest2 = withContext(Dispatchers.IO) { loadProfile(sessionName2) } } catch (e: Exception) { error = e.message ?: "Ошибка обновления второго игрока" } finally { refreshing2 = false } }
                                        }, modifier = Modifier.fillMaxWidth()) { Text(if (refreshing2) "ОБНОВЛЯЮ…" else "ОБНОВИТЬ ВТОРОГО ИГРОКА") }
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            StatCard("БОИ", n2.toString(), fg, panel, muted, Modifier.weight(1f))
                                            StatCard("WR СЕССИИ", if (n2 > 0) String.format(Locale.US, "%.1f%%", w2*100.0/n2) else "—", red, panel, muted, Modifier.weight(1f))
                                        }
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            StatCard("ПОБЕДЫ", w2.toString(), fg, panel, muted, Modifier.weight(1f))
                                            StatCard("ПОРАЖЕНИЯ", l2.toString(), fg, panel, muted, Modifier.weight(1f))
                                        }
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            StatCard("СР. УРОН", if (n2 > 0) ((b2.damage-a2.damage).coerceAtLeast(0)/n2).toString() else "—", fg, panel, muted, Modifier.weight(1f))
                                            StatCard("СР. XP", if (n2 > 0) ((b2.xp-a2.xp).coerceAtLeast(0)/n2).toString() else "—", fg, panel, muted, Modifier.weight(1f))
                                        }
                                        Text("Время с начала: ${((now-startedAt2)/60000)} мин. ${((now-startedAt2)/1000)%60} сек.", color = muted, fontSize = 12.sp)
                                        Button(onClick = {
                                            history = listOf(SessionRecord(a2.nickname, n2, w2, l2, (b2.damage-a2.damage).coerceAtLeast(0), (b2.xp-a2.xp).coerceAtLeast(0), startedAt2)) + history
                                            baseline2 = null; latest2 = null; sessionActive2 = false
                                        }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = red)) { Text("ЗАВЕРШИТЬ СЕССИЮ ВТОРОГО ИГРОКА") }
                                    }
                                }
                            }
                        }
                        item { Text("ИСТОРИЯ СЕССИЙ", color = muted, fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                        if (history.isEmpty()) item { Text("Завершённые сессии будут отображаться здесь.", color = muted) }
                        items(history) { h ->
                            Card(colors = CardDefaults.cardColors(containerColor = panel)) {
                                Column(Modifier.padding(14.dp)) {
                                    Text(h.nickname, color = fg, fontWeight = FontWeight.Bold)
                                    Text("${h.battles} боёв · ${h.wins} побед · ${h.losses} поражений · WR ${h.rate}", color = muted, fontSize = 12.sp)
                                    Text("Средний урон ${h.avgDamage} · средний XP ${h.avgXp}", color = muted, fontSize = 12.sp)
                                }
                            }
                        }
                        item {
                            Text("Важно: счётчики берутся из общей статистики Wargaming и сравниваются с показателями на старте. Детали каждого отдельного боя API не отдаёт. Пока приложение открыто, данные обновляются примерно раз в минуту; при закрытом приложении отслеживание не гарантируется.", color = muted, fontSize = 11.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatCard(label: String, value: String, valueColor: Color, panel: Color, muted: Color, modifier: Modifier = Modifier) {
    Card(modifier = modifier, colors = CardDefaults.cardColors(containerColor = panel), shape = RoundedCornerShape(14.dp)) {
        Column(Modifier.padding(10.dp)) {
            Text(label, color = muted, fontSize = 9.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(5.dp))
            Text(value, color = valueColor, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold)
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
    return BlitzProfile(player.optString("nickname", nickname), id, stats.optLong("battles"), stats.optLong("wins"), stats.optLong("losses"), stats.optLong("damage_dealt"), stats.optLong("xp"), player.optLong("last_battle_time"))
}
private fun getJson(url: String): JSONObject {
    val c = URL(url).openConnection() as HttpURLConnection
    c.connectTimeout = 10000; c.readTimeout = 10000; c.setRequestProperty("Accept", "application/json")
    return try { val s = if (c.responseCode in 200..299) c.inputStream else c.errorStream; JSONObject(s.bufferedReader(Charsets.UTF_8).use { it.readText() }) } finally { c.disconnect() }
}
private fun apiMessage(j: JSONObject): String = j.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() } ?: "Ошибка API Wargaming"
