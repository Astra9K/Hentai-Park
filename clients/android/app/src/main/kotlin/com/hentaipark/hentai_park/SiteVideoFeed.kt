package com.hentaipark.hentai_park

import android.content.Context
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

/** Video sites that can feed the mixed stream. Live rooms have no end and no timeline. */
internal fun JSONObject.canFlow(): Boolean =
    optString("type") == "video" && optString("category") != "live" &&
        !optBoolean("unavailable") && !optBoolean("metadata") && !optBoolean("rankingOnly") &&
        !optBoolean("reverseOnly") && optBoolean("enabled", true) &&
        (optBoolean("feed") && optBoolean("nativeVideo") || optBoolean("subscription"))

/**
 * One endless stream built from many sites. Every site keeps its own page, cursor and
 * failure, so a slow, broken or login-only site never holds back the others.
 */
internal class SiteVideoFeed(
    context: Context,
    private val prefs: ReaderPreferences,
    sites: List<JSONObject>,
    private val scope: CoroutineScope,
) {
    private class Lane(val site: JSONObject, val arguments: String?) {
        val key: String = site.getString("key")
        val buffer = ArrayDeque<MovieClip>()
        val visited = mutableSetOf<String>()
        var targets: ArrayDeque<Channel>? = null
        var page = 0
        var offset = 0
        var cursor: String? = null
        var more = true
        var busy = false
        var empty = 0
    }
    private class Channel(val target: Any, var cursor: String? = null)

    private val context = context.applicationContext
    private val reader = ManualSiteReader()
    private val lanes = ArrayDeque(sites.shuffled().map { Lane(it, it.entryArguments(prefs.homePreferLatest)) })
    private val seen = mutableSetOf<Pair<String, String>>()
    private var wanted = 0
    private var running = 0
    private var job = SupervisorJob(scope.coroutineContext[Job])

    val clips = mutableStateListOf<MovieClip>()
    val failures = mutableStateMapOf<String, String>()
    var loading by mutableStateOf(false)
        private set
    var hasMore by mutableStateOf(lanes.isNotEmpty())
        private set
    var focus by mutableIntStateOf(0)

    /** Keep enough clips queued after [index]. */
    fun fill(index: Int) {
        wanted = maxOf(wanted, index + AHEAD)
        pump()
    }

    /** Give sites that failed or returned nothing another chance. */
    fun retry() {
        failures.clear()
        for (lane in lanes) if (!lane.busy && lane.buffer.isEmpty()) {
            lane.empty = 0
            lane.more = true
        }
        wanted = maxOf(wanted, clips.size + AHEAD)
        pump()
    }

    fun close() = job.cancel()

    private fun pump() {
        if (!job.isActive) return
        // Hand out one clip per site in turn. Only repeat a site when nothing else is ready.
        while (clips.size < wanted) {
            val last = clips.lastOrNull()?.source
            val ready = lanes.filter { it.buffer.isNotEmpty() }
            val lane = ready.firstOrNull { it.key != last } ?: ready.firstOrNull() ?: break
            if (lane.key == last && running > 0 && clips.size > wanted - AHEAD + 2) break
            clips += lane.buffer.removeFirst()
            lanes.remove(lane)
            lanes.addLast(lane)
        }
        if (clips.size < wanted) for (lane in lanes) {
            if (running >= PARALLEL) break
            if (!lane.busy && lane.more && lane.buffer.isEmpty()) start(lane)
        }
        loading = running > 0
        hasMore = running > 0 || lanes.any { it.more || it.buffer.isNotEmpty() }
    }

    private fun start(lane: Lane) {
        lane.busy = true
        running++
        scope.launch(job + Dispatchers.Main.immediate) {
            try {
                val fresh = withContext(Dispatchers.Default) { read(lane) }.filter { seen.add(it.identity) }
                lane.empty = if (fresh.isEmpty()) lane.empty + 1 else 0
                if (lane.empty >= 3) lane.more = false
                lane.buffer += fresh
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lane.more = false
                failures[lane.key] = sourceMessage(e)
            } finally {
                lane.busy = false
                running--
            }
            // A site that just answered waits behind the ones that have not been asked yet.
            if (lane.buffer.isEmpty() && lanes.remove(lane)) lanes.addLast(lane)
            pump()
        }
    }

    private suspend fun read(lane: Lane): List<MovieClip> {
        val rows = if (lane.arguments != null && lane.site.optBoolean("nativeVideo")) readFeed(lane) else readChannel(lane)
        return prefs.contentFilter().use { filter ->
            rows.filter { filter.matchItem(lane.key, it) == null }.flatMap { clipsOf(lane, it) }
        }
    }

    private suspend fun readFeed(lane: Lane): List<JSONObject> {
        val args = JSONArray(lane.arguments)
        args.getJSONObject(1).put("page", lane.page + 1).put("offset", lane.offset).put("cursor", lane.cursor)
        val body = JSONObject(reader.homePage(context, lane.key, args.toString(), interactive = false))
        val rows = body.optJSONArray("sections").objects().flatMap { it.optJSONArray("items").objects() } +
            body.optJSONArray("items").objects()
        lane.page++
        lane.offset += rows.size
        lane.cursor = body.token()
        lane.more = body.optBoolean("hasNext") && lane.cursor.let { it == null || lane.visited.add(it) }
        return rows
    }

    // Sites such as Telegram have no home feed. Take turns through the joined channels.
    private suspend fun readChannel(lane: Lane): List<JSONObject> {
        val channels = lane.targets ?: run {
            val params = JSONArray().put(JSONObject().put("mode", "page")).toString()
            val page = JSONObject(reader.read(context, false) { service, request ->
                service.browse(lane.key, BrowseMethod.SUBSCRIPTION_TARGETS, params, request)
            })
            ArrayDeque(page.optJSONArray("targets").objects().mapNotNull { row ->
                row.optString("id").takeIf(String::isNotBlank)?.let { Channel(it) }
            }.shuffled()).also { lane.targets = it }
        }
        val channel = channels.removeFirstOrNull()
        if (channel == null) {
            lane.more = false
            return emptyList()
        }
        val args = JSONArray().put(channel.target)
            .put(JSONObject().put("cursor", channel.cursor ?: JSONObject.NULL)).toString()
        try {
            val body = JSONObject(reader.read(context, false) { service, request ->
                service.browse(lane.key, BrowseMethod.SUBSCRIPTION_POSTS, args, request)
            })
            val next = body.token()
            if (body.optBoolean("hasNext") && next != null && lane.visited.add("${channel.target}\n$next")) {
                channel.cursor = next
                channels.addLast(channel)
            }
            return body.optJSONArray("items").objects()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // One locked channel should not end the site while others remain.
            if (channels.isEmpty()) throw e
            return emptyList()
        } finally {
            lane.more = channels.isNotEmpty()
        }
    }

    private fun clipsOf(lane: Lane, row: JSONObject): List<MovieClip> {
        val id = row.optString("id")
        if (row.isNull("id") || id.isBlank()) return emptyList()
        val item = JSONObject(row.toString()).put("source", lane.key)
        if (row.optJSONArray("media") != null || row.optString("presentation") == "post") {
            return postClips(listOf(item)).map { it.copy(source = lane.key) }
        }
        val kind = row.optString("mediaKind").takeUnless { row.isNull("mediaKind") }.orEmpty()
        if (kind.isNotEmpty() && kind != "video") return emptyList()
        val category = lane.site.optString("category")
        item.put("mediaKind", "video").put("contentDomain", category)
        val episode = row.optString("singleChapterId").takeUnless { row.isNull("singleChapterId") }.orEmpty()
        return listOf(MovieClip(id, episode.ifBlank { "_" }, row.optString("title"), item, source = lane.key,
            resolve = episode.isBlank() && category != "shortvideo"))
    }

    private fun JSONObject.token() = optString("cursor").takeUnless { isNull("cursor") || it.isBlank() }

    private companion object {
        const val AHEAD = 10
        // Leave plugin runtimes free for playback and detail reads.
        const val PARALLEL = 4
    }
}

/** Ordinary sites only reveal the playable episode in their detail page. */
internal suspend fun resolveClip(context: Context, clip: MovieClip): MovieClip {
    val source = clip.source
    if (!clip.resolve || source == null) return clip
    val detail = JSONObject(ManualSiteReader().read(context, false) { service, request ->
        service.browse(source, BrowseMethod.DETAIL, JSONArray().put(clip.work).toString(), request)
    })
    val episode = detail.optJSONArray("chapters").objects().firstOrNull()?.optString("id").orEmpty()
        .ifBlank { detail.optString("singleChapterId").takeUnless { detail.isNull("singleChapterId") }.orEmpty() }
    return clip.copy(episode = episode.ifBlank { "_" }, resolve = false)
}

/** Saved favorites and history play through the same player as the live stream. */
internal suspend fun savedClips(store: ProgressStore, rows: List<LibraryWork>): List<MovieClip> = withContext(Dispatchers.IO) {
    rows.map { row ->
        val item = (store.storedWork(row.source, row.workId)?.let(::JSONObject) ?: JSONObject())
            .put("id", row.workId).put("title", row.title).put("source", row.source).put("mediaKind", "video")
        if (row.contentDomain != null) item.put("contentDomain", row.contentDomain)
        val episode = row.historyChapter?.takeIf(String::isNotBlank)
        MovieClip(row.workId, episode ?: "_", row.title, item, source = row.source, resolve = episode == null)
    }
}
