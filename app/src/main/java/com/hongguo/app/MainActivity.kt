package com.hongguo.app

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import dev.openhongguo.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URL

// ---------- 本地存储：收藏 / 历史 ----------
data class Saved(val id: String, val title: String, val cover: String,
                 val episodeCount: Int, val lastEpisode: Int)

class Store(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("xingying", Context.MODE_PRIVATE)
    var favorites by mutableStateOf(load("favs"))
    var history by mutableStateOf(load("history"))

    private fun load(key: String): List<Saved> = try {
        val arr = JSONArray(prefs.getString(key, "[]"))
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Saved(o.getString("id"), o.getString("title"), o.optString("cover"),
                o.optInt("count"), o.optInt("last", 1))
        }
    } catch (e: Exception) { emptyList() }

    private fun save() {
        fun enc(list: List<Saved>) = JSONArray(list.map {
            JSONObject().put("id", it.id).put("title", it.title).put("cover", it.cover)
                .put("count", it.episodeCount).put("last", it.lastEpisode)
        }).toString()
        prefs.edit().putString("favs", enc(favorites))
            .putString("history", enc(history)).apply()
    }

    fun isFav(id: String) = favorites.any { it.id == id }
    fun toggleFav(s: SeriesSummary) {
        favorites = if (isFav(s.id)) favorites.filter { it.id != s.id }
        else listOf(Saved(s.id, s.title, s.coverUrl, s.episodeCount, 1)) + favorites
        save()
    }
    fun recordHistory(s: SeriesSummary, episode: Int) {
        history = listOf(Saved(s.id, s.title, s.coverUrl, s.episodeCount, episode)) +
            history.filter { it.id != s.id }
        save()
    }
    fun lastEpisode(id: String) = history.firstOrNull { it.id == id }?.lastEpisode
}

fun Saved.toSummary() = SeriesSummary(id = id, title = title, coverUrl = cover,
    episodeCount = episodeCount)

sealed interface Screen {
    data object Tabs : Screen
    data class Detail(val series: SeriesSummary) : Screen
    data class Play(val series: SeriesSummary, val episodes: List<Episode>,
                    val index: Int) : Screen
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { App() }
    }
}

@Composable
fun App() {
    val ctx = LocalContext.current
    val store = remember { Store(ctx) }
    val client = remember { runCatching { OpenhongguoClient.create(ctx) }.getOrNull() }
    var screen by remember { mutableStateOf<Screen>(Screen.Tabs) }
    MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF0A84FF))) {
        when (val s = screen) {
            is Screen.Tabs -> TabsScreen(client, store) { screen = Screen.Detail(it) }
            is Screen.Detail -> DetailScreen(client, store, s.series,
                back = { screen = Screen.Tabs },
                play = { eps, i -> screen = Screen.Play(s.series, eps, i) })
            is Screen.Play -> PlayerScreen(client, store, s.series, s.episodes, s.index) {
                screen = Screen.Detail(s.series)
            }
        }
    }
}

@Composable
fun GlassBg(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().background(
        Brush.linearGradient(listOf(Color(0xFFD9EBFF), Color(0xFFF2F2FF), Color(0xFFEADFFF))))
    ) { content() }
}

@Composable
fun TabsScreen(client: OpenhongguoClient?, store: Store, open: (SeriesSummary) -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    var items by remember { mutableStateOf<List<SeriesSummary>>(emptyList()) }
    var cursor by remember { mutableStateOf("") }
    var cat by remember { mutableStateOf("精选") }
    var error by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun loadCategory(c: String) {
        cat = c
        if (client == null) { error = "初始化失败"; return }
        loading = true
        scope.launch {
            try {
                if (c == "精选") {
                    val page = client.discover()
                    items = page.items; cursor = page.cursor
                } else {
                    val page = client.search(c, SearchOptions(tab = "剧集"))
                    items = enrichCovers(client, page.items); cursor = ""
                }
                error = if (items.isEmpty()) "这个分类暂时没刷到剧" else ""
            } catch (e: Exception) { error = "加载失败：${e.message}" }
            loading = false
        }
    }
    fun loadMore() {
        if (client == null || loading || cursor.isEmpty()) return
        loading = true
        scope.launch {
            try {
                val page = client.discover(DiscoverOptions(cursor = cursor))
                items = items + page.items; cursor = page.cursor
            } catch (e: Exception) { error = "加载失败：${e.message}" }
            loading = false
        }
    }
    LaunchedEffect(Unit) { if (items.isEmpty()) loadCategory("精选") }

    GlassBg {
        Box(Modifier.fillMaxSize()) {
            when (tab) {
                0 -> HomeTab(store, items, cat, error, loading,
                    onCat = { loadCategory(it) }, onMore = { loadMore() }, open = open)
                1 -> RankTab(store, items, open)
                2 -> SearchTab(client, store, open)
                else -> MineTab(store, open)
            }
            // 悬浮圆角底栏
            Surface(
                Modifier.align(Alignment.BottomCenter)
                    .padding(horizontal = 28.dp, vertical = 18.dp)
                    .fillMaxWidth(),
                shape = RoundedCornerShape(36.dp),
                color = Color.White.copy(alpha = 0.82f),
                shadowElevation = 10.dp
            ) {
                Row(Modifier.padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly) {
                    val tabs = listOf(
                        Icons.Filled.Whatshot to "短剧",
                        Icons.Filled.EmojiEvents to "排行榜",
                        Icons.Filled.Search to "搜索",
                        Icons.Filled.Person to "我的")
                    tabs.forEachIndexed { i, (icon, label) ->
                        Column(
                            Modifier.clip(RoundedCornerShape(28.dp))
                                .background(if (tab == i) Color.White.copy(0.9f)
                                            else Color.Transparent)
                                .clickable { tab = i }
                                .padding(horizontal = 18.dp, vertical = 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(icon, label,
                                tint = if (tab == i) Color(0xFF0A84FF) else Color.DarkGray)
                            Text(label, fontSize = 11.sp,
                                color = if (tab == i) Color(0xFF0A84FF) else Color.DarkGray)
                        }
                    }
                }
            }
        }
    }
}

suspend fun enrichCovers(client: OpenhongguoClient,
                         list: List<SeriesSummary>): List<SeriesSummary> {
    if (list.none { it.coverUrl.isEmpty() }) return list
    return try {
        val details = client.getSeriesBatch(list.map { it.id })
        val covers = details.mapNotNull { d -> d.series?.let { it.id to it.coverUrl } }.toMap()
        list.map { if (it.coverUrl.isEmpty()) it.copy(coverUrl = covers[it.id] ?: "") else it }
    } catch (e: Exception) { list }
}

@Composable
fun SeriesCard(s: SeriesSummary, store: Store, open: (SeriesSummary) -> Unit) {
    Column(Modifier.clickable { open(s) }) {
        Box {
            AsyncImage(s.coverUrl, s.title, Modifier.fillMaxWidth().aspectRatio(0.72f)
                .clip(RoundedCornerShape(14.dp)).background(Color.Gray.copy(0.25f)),
                contentScale = ContentScale.Crop)
            IconButton(onClick = { store.toggleFav(s) },
                modifier = Modifier.align(Alignment.TopEnd).size(36.dp)) {
                Icon(if (store.isFav(s.id)) Icons.Filled.Favorite
                     else Icons.Filled.FavoriteBorder, "收藏",
                    tint = if (store.isFav(s.id)) Color.Red else Color.White)
            }
        }
        Text(s.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
            fontSize = 14.sp, color = Color(0xFF0A84FF),
            modifier = Modifier.padding(top = 6.dp))
        Text("全${s.episodeCount}集", fontSize = 12.sp, color = Color.Gray)
    }
}

@Composable
fun HomeTab(store: Store, items: List<SeriesSummary>, cat: String, error: String,
            loading: Boolean, onCat: (String) -> Unit, onMore: () -> Unit,
            open: (SeriesSummary) -> Unit) {
    val cats = listOf("精选", "都市", "甜宠", "逆袭", "古装", "悬疑", "玄幻", "家庭")
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Text("短剧", fontSize = 20.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.align(Alignment.CenterHorizontally).padding(12.dp))
        LazyRow(Modifier.padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(cats) { c ->
                Surface(shape = RoundedCornerShape(24.dp),
                    color = if (cat == c) Color(0xFF0A84FF) else Color.White.copy(0.75f),
                    modifier = Modifier.clickable { onCat(c) }) {
                    Text(c, Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                        color = if (cat == c) Color.White else Color.Black)
                }
            }
        }
        if (error.isNotEmpty()) {
            Text(error, color = Color.Red, modifier = Modifier.padding(16.dp))
        }
        if (loading && items.isEmpty()) {
            Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
        }
        LazyVerticalGrid(GridCells.Fixed(2),
            Modifier.fillMaxSize().padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = PaddingValues(top = 14.dp, bottom = 110.dp)) {
            if (cat == "精选" && store.history.isNotEmpty()) {
                item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(2) }) {
                    Column {
                        Text("继续观看", fontSize = 19.sp, fontWeight = FontWeight.Bold)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.padding(top = 10.dp)) {
                            items(store.history.take(10)) { h ->
                                Column(Modifier.width(118.dp)
                                    .clickable { open(h.toSummary()) }) {
                                    AsyncImage(h.cover, h.title,
                                        Modifier.fillMaxWidth().aspectRatio(0.72f)
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(Color.Gray.copy(0.25f)),
                                        contentScale = ContentScale.Crop)
                                    Text(h.title, maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        fontSize = 13.sp, color = Color(0xFF0A84FF),
                                        modifier = Modifier.padding(top = 5.dp))
                                    Text("看到第${h.lastEpisode}集",
                                        fontSize = 12.sp, color = Color.Gray)
                                }
                            }
                        }
                        Text("为你推荐", fontSize = 19.sp, fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(top = 18.dp))
                    }
                }
            }
            items(items, key = { it.id }) { s ->
                LaunchedEffect(s.id) { if (s == items.lastOrNull()) onMore() }
                SeriesCard(s, store, open)
            }
        }
    }
}

@Composable
fun RankTab(store: Store, items: List<SeriesSummary>, open: (SeriesSummary) -> Unit) {
    var board by remember { mutableStateOf("热播榜") }
    val rows = when (board) {
        "收藏榜" -> store.favorites.map { it.toSummary() }
        "新剧榜" -> items.reversed()
        else -> items
    }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Text("排行榜", fontSize = 20.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.align(Alignment.CenterHorizontally).padding(12.dp))
        Row(Modifier.padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            listOf("热播榜", "新剧榜", "收藏榜").forEach { b ->
                Surface(shape = RoundedCornerShape(24.dp),
                    color = if (board == b) Color(0xFF0A84FF) else Color.White.copy(0.75f),
                    modifier = Modifier.clickable { board = b }) {
                    Text(b, Modifier.padding(horizontal = 18.dp, vertical = 9.dp),
                        color = if (board == b) Color.White else Color.Black,
                        fontWeight = FontWeight.Bold)
                }
            }
        }
        if (rows.isEmpty()) {
            Box(Modifier.fillMaxSize(), Alignment.Center) {
                Text(if (board == "收藏榜") "还没收藏，先去短剧页逛逛" else "加载中…",
                    color = Color.Gray)
            }
        }
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(top = 14.dp, bottom = 110.dp)) {
            itemsIndexed(rows, key = { _, s -> s.id }) { i, s ->
                Surface(shape = RoundedCornerShape(18.dp),
                    color = Color.White.copy(0.78f),
                    modifier = Modifier.fillMaxWidth().clickable { open(s) }) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(40.dp).clip(CircleShape)
                            .background(if (i < 3) Color(0xFFFF7A00) else Color.Gray),
                            Alignment.Center) {
                            Text("${i + 1}", color = Color.White,
                                fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        }
                        Spacer(Modifier.width(14.dp))
                        AsyncImage(s.coverUrl, s.title,
                            Modifier.width(60.dp).height(80.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color.Gray.copy(0.25f)),
                            contentScale = ContentScale.Crop)
                        Spacer(Modifier.width(14.dp))
                        Column {
                            Text(s.title, fontWeight = FontWeight.Bold, maxLines = 2,
                                overflow = TextOverflow.Ellipsis)
                            Text("全${s.episodeCount}集", fontSize = 12.sp, color = Color.Gray)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SearchTab(client: OpenhongguoClient?, store: Store, open: (SeriesSummary) -> Unit) {
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<SeriesSummary>>(emptyList()) }
    var error by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun search() {
        if (client == null || query.isBlank()) return
        loading = true
        scope.launch {
            try {
                val page = client.search(query, SearchOptions(pageSize = 20, tab = "剧集"))
                results = page.items
                error = if (results.isEmpty()) "没搜到，换个剧名试试" else ""
                results = enrichCovers(client, results)
            } catch (e: Exception) { error = "搜索失败：${e.message}" }
            loading = false
        }
    }
    Column(Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = 14.dp)) {
        Text("搜索", fontSize = 20.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.align(Alignment.CenterHorizontally).padding(12.dp))
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(),
            placeholder = { Text("搜剧名") }, singleLine = true,
            trailingIcon = {
                IconButton(onClick = { search() }) { Icon(Icons.Filled.Search, "搜索") }
            },
            shape = RoundedCornerShape(24.dp))
        if (error.isNotEmpty()) Text(error, color = Color.Red,
            modifier = Modifier.padding(top = 12.dp))
        if (loading) Box(Modifier.fillMaxWidth().padding(30.dp), Alignment.Center) {
            CircularProgressIndicator()
        }
        LazyVerticalGrid(GridCells.Fixed(2), Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = PaddingValues(top = 14.dp, bottom = 110.dp)) {
            items(results, key = { it.id }) { SeriesCard(it, store, open) }
        }
    }
}

@Composable
fun MineTab(store: Store, open: (SeriesSummary) -> Unit) {
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Text("我的", fontSize = 20.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.align(Alignment.CenterHorizontally).padding(12.dp))
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 14.dp),
            contentPadding = PaddingValues(bottom = 110.dp)) {
            item { Text("我的收藏", fontSize = 18.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(vertical = 10.dp)) }
            if (store.favorites.isEmpty()) item {
                Text("还没收藏", color = Color.Gray)
            }
            items(store.favorites, key = { "f" + it.id }) { SavedRow(it, open) }
            item { Text("观看历史", fontSize = 18.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(vertical = 14.dp)) }
            if (store.history.isEmpty()) item { Text("还没看过", color = Color.Gray) }
            items(store.history, key = { "h" + it.id }) { SavedRow(it, open) }
        }
    }
}

@Composable
fun SavedRow(s: Saved, open: (SeriesSummary) -> Unit) {
    Surface(shape = RoundedCornerShape(16.dp), color = Color.White.copy(0.78f),
        modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)
            .clickable { open(s.toSummary()) }) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            AsyncImage(s.cover, s.title, Modifier.width(52.dp).height(70.dp)
                .clip(RoundedCornerShape(8.dp)).background(Color.Gray.copy(0.25f)),
                contentScale = ContentScale.Crop)
            Spacer(Modifier.width(12.dp))
            Column {
                Text(s.title, fontWeight = FontWeight.Bold, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
                Text("看到第${s.lastEpisode}集 · 全${s.episodeCount}集",
                    fontSize = 12.sp, color = Color.Gray)
            }
        }
    }
}

@Composable
fun DetailScreen(client: OpenhongguoClient?, store: Store, series: SeriesSummary,
                 back: () -> Unit, play: (List<Episode>, Int) -> Unit) {
    var episodes by remember { mutableStateOf<List<Episode>>(emptyList()) }
    var error by remember { mutableStateOf("") }
    BackHandler { back() }
    LaunchedEffect(series.id) {
        if (client == null) { error = "初始化失败"; return@LaunchedEffect }
        try {
            var all = listOf<Episode>()
            var cursor: String? = null
            do {
                val page = client.listEpisodes(series.id,
                    EpisodeOptions(cursor = cursor, pageSize = 100))
                all = all + page.items
                cursor = page.cursor.ifEmpty { null }
            } while (cursor != null && all.size < 2000)
            episodes = all
            if (episodes.isEmpty()) error = "没拿到选集"
        } catch (e: Exception) { error = "加载失败：${e.message}" }
    }
    val resumeIndex = store.lastEpisode(series.id)?.let { last ->
        episodes.indexOfFirst { it.number == last }.takeIf { it >= 0 }
    } ?: 0
    GlassBg {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = back) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                }
                Text(series.title, fontWeight = FontWeight.Bold, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
            }
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp),
                contentPadding = PaddingValues(bottom = 30.dp)) {
                item {
                    Row {
                        AsyncImage(series.coverUrl, series.title,
                            Modifier.width(130.dp).aspectRatio(0.72f)
                                .clip(RoundedCornerShape(16.dp))
                                .background(Color.Gray.copy(0.25f)),
                            contentScale = ContentScale.Crop)
                        Spacer(Modifier.width(16.dp))
                        Column(Modifier.weight(1f)) {
                            Text(series.title, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                            Text("全${if (episodes.isNotEmpty()) episodes.size
                                    else series.episodeCount}集",
                                color = Color.Gray, modifier = Modifier.padding(top = 6.dp))
                            if (series.description.isNotEmpty()) {
                                Text(series.description, maxLines = 5,
                                    overflow = TextOverflow.Ellipsis, fontSize = 13.sp,
                                    modifier = Modifier.padding(top = 8.dp))
                            }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(onClick = { if (episodes.isNotEmpty())
                            play(episodes, resumeIndex) },
                            enabled = episodes.isNotEmpty(),
                            modifier = Modifier.weight(1f)) {
                            Icon(Icons.Filled.PlayArrow, null)
                            Text(if (resumeIndex > 0)
                                "继续播放第${episodes[resumeIndex].number}集" else "立即播放")
                        }
                        OutlinedButton(onClick = { store.toggleFav(series) }) {
                            Icon(if (store.isFav(series.id)) Icons.Filled.Favorite
                                 else Icons.Filled.FavoriteBorder, null,
                                tint = if (store.isFav(series.id)) Color.Red
                                       else Color.Unspecified)
                            Text("收藏")
                        }
                    }
                    if (error.isNotEmpty()) Text(error, color = Color.Red,
                        modifier = Modifier.padding(top = 14.dp))
                    if (episodes.isEmpty() && error.isEmpty()) {
                        Box(Modifier.fillMaxWidth().padding(40.dp), Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    }
                    Text("选集", fontSize = 18.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(top = 20.dp, bottom = 10.dp))
                }
                val rows = episodes.chunked(5)
                items(rows) { row ->
                    Row(Modifier.fillMaxWidth().padding(bottom = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        row.forEach { ep ->
                            val idx = episodes.indexOf(ep)
                            Surface(shape = RoundedCornerShape(12.dp),
                                color = if (idx == resumeIndex && resumeIndex > 0)
                                    Color(0xFF0A84FF) else Color.White.copy(0.8f),
                                modifier = Modifier.weight(1f)
                                    .clickable(enabled = ep.playable) {
                                        play(episodes, idx)
                                    }) {
                                Text("${ep.number}",
                                    Modifier.padding(vertical = 13.dp),
                                    color = if (idx == resumeIndex && resumeIndex > 0)
                                        Color.White else Color.Black)
                            }
                        }
                        repeat(5 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

// ---------- 播放 ----------
suspend fun resolveEpisodeFile(ctx: Context, client: OpenhongguoClient,
                               episodeId: String, maxHeight: Int): String =
    withContext(Dispatchers.IO) {
        val file = File(ctx.cacheDir, "ep2-$episodeId-$maxHeight.mp4")
        if (file.exists() && file.length() > 0) return@withContext file.absolutePath
        val result = client.resolvePlayback(episodeId)
        val streams = result.playback.streams.filter { it.url.isNotEmpty() && !it.hls && !it.dash }
        val stream = streams.filter { it.height <= maxHeight }
            .maxByOrNull { it.height } ?: streams.minByOrNull { it.height }
            ?: throw Exception("这集没有可用播放地址")
        if (!stream.protected) return@withContext stream.url
        val key = result.contentKey?.key?.takeIf { it.isNotEmpty() }
            ?: throw Exception("这集加密且没拿到密钥")
        val bytes = URL(stream.url).openStream().use { it.readBytes() }
        val plain = Cenc.decrypt(bytes, key) ?: throw Exception("解密失败")
        file.writeBytes(plain)
        file.absolutePath
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(client: OpenhongguoClient?, store: Store, series: SeriesSummary,
                 episodes: List<Episode>, startIndex: Int, back: () -> Unit) {
    val ctx = LocalContext.current
    val activity = ctx as? Activity
    var index by remember { mutableIntStateOf(startIndex) }
    var error by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var paused by remember { mutableStateOf(false) }
    var rate by remember { mutableFloatStateOf(1f) }
    var maxHeight by remember { mutableIntStateOf(720) }
    var fillScreen by remember { mutableStateOf(false) }
    var landscape by remember { mutableStateOf(false) }
    var showMore by remember { mutableStateOf(false) }
    var showEpisodes by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var notice by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    val player = remember {
        ExoPlayer.Builder(ctx).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            player.release()
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }
    fun toggleLandscape() {
        landscape = !landscape
        activity?.requestedOrientation = if (landscape)
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }
    BackHandler {
        if (landscape) toggleLandscape() else back()
    }

    LaunchedEffect(index, maxHeight) {
        if (client == null) { error = "初始化失败"; loading = false; return@LaunchedEffect }
        loading = true; error = ""; paused = false
        store.recordHistory(series, episodes[index].number)
        try {
            val path = resolveEpisodeFile(ctx, client, episodes[index].id, maxHeight)
            player.setMediaItem(MediaItem.fromUri(path))
            player.prepare()
            player.playbackParameters = player.playbackParameters.withSpeed(rate)
            player.play()
            loading = false
            // 预加载下一集
            if (index + 1 < episodes.size) {
                scope.launch(Dispatchers.IO) {
                    runCatching {
                        resolveEpisodeFile(ctx, client, episodes[index + 1].id, maxHeight)
                    }
                }
            }
        } catch (e: Exception) {
            error = e.message ?: "加载失败"; loading = false
        }
    }
    // 进度 + 播完自动下一集
    LaunchedEffect(player) {
        while (true) {
            val dur = player.duration
            if (dur > 0) progress = player.currentPosition.toFloat() / dur
            if (player.playbackState == Player.STATE_ENDED &&
                index < episodes.size - 1) index++
            delay(500)
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)
        .pointerInput(index) {
            detectTapGestures {
                if (player.isPlaying) { player.pause(); paused = true }
                else { player.play(); paused = false }
            }
        }
        .pointerInput(index) {
            var total = 0f
            detectDragGestures(onDragEnd = {
                if (total < -120 && index < episodes.size - 1) index++
                if (total > 120 && index > 0) index--
                total = 0f
            }) { _, drag -> total += drag.y }
        }) {
        AndroidView(factory = { c ->
            PlayerView(c).apply {
                this.player = player
                useController = false
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
        }, update = { v ->
            v.resizeMode = if (fillScreen) AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                           else AspectRatioFrameLayout.RESIZE_MODE_FIT
        }, modifier = Modifier.fillMaxSize())

        if (loading) {
            Column(Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = Color.White)
                Text("正在下载解密…", color = Color.White,
                    modifier = Modifier.padding(top = 12.dp))
            }
        }
        if (error.isNotEmpty()) {
            Column(Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text(error, color = Color.White)
                Button(onClick = { index = index; maxHeight = maxHeight },
                    modifier = Modifier.padding(top = 14.dp)) { Text("重试") }
            }
        }
        if (paused) {
            Box(Modifier.align(Alignment.Center).size(120.dp).clip(CircleShape)
                .background(Color.Black.copy(0.35f)), Alignment.Center) {
                Icon(Icons.Filled.Pause, "已暂停", tint = Color.White.copy(0.92f),
                    modifier = Modifier.size(72.dp))
            }
        }
        // 顶部：返回+集数 / 倍速 / 三点
        Row(Modifier.fillMaxWidth().statusBarsPadding()
            .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.clip(RoundedCornerShape(12.dp))
                .clickable { if (landscape) toggleLandscape() else back() }
                .padding(horizontal = 10.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回", tint = Color.White,
                    modifier = Modifier.size(28.dp))
                Text("第${episodes[index].number}集", color = Color.White,
                    fontSize = 19.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.weight(1f))
            var speedMenu by remember { mutableStateOf(false) }
            Box {
                Row(Modifier.clip(RoundedCornerShape(12.dp))
                    .clickable { speedMenu = true }
                    .padding(horizontal = 12.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Speed, "倍速", tint = Color.White,
                        modifier = Modifier.size(28.dp))
                    Text("${trimRate(rate)}x", color = Color.White,
                        fontSize = 19.sp, fontWeight = FontWeight.Bold)
                }
                DropdownMenu(speedMenu, { speedMenu = false }) {
                    listOf(0.75f, 1f, 1.25f, 1.5f, 2f, 2.5f, 3f).forEach { r ->
                        DropdownMenuItem(text = { Text("${trimRate(r)}x") },
                            onClick = {
                                rate = r
                                player.playbackParameters =
                                    player.playbackParameters.withSpeed(r)
                                speedMenu = false
                            })
                    }
                }
            }
            IconButton(onClick = { showMore = true }, Modifier.size(52.dp)) {
                Icon(Icons.Filled.MoreVert, "更多", tint = Color.White,
                    modifier = Modifier.size(30.dp))
            }
        }
        // 底部：剧名/集数/进度条/选集条/横屏
        Column(Modifier.align(Alignment.BottomStart).fillMaxWidth()
            .navigationBarsPadding().padding(horizontal = 16.dp, vertical = 18.dp)) {
            Text(series.title, color = Color.White, fontSize = 20.sp,
                fontWeight = FontWeight.Bold, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            Text("第${episodes[index].number}集 / 全${episodes.size}集",
                color = Color.White.copy(0.85f), fontSize = 14.sp,
                modifier = Modifier.padding(top = 4.dp))
            Slider(progress, onValueChange = { progress = it },
                onValueChangeFinished = {
                    val dur = player.duration
                    if (dur > 0) player.seekTo((dur * progress).toLong())
                },
                colors = SliderDefaults.colors(thumbColor = Color.White,
                    activeTrackColor = Color.White,
                    inactiveTrackColor = Color.White.copy(0.35f)))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = RoundedCornerShape(14.dp),
                    color = Color.White.copy(0.22f),
                    modifier = Modifier.weight(1f).clickable { showEpisodes = true }) {
                    Text("选集 · 全${episodes.size}集 · 免费观看", color = Color.White,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 15.dp))
                }
                IconButton(onClick = { toggleLandscape() }, Modifier.size(52.dp)) {
                    Icon(Icons.Filled.Fullscreen, "横屏", tint = Color.White,
                        modifier = Modifier.size(30.dp))
                }
            }
        }
    }

    if (showEpisodes) {
        ModalBottomSheet(onDismissRequest = { showEpisodes = false }) {
            Text("选集", fontWeight = FontWeight.Bold, fontSize = 18.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            LazyVerticalGrid(GridCells.Fixed(5),
                Modifier.fillMaxWidth().heightIn(max = 420.dp)
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 24.dp)) {
                items(episodes.size) { i ->
                    Surface(shape = RoundedCornerShape(12.dp),
                        color = if (i == index) Color(0xFF0A84FF)
                                else Color.Gray.copy(0.15f),
                        modifier = Modifier.clickable {
                            index = i; showEpisodes = false
                        }) {
                        Text("${episodes[i].number}",
                            Modifier.padding(vertical = 13.dp),
                            color = if (i == index) Color.White else Color.Black)
                    }
                }
            }
        }
    }
    if (showMore) {
        ModalBottomSheet(onDismissRequest = { showMore = false }) {
            Column(Modifier.padding(horizontal = 18.dp)
                .padding(bottom = 30.dp)) {
                Text("当前倍速", fontWeight = FontWeight.Bold)
                Row(Modifier.padding(vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0.75f, 1f, 1.25f, 1.5f, 2f, 2.5f, 3f).forEach { r ->
                        Surface(shape = RoundedCornerShape(20.dp),
                            color = if (rate == r) Color(0xFF0A84FF)
                                    else Color.Gray.copy(0.15f),
                            modifier = Modifier.clickable {
                                rate = r
                                player.playbackParameters =
                                    player.playbackParameters.withSpeed(r)
                            }) {
                            Text("${trimRate(r)}x",
                                Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                color = if (rate == r) Color.White else Color.Black,
                                fontSize = 13.sp)
                        }
                    }
                }
                Text("清晰度", fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 8.dp))
                Row(Modifier.padding(vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(360, 480, 540, 720, 1080).forEach { h ->
                        Surface(shape = RoundedCornerShape(20.dp),
                            color = if (maxHeight == h) Color(0xFF0A84FF)
                                    else Color.Gray.copy(0.15f),
                            modifier = Modifier.clickable {
                                maxHeight = h; showMore = false
                            }) {
                            Text("${h}P",
                                Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                color = if (maxHeight == h) Color.White else Color.Black,
                                fontSize = 13.sp)
                        }
                    }
                }
                MoreRow(if (store.isFav(series.id)) Icons.Filled.Favorite
                        else Icons.Filled.FavoriteBorder,
                    if (store.isFav(series.id)) "取消收藏" else "收藏") {
                    store.toggleFav(series)
                }
                MoreRow(Icons.Filled.Download, "下载到本地") {
                    notice = "本集已缓存到本地，离线可播"
                }
                MoreRow(Icons.Filled.AspectRatio,
                    if (fillScreen) "画幅：满屏播放" else "画幅：还原画幅") {
                    fillScreen = !fillScreen
                }
                MoreRow(Icons.Filled.Fullscreen,
                    if (landscape) "竖屏播放" else "横屏播放") {
                    toggleLandscape(); showMore = false
                }
                if (notice.isNotEmpty()) Text(notice, fontSize = 12.sp,
                    color = Color.Gray, modifier = Modifier.padding(top = 10.dp))
            }
        }
    }
}

@Composable
fun MoreRow(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String,
            onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onClick() }.padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, label)
        Spacer(Modifier.width(14.dp))
        Text(label, fontSize = 16.sp)
    }
}

fun trimRate(r: Float): String =
    if (r == r.toInt().toFloat()) r.toInt().toString() else r.toString()
