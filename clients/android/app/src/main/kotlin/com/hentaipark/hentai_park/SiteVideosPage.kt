package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import org.json.JSONObject
import uniffi.park_ffi.LibraryWork
import uniffi.park_ffi.ProgressStore
import uniffi.park_ffi.SourceImages
import uniffi.park_ffi.StorageException

/** Outlives the page, so opening a work and returning keeps the stream and its position. */
internal class SiteVideoSession {
    var feed by mutableStateOf<SiteVideoFeed?>(null)
    var saved by mutableStateOf<List<MovieClip>?>(null)
    var savedFocus by mutableIntStateOf(0)
    var failures by mutableStateOf(emptyMap<String, String>())
    /** Set when the page is opened, so returning from the player does not start playback again. */
    var entering by mutableStateOf(false)
    /** Kept across clips. Each new playback starts from the saved preference. */
    var muted by mutableStateOf(false)
    val playing get() = feed != null || saved != null

    fun stop() {
        feed?.let { failures = it.failures.toMap(); it.close() }
        feed = null
        saved = null
    }
}

@Composable
internal fun SiteVideosPage(
    store: ProgressStore,
    prefs: ReaderPreferences,
    session: SiteVideoSession,
    home: HomeShelves,
    works: List<LibraryWork>?,
    revision: Int,
    scope: CoroutineScope,
    open: (source: String, id: String, preview: JSONObject?) -> Unit,
    changed: () -> Unit,
    back: () -> Unit,
) {
    val context = LocalContext.current
    var tab by rememberSaveable { mutableIntStateOf(0) }
    LoadHomeSites(home, prefs, true)
    BackHandler(!session.playing) { if (tab != 0) tab = 0 else back() }
    val catalog = home.catalog
    val videos = remember(works, catalog) {
        val live = catalog.orEmpty().filter { it.optString("category") == "live" }.map { it.optString("key") }.toSet()
        works.orEmpty().filter {
            it.media == "video" && it.source != "local" && it.contentDomain != "live" && it.source !in live
        }
    }
    fun play(row: LibraryWork, rows: List<LibraryWork>) {
        scope.launch {
            try {
                val clips = savedClips(store, rows)
                session.savedFocus = rows.indexOfFirst { it.source == row.source && it.workId == row.workId }.coerceAtLeast(0)
                session.muted = prefs.siteVideoMuted
                session.saved = clips
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                showParkToast(context, prefs.tr("加载失败"))
            }
        }
    }
    fun start(sites: List<JSONObject>) {
        session.stop()
        session.failures = emptyMap()
        session.muted = prefs.siteVideoMuted
        session.feed = SiteVideoFeed(context, prefs, sites, scope).also { it.fill(0) }
    }
    // Sites were confirmed earlier: go straight to the player once the catalog is known.
    LaunchedEffect(catalog, session.entering, tab) {
        if (!session.entering) return@LaunchedEffect
        if (tab == 0 && prefs.siteVideoSites.isNotEmpty()) {
            val sites = (catalog ?: return@LaunchedEffect)
                .filter { it.canFlow() && it.getString("key") in prefs.siteVideoSites }
            if (sites.isNotEmpty()) start(sites)
        }
        session.entering = false
    }
    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Column(Modifier.weight(1f).fillMaxWidth()) {
            when (tab) {
                0 -> SiteVideoPicker(prefs, home, session.failures, back, ::start)
                1 -> SiteVideoFavorites(store, prefs, videos, catalog.orEmpty(), works != null, ::play, open, changed, back)
                else -> HistoryPage(store, prefs, remember(videos) { videos.filter { it.historyMs != null } },
                    catalog.orEmpty().filter(JSONObject::canFlow), "", revision, null,
                    resume = ::play, details = { row, _ -> open(row.source, row.workId, null) }, changed = changed, back = back)
            }
        }
        HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
        NavigationBar(windowInsets = WindowInsets(0.dp), containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
            listOf("视频" to R.drawable.play_action, "收藏" to R.drawable.nav_favorites, "历史" to R.drawable.restore_order)
                .forEachIndexed { index, (label, icon) ->
                    NavigationBarItem(tab == index, { tab = index }, { Icon(painterResource(icon), null, Modifier.size(24.dp)) },
                        label = { Text(prefs.tr(label)) })
                }
        }
    }
    if (session.playing) SiteVideoPlayer(store, prefs, session, catalog.orEmpty(), open, browseSaved = { history ->
        session.stop()
        tab = if (history) 2 else 1
        changed()
    }) {
        session.stop()
        changed()
    }
}

@Composable
private fun SiteVideoPicker(
    prefs: ReaderPreferences,
    home: HomeShelves,
    failures: Map<String, String>,
    back: () -> Unit,
    start: (List<JSONObject>) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val sites = remember(home.catalog) { home.catalog?.filter(JSONObject::canFlow) }
    val writes = rememberPreferenceWrites()
    // Ticks stay local until confirmed. Saved sites that are missing now keep their place.
    var ticked by rememberSaveable { mutableStateOf(ArrayList(prefs.siteVideoSites)) }
    val chosen = sites.orEmpty().filter { it.getString("key") in ticked }
    Row(Modifier.fillMaxWidth().padding(horizontal = ParkGap.iconEdge), verticalAlignment = Alignment.CenterVertically) {
        ParkBackButton(prefs, onClick = back)
        Text(prefs.tr("站点视频"), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (!sites.isNullOrEmpty()) {
            val all = chosen.size == sites.size
            ParkTool(prefs.tr(if (all) "取消全选" else "全选")) {
                val keys = sites.map { it.getString("key") }.toSet()
                ticked = ArrayList(if (all) ticked - keys else ticked.toSet() + keys)
            }
        }
    }
    if (sites == null) {
        if (home.failed) Failure("站点加载失败，请重试", prefs::tr) { home.revision++ } else PageLoading()
        return
    }
    if (sites.isEmpty()) {
        ParkEmptyState(R.drawable.nav_discovery, prefs.tr("没有可用的视频站点"))
        return
    }
    val groups = remember(sites) { sites.groupBy { it.optString("category") } }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f)) {
            item { Text(prefs.tr("勾选的站点会混在一起播放，上下滑动切换视频。"),
                Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.s),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            item {
                SettingsSwitch(prefs.tr("进入视频页默认静音"), prefs.siteVideoMuted) { value ->
                    writes.save { prefs.changeSiteVideoMuted(value) }
                }
                SettingChoice(prefs.tr("预加载视频数"), prefs.siteVideoPreload, (0..5).associateWith(Int::toString),
                    enabled = !prefs.dataSaver) {
                    writes.save { prefs.changeSiteVideoPreload(it) }
                }
                if (writes.failed) Text(prefs.tr("保存失败，请重试"), Modifier.padding(horizontal = ParkGap.page),
                    color = MaterialTheme.colorScheme.error)
            }
            for ((category, rows) in groups) {
                item(key = "group/$category") {
                    Text(prefs.tr(domainNames[category] ?: "其他"), Modifier.padding(ParkGap.page, ParkGap.m, ParkGap.page, ParkGap.xs),
                        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                }
                items(rows, key = { it.getString("key") }) { site ->
                    val key = site.getString("key")
                    val selected = key in ticked
                    Row(Modifier.fillMaxWidth().toggleable(selected, role = Role.Checkbox) { on ->
                        ticked = ArrayList(if (on) ticked + key else ticked - key)
                    }.heightIn(min = 52.dp).padding(horizontal = ParkGap.page, vertical = ParkGap.xs),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ParkGap.m)) {
                        SiteMark(key, site, prefs, 28.dp)
                        Column(Modifier.weight(1f)) {
                            Text(site.optString("name", key), style = MaterialTheme.typography.bodyLarge)
                            val problem = failures[key]
                            if (problem != null) Text(prefs.tr(problem), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error)
                            else if (site.optBoolean("accountRequired")) Text(prefs.tr("需要先登录该站点"),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Checkbox(selected, null)
                    }
                }
            }
        }
        ParkButton(enabled = chosen.isNotEmpty(), onClick = {
            scope.launch {
                try {
                    prefs.saveSiteVideoSites(ticked.toSet())
                } catch (_: StorageException) {
                    showParkToast(context, prefs.tr("保存失败，请重试"))
                }
                start(chosen)
            }
        },
            modifier = Modifier.fillMaxWidth().padding(horizontal = ParkGap.page, vertical = ParkGap.m)) {
            Text(prefs.tr("确认并播放") + " · " + chosen.size)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun SiteVideoFavorites(
    store: ProgressStore,
    prefs: ReaderPreferences,
    videos: List<LibraryWork>,
    catalog: List<JSONObject>,
    loaded: Boolean,
    play: (LibraryWork, List<LibraryWork>) -> Unit,
    open: (String, String, JSONObject?) -> Unit,
    changed: () -> Unit,
    back: () -> Unit,
) {
    var folder by rememberSaveable { mutableStateOf<String?>(null) }
    var managing by rememberSaveable { mutableStateOf(false) }
    var actions by remember { mutableStateOf<LibraryWork?>(null) }
    if (managing) {
        Dialog({ managing = false; changed() }, DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize()) { CategoryManager(store, prefs) { managing = false; changed() } }
        }
    }
    val favorites = remember(videos) { videos.filter { it.favorite } }
    val folders = remember(favorites) { favorites.flatMap { it.categoryNames }.distinct().sorted() }
    LaunchedEffect(folders) { if (folder != null && folder != "" && folder !in folders) folder = null }
    val visible = remember(favorites, folder) {
        when (val name = folder) {
            null -> favorites
            "" -> favorites.filter { it.categoryNames.isEmpty() }
            else -> favorites.filter { name in it.categoryNames }
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = ParkGap.iconEdge), verticalAlignment = Alignment.CenterVertically) {
        ParkBackButton(prefs, onClick = back)
        Text(prefs.tr("收藏"), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
        ParkTool(prefs.tr("管理收藏夹")) { managing = true }
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = ParkGap.page),
        horizontalArrangement = Arrangement.spacedBy(ParkGap.s)) {
        FilterChip(folder == null, { folder = null }, { Text(prefs.tr("全部")) })
        if (folders.isNotEmpty()) FilterChip(folder == "", { folder = "" }, { Text(prefs.tr("未分类")) })
        for (name in folders) FilterChip(folder == name, { folder = name }, { Text(name) })
    }
    if (!loaded) PageLoading()
    else if (visible.isEmpty()) ParkEmptyState(R.drawable.nav_favorites, prefs.tr("还没有收藏的视频"))
    else LazyVerticalGrid(GridCells.Adaptive(150.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(ParkGap.page),
        horizontalArrangement = Arrangement.spacedBy(ParkGap.m), verticalArrangement = Arrangement.spacedBy(ParkGap.m)) {
        items(visible, key = { it.source + "\n" + it.workId }) { row ->
            Column(Modifier.combinedClickable(onClick = { play(row, visible) },
                onLongClickLabel = prefs.tr("更多"), onLongClick = { actions = row })) {
                LibraryCover(store, row, prefs, Modifier.fillMaxWidth().aspectRatio(4f / 3f))
                Text(row.title, Modifier.padding(top = ParkGap.xs), style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(catalog.firstOrNull { it.optString("key") == row.source }?.optString("name") ?: row.source,
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
    }
    actions?.let { row ->
        WorkActions(store, prefs, row.source, row.workId, row.title, catalog.associateBy { it.optString("key") },
            changed = { actions = null; changed() }, dismiss = { actions = null },
            details = { actions = null; open(row.source, row.workId, null) },
            openExisting = { source, id -> actions = null; open(source, id, null) })
    }
}

@Composable
private fun SiteVideoPlayer(
    store: ProgressStore,
    prefs: ReaderPreferences,
    session: SiteVideoSession,
    catalog: List<JSONObject>,
    open: (String, String, JSONObject?) -> Unit,
    browseSaved: (history: Boolean) -> Unit,
    back: () -> Unit,
) {
    val context = LocalContext.current
    val feed = session.feed
    val clips: List<MovieClip> = feed?.clips ?: session.saved.orEmpty()
    val manifests = remember { mutableStateMapOf<String, JSONObject>() }
    val images = remember { mutableStateMapOf<String, SourceImages>() }
    var position by remember { mutableIntStateOf(if (feed != null) feed.focus else session.savedFocus) }
    // Only the sites around the current clip keep a manifest and an image loader open.
    val nearby = clips.subList((position - 1).coerceIn(0, clips.size), (position + 3).coerceIn(0, clips.size))
        .mapNotNull { it.source }.distinct()
    for (source in nearby) key(source) {
        LaunchedEffect(source) {
            var acquired: SourceImages? = null
            try {
                sourceCall(context) { service, request -> acquired = service.sourceImages(source, store, request) }
                acquired?.let { images[source] = it }
                if (source !in manifests) {
                    manifests[source] = JSONObject(sourceCall(context) { service, request -> service.sourceManifest(source, request) })
                }
                awaitCancellation()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Covers and comments are optional here. Playback reports its own failure.
            } finally {
                images.remove(source)
                acquired?.close()
            }
        }
    }
    if (clips.isEmpty()) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        Dialog(back, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            val view = LocalView.current
            ApplyDarkSystemBars((view.parent as? DialogWindowProvider)?.window, view, lifecycle)
            ReaderTheme(prefs, dark = true) {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    val failed = feed?.loading == false
                    ShortVideoTailContent(prefs, loading = feed?.loading == true,
                        error = if (failed) feed?.failures?.values?.firstOrNull() else null,
                        hasMore = feed?.hasMore == true, allFiltered = false, searchOnly = false,
                        onLoadMore = { feed?.retry() }, onRefresh = feed?.let { { it.retry() } },
                        modifier = Modifier.fillMaxSize().systemBarsPadding())
                    ShortVideoTopBar(title = prefs.tr("站点视频"), prefs = prefs, showInfo = false, drama = false,
                        showBlocked = false, translation = null, onTranslationChange = null, onBack = back,
                        onToggleBlocked = null, onSearch = null, onRefresh = null, onShortSettings = null, onSiteSettings = null)
                }
            }
        }
        return
    }
    VerticalMovies(
        store = store,
        source = "site-videos",
        clips = clips,
        initial = position.coerceIn(clips.indices),
        drama = false,
        prefs = prefs,
        more = { feed?.fill(position) },
        back = back,
        pageClicked = { feed?.retry() },
        focused = { clip ->
            position = clips.indexOfFirst { it.identity == clip.identity }.coerceAtLeast(0)
            if (feed != null) feed.focus = position else session.savedFocus = position
            feed?.fill(position)
        },
        refresh = feed?.let { { it.retry() } },
        restoreByIdentity = true,
        scopeTitle = prefs.tr("站点视频"),
        catalog = catalog,
        hasMore = feed?.hasMore == true,
        loadingMore = feed?.loading == true,
        feedError = if (feed?.hasMore == false) feed.failures.values.firstOrNull() else null,
        onOpenDetail = { item -> open(item.optString("source"), item.optString("id"), item) },
        siteOf = { source -> manifests[source] },
        imagesOf = { source -> images[source] },
        muted = session.muted,
        onMuted = { session.muted = it },
        browseSaved = browseSaved,
    )
}
