package com.hentaipark.hentai_park

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

internal fun supportsSiteDownload(site: JSONObject): Boolean {
    val caps = site.getJSONObject("capabilities")
    if (site.optString("category") == "live" || !caps.optBoolean("detail")) return false
    return when (site.optString("type")) {
        "video" -> caps.optBoolean("videos")
        "comic" -> caps.optBoolean("chapter")
        "novel" -> caps.optBoolean("textChapter")
        "voice", "article", "mixed" -> true
        else -> false
    }
}

private const val SITE_WARNING = "将逐页扫描全部栏目和分类，把可访问的作品加入队列。视频使用首选线路。可能消耗大量流量和存储空间，请保持页面打开。停止扫描不会取消已加入的任务。"

@Composable
internal fun SiteDownloadDialog(store: ProgressStore, prefs: ReaderPreferences, source: String,
    site: JSONObject, feeds: List<JSONObject>, blocked: (JSONObject) -> Boolean, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentBlock by rememberUpdatedState(blocked)
    val scan = remember(source) { SiteScan(context, store, prefs, source, site) { currentBlock(it) } }
    var job by remember { mutableStateOf<Job?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    val running = job != null && result == null
    AlertDialog(onDismissRequest = { if (!running) close() },
        title = { Text(prefs.tr("整站下载") + " · " + site.optString("name", source)) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (job == null) Text(prefs.tr(SITE_WARNING)) else {
                if (running) LinearProgressIndicator(Modifier.fillMaxWidth())
                result?.let { Text(prefs.tr(it)) }
                Text(prefs.tr("扫描页数") + "  " + scan.pages)
                Text(prefs.tr("入队作品") + "  " + scan.queued)
                Text(prefs.tr("跳过作品") + "  " + scan.skipped)
                Text(prefs.tr("扫描错误") + "  " + scan.errors)
            }
        } },
        confirmButton = {
            if (job == null) TextButton(onClick = {
                job = scope.launch {
                    try { scan.run(feeds); ensureActive(); result = "扫描结束" }
                    catch (e: CancellationException) { result = "已取消"; throw e }
                    catch (_: Exception) { result = "加载失败" }
                }
            }) { Text(prefs.tr("开始下载")) }
            else if (!running) TextButton(onClick = close) { Text(prefs.tr("关闭")) }
        },
        dismissButton = {
            if (result == null) TextButton(onClick = { if (running) job?.cancel() else close() }) {
                Text(prefs.tr(if (running) "停止" else "取消"))
            }
        })
}

private class SiteScan(val context: Context, val store: ProgressStore, val prefs: ReaderPreferences,
    val source: String, val site: JSONObject, val blocked: (JSONObject) -> Boolean) {
    var pages by mutableIntStateOf(0)
    var queued by mutableIntStateOf(0)
    var skipped by mutableIntStateOf(0)
    var errors by mutableIntStateOf(0)
    private val seen = HashSet<String>()
    private val reader = ManualSiteReader()
    private val directory = downloadDirectory(context, prefs.downloadDirectory)

    private suspend fun attempt(block: suspend () -> Unit) {
        try { block() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { currentCoroutineContext().ensureActive(); errors++ }
    }

    suspend fun run(feeds: List<JSONObject>) {
        for (feed in feeds.distinctBy { it.optString("key") }) attempt {
            val key = feed.getString("key")
            val fields = siteDirectory(feed, feed.optJSONArray("options").objects())?.fields.orEmpty()
            attempt { scanPages(key, JSONObject()) }
            if (fields.isNotEmpty()) categories(key, fields, 0, JSONObject())
        }
    }

    private suspend fun categories(feed: String, fields: List<JSONObject>, index: Int, values: JSONObject) {
        if (index == fields.size) { scanPages(feed, values); return }
        val field = fields[index]
        val key = field.getString("key")
        val choices = if (field.optBoolean("dynamic")) {
            delay(400)
            val parents = directoryValues(values, field.optJSONArray("dependsOn").strings().toSet())
            readFilterChoices(context, reader, source, feed, "", false, key, parents, interactive = false)
        } else field.optJSONArray("values").objects()
        for (row in choices.distinctBy { it.opt("value") }) attempt {
            val value = row.get("value")
            val next = JSONObject(values.toString()).put(key,
                if (field.optString("type") == "multi") JSONArray().put(value) else value)
            categories(feed, fields, index + 1, next)
        }
    }

    private suspend fun read(method: BrowseMethod, args: JSONArray): JSONObject {
        delay(400)
        return JSONObject(reader.read(context, false) { s, r -> s.browse(source, method, args.toString(), r) })
    }

    private suspend fun scanPages(feed: String, values: JSONObject) {
        var cursor: String? = null
        val cursors = HashSet<String>()
        var number = 1
        val recent = ArrayDeque<List<String>>()
        var stale = 0
        while (true) {
            val opts = JSONObject().put("page", number).put("cursor", cursor).put("options", values).put("common", JSONObject())
            val page = read(BrowseMethod.FEED, JSONArray().put(feed).put(opts))
            pages++
            val rows = page.optJSONArray("items").objects() +
                page.optJSONArray("sections").objects().flatMap { it.optJSONArray("items").objects() }
            for (row in rows) {
                currentCoroutineContext().ensureActive()
                val id = row.optString("id")
                if (id.isBlank() || row.optString("kind", "work") != "work" || !seen.add(id)) continue
                attempt { if (enqueue(id, row)) queued++ else skipped++ }
            }
            val total = page.optInt("totalPages")
            if (!page.optBoolean("hasNext") || (total > 0 && number >= total)) break
            cursor = if (page.isNull("cursor")) null else page.optString("cursor").ifBlank { null }
            if (cursor != null) check(cursors.add(cursor))
            val ids = rows.map { it.optString("id") }.sorted()
            stale = if (ids in recent) stale + 1 else 0
            check(stale < 3)
            if (recent.size == 8) recent.removeFirst()
            recent.addLast(ids)
            number++
        }
    }

    private suspend fun enqueue(id: String, preview: JSONObject): Boolean {
        if (preview.onlyPreviews() || blocked(preview)) return false
        val existing = withContext(Dispatchers.IO) { store.detailDownloadTask(source, id) }
        if (existing != null && !existing.completed) return false
        val detail = read(BrowseMethod.DETAIL, JSONArray().put(id).put(preview))
        require(detail.optString("id", id) == id)
        if (detail.onlyPreviews() || blocked(detail)) return false
        val title = detail.getString("title")
        val media = site.getString("type")
        val rows = detail.optJSONArray("chapters").objects()
        val single = if (rows.isEmpty()) detail.optString("singleChapterId").ifBlank { "_" } else null
        if (rows.isEmpty() && !detail.isNull("chapters") && media in setOf("comic", "novel")) return false
        val book = DownloadBook(source, id, title, media, site.optString("category"),
            detail.optString("cover").ifBlank { preview.optString("cover") }.ifBlank { null }, single)
        val bundle = media in setOf("voice", "article", "mixed")
        if (bundle && existing != null) return false
        val known = if (existing == null) emptySet() else withContext(Dispatchers.IO) {
            store.downloadChapters(source, id).map { it.id }.toSet()
        }
        val chapters = (if (single != null) listOf(OfflineChapter(single, title)) else rows.map {
            OfflineChapter(it.getString("id"), it.optString("title").ifBlank { title })
        }).distinctBy { it.id }.filterNot { it.id in known }
        if (chapters.isEmpty()) return false
        var lines: VideoLines? = null
        try {
            val index = if (media == "video") {
                delay(400)
                sourceCall(context) { s, r ->
                    val choices = s.videoLines(source, id, chapters.first().id, r).also { lines = it }.options()
                    check(choices.isNotEmpty())
                    choices.indexOfFirst { it.preferred }.coerceAtLeast(0).toUInt()
                }
            } else null
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) {
                    if (bundle) store.enqueueAttachmentBundle(book, null,
                        (detail.optJSONObject("downloadScope") ?: preview.optJSONObject("downloadScope"))?.toString(), directory)
                    else store.enqueueDownload(book, chapters, directory, lines, index)
                }
                DownloadChanges.notifyQueued()
            }
            return true
        } finally { lines?.close() }
    }
}
