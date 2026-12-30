package tv.stremioorigin.app.cloudstream

import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Embedded loopback HTTP/1.1 server speaking the Stremio addon protocol so Origin's C core
 * consumes enabled CloudStream (.cs3) extensions natively as a local device-only addon.
 */
class CsStremioServer(private val manager: CsPluginManager) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    private val cinemetaCache = ConcurrentHashMap<String, CinemetaMeta>()

    @Volatile
    var port: Int = 0
        private set

    private data class CinemetaMeta(val title: String, val year: Int?, val ts: Long)

    fun start(): Int {
        if (running.get()) return port
        return try {
            val ss = ServerSocket(0, 32, InetAddress.getLoopbackAddress())
            serverSocket = ss
            port = ss.localPort
            running.set(true)
            pool.execute { acceptLoop(ss) }
            CsStorage.log("Local Stremio bridge listening on http://127.0.0.1:$port/manifest.json")
            port
        } catch (t: Throwable) {
            CsStorage.log("Failed starting local bridge server: ${t.message}")
            0
        }
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null
        port = 0
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get() && !ss.isClosed) {
            try {
                val sock = ss.accept()
                sock.soTimeout = 30000
                pool.execute { handleSocket(sock) }
            } catch (_: Throwable) {
                if (!running.get()) break
            }
        }
    }

    private fun handleSocket(sock: Socket) {
        sock.use { s ->
            try {
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                val reqLine = reader.readLine() ?: return
                val parts = reqLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0].uppercase(Locale.US)
                val fullTarget = parts[1]
                while (true) {
                    val h = reader.readLine() ?: break
                    if (h.isEmpty()) break
                }

                val out = s.getOutputStream()
                if (method == "OPTIONS") {
                    sendResponse(out, 204, "text/plain", ByteArray(0))
                    return
                }
                val pathOnly = fullTarget.substringBefore("?")
                val body = route(pathOnly)
                val bytes = if (method == "HEAD") ByteArray(0) else body.second.toByteArray(Charsets.UTF_8)
                sendResponse(out, body.first, "application/json; charset=utf-8", bytes)
            } catch (t: Throwable) {
                try {
                    val err = JSONObject().put("error", t.message ?: "server error").toString()
                    sendResponse(s.getOutputStream(), 500, "application/json; charset=utf-8", err.toByteArray(Charsets.UTF_8))
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun sendResponse(out: OutputStream, status: Int, contentType: String, body: ByteArray) {
        val statusText = when (status) {
            200 -> "OK"
            204 -> "No Content"
            400 -> "Bad Request"
            404 -> "Not Found"
            else -> "Internal Server Error"
        }
        val headers = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(statusText).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.ISO_8859_1))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun route(rawPath: String): Pair<Int, String> {
        val path = rawPath.trimEnd('/')
        if (path == "/health") {
            val status = JSONObject()
                .put("ok", true)
                .put("port", port)
                .put("repos", manager.getRepos().size)
                .put("installed", manager.getInstalled().size)
                .put("enabled", manager.getInstalled().count { it.enabled })
                .put("providers", manager.getActiveProviders().size)
                .put("extractors", manager.getActiveExtractorCount())
            return 200 to status.toString()
        }
        if (path == "/manifest.json") {
            return 200 to buildManifest().toString()
        }
        if (path.startsWith("/catalog/") && path.endsWith(".json")) {
            val segs = path.removePrefix("/catalog/").removeSuffix(".json").split("/")
            if (segs.size < 2) return 400 to """{"metas":[]}"""
            val type = dec(segs[0])
            val id = dec(segs[1])
            val extra = if (segs.size >= 3) parseExtra(segs.subList(2, segs.size).joinToString("/")) else emptyMap()
            return 200 to runBlocking { handleCatalog(type, id, extra).toString() }
        }
        if (path.startsWith("/meta/") && path.endsWith(".json")) {
            val segs = path.removePrefix("/meta/").removeSuffix(".json").split("/")
            if (segs.size < 2) return 400 to """{"meta":null}"""
            val type = dec(segs[0])
            val id = dec(segs.subList(1, segs.size).joinToString("/"))
            return 200 to runBlocking { handleMeta(type, id).toString() }
        }
        if (path.startsWith("/stream/") && path.endsWith(".json")) {
            val segs = path.removePrefix("/stream/").removeSuffix(".json").split("/")
            if (segs.size < 2) return 400 to """{"streams":[]}"""
            val type = dec(segs[0])
            val id = dec(segs.subList(1, segs.size).joinToString("/"))
            return 200 to runBlocking { handleStream(type, id).toString() }
        }
        return 404 to """{"error":"not found"}"""
    }

    private fun buildManifest(): JSONObject {
        val providers = manager.getActiveProviders()
        val types = JSONArray().put("movie").put("series").put("anime")
        val resources = JSONArray()
            .put(JSONObject().put("name", "catalog").put("types", types))
            .put(JSONObject().put("name", "meta").put("types", types).put("idPrefixes", JSONArray().put("cs:")))
            .put(JSONObject().put("name", "stream").put("types", types).put("idPrefixes", JSONArray().put("tt").put("cs:")))

        val catalogs = JSONArray()
        if (providers.isNotEmpty()) {
            // Global search catalog across enabled CloudStream extensions
            catalogs.put(
                JSONObject()
                    .put("type", "movie")
                    .put("id", "cs_search")
                    .put("name", "CloudStream Search")
                    .put(
                        "extra",
                        JSONArray().put(JSONObject().put("name", "search").put("isRequired", true))
                    )
            )
            // First mainPage row from each provider (kept compact so Home stays snappy)
            for (api in providers.take(12)) {
                val pages = try {
                    api.mainPage
                } catch (_: Throwable) {
                    emptyList()
                }
                val first = pages.firstOrNull { it.data.isNotBlank() } ?: continue
                val catType = if (api.supportedTypes.any {
                        it == TvType.Movie || it == TvType.AnimeMovie || it == TvType.Documentary
                    }
                ) "movie" else "series"
                val label = if (first.name.isNotBlank()) "${api.name} · ${first.name}" else api.name
                catalogs.put(
                    JSONObject()
                        .put("type", catType)
                        .put("id", "cs_home_${enc(api.name)}")
                        .put("name", label)
                        .put(
                            "extra",
                            JSONArray()
                                .put(JSONObject().put("name", "skip").put("isRequired", false))
                        )
                )
            }
        }

        val desc = if (providers.isEmpty()) {
            "No CloudStream extensions active. Open Settings → Addons → CloudStream Extensions to add repositories."
        } else {
            "Local CloudStream bridge (${providers.size} active provider(s))."
        }
        return JSONObject()
            .put("id", "local.origin.cloudstream")
            .put("version", "1.0.0")
            .put("name", "CloudStream Extensions")
            .put("description", desc)
            .put("resources", resources)
            .put("types", types)
            .put("idPrefixes", JSONArray().put("tt").put("cs:"))
            .put("catalogs", catalogs)
    }

    private suspend fun handleCatalog(type: String, id: String, extra: Map<String, String>): JSONObject {
        val providers = manager.getActiveProviders()
        val metas = JSONArray()
        val query = extra["search"]?.trim().orEmpty()
        val skip = extra["skip"]?.toIntOrNull() ?: 0
        val page = (skip / 20) + 1

        if (id == "cs_search" && query.isNotEmpty()) {
            val found = coroutineScope {
                providers.map { api ->
                    async {
                        withTimeoutOrNull(9000L) {
                            try {
                                api.search(query)?.map { api to it } ?: emptyList()
                            } catch (_: Throwable) {
                                emptyList()
                            }
                        } ?: emptyList()
                    }
                }.awaitAll().flatten()
            }
            for ((api, item) in found.take(60)) {
                metas.put(searchToMeta(api, item))
            }
            return JSONObject().put("metas", metas)
        }

        if (id.startsWith("cs_home_")) {
            val targetName = dec(id.removePrefix("cs_home_"))
            val api = providers.firstOrNull { it.name.equals(targetName, ignoreCase = true) }
            if (api != null) {
                val mp = api.mainPage.firstOrNull { it.data.isNotBlank() }
                if (mp != null) {
                    val resp = withTimeoutOrNull(10000L) {
                        try {
                            api.getMainPage(page, MainPageRequest(mp.name, mp.data, mp.horizontalImages))
                        } catch (t: Throwable) {
                            CsStorage.log("getMainPage failed (${api.name}): ${t.message}")
                            null
                        }
                    }
                    val items = resp?.items?.flatMap { it.list }.orEmpty()
                    for (item in items.take(40)) {
                        metas.put(searchToMeta(api, item))
                    }
                }
            }
        }
        return JSONObject().put("metas", metas)
    }

    private suspend fun handleMeta(type: String, id: String): JSONObject {
        if (!id.startsWith("cs:")) return JSONObject().put("meta", JSONObject.NULL)
        val parsed = parseCsId(id) ?: return JSONObject().put("meta", JSONObject.NULL)
        val api = manager.getActiveProviders().firstOrNull { it.name.equals(parsed.first, ignoreCase = true) }
            ?: return JSONObject().put("meta", JSONObject.NULL)
        val load = withTimeoutOrNull(12000L) {
            try {
                api.load(parsed.second)
            } catch (t: Throwable) {
                CsStorage.log("load failed (${api.name}): ${t.message}")
                null
            }
        } ?: return JSONObject().put("meta", JSONObject.NULL)

        return JSONObject().put("meta", loadToMeta(api, id, type, load))
    }

    private suspend fun handleStream(type: String, id: String): JSONObject {
        val streams = JSONArray()
        val providers = manager.getActiveProviders()
        if (providers.isEmpty()) return JSONObject().put("streams", streams)

        // Direct CloudStream item ID: cs:<provider>:<encodedData>
        if (id.startsWith("cs:")) {
            val parsed = parseCsId(id) ?: return JSONObject().put("streams", streams)
            val api = providers.firstOrNull { it.name.equals(parsed.first, ignoreCase = true) }
                ?: return JSONObject().put("streams", streams)
            val dataUrl = resolveDirectData(api, parsed.second)
            if (dataUrl != null) {
                val results = fetchLinks(api, dataUrl)
                for (r in results) streams.put(r)
            }
            return JSONObject().put("streams", streams)
        }

        // Standard IMDb ID: tt1234567 or tt1234567:season:episode
        if (id.startsWith("tt")) {
            val parts = id.split(":")
            val imdbId = parts[0]
            val season = parts.getOrNull(1)?.toIntOrNull()
            val episode = parts.getOrNull(2)?.toIntOrNull()
            val isSeries = season != null && episode != null
            val meta = fetchCinemeta(if (isSeries) "series" else "movie", imdbId)
                ?: return JSONObject().put("streams", streams)

            CsStorage.log("Resolving ${meta.title} (${meta.year ?: "?"})" +
                if (isSeries) " S${season}E${episode}" else "")

            val matchingProviders = providers.filter { api ->
                val st = api.supportedTypes
                if (isSeries) {
                    st.any { it == TvType.TvSeries || it == TvType.Anime || it == TvType.Cartoon || it == TvType.AsianDrama || it == TvType.OVA }
                } else {
                    st.any { it == TvType.Movie || it == TvType.AnimeMovie || it == TvType.Documentary || it == TvType.Anime }
                }
            }.ifEmpty { providers }

            val collected = coroutineScope {
                matchingProviders.map { api ->
                    async {
                        withTimeoutOrNull(14000L) {
                            resolveProviderForImdb(api, meta.title, meta.year, season, episode)
                        } ?: emptyList()
                    }
                }.awaitAll().flatten()
            }
            for (obj in collected) streams.put(obj)
            CsStorage.log("Found ${collected.size} stream(s) for ${meta.title}")
        }
        return JSONObject().put("streams", streams)
    }

    private suspend fun resolveDirectData(api: MainAPI, rawData: String): String? {
        if (!rawData.startsWith("http://") && !rawData.startsWith("https://")) {
            return rawData
        }
        // Try load() first if this is a title page URL; fall back to passing it directly
        val loaded = withTimeoutOrNull(9000L) {
            try {
                api.load(rawData)
            } catch (_: Throwable) {
                null
            }
        }
        return when (loaded) {
            is MovieLoadResponse -> loaded.dataUrl
            is LiveStreamLoadResponse -> loaded.dataUrl
            is TvSeriesLoadResponse -> loaded.episodes.firstOrNull()?.data
            is AnimeLoadResponse -> loaded.episodes.values.flatten().firstOrNull()?.data
            else -> rawData
        }
    }

    private suspend fun resolveProviderForImdb(
        api: MainAPI,
        title: String,
        year: Int?,
        season: Int?,
        episode: Int?
    ): List<JSONObject> {
        return try {
            val results = api.search(title).orEmpty()
            if (results.isEmpty()) return emptyList()
            val best = results.maxByOrNull { scoreMatch(title, it.name) } ?: return emptyList()
            if (scoreMatch(title, best.name) < 0.55) return emptyList()

            val loaded = api.load(best.url) ?: return emptyList()
            if (year != null && loaded.year != null && kotlin.math.abs(loaded.year!! - year) > 2) {
                return emptyList()
            }
            val dataUrl = if (season != null && episode != null) {
                val eps: List<Episode> = when (loaded) {
                    is TvSeriesLoadResponse -> loaded.episodes
                    is AnimeLoadResponse -> loaded.episodes[DubStatus.Subbed]
                        ?: loaded.episodes[DubStatus.Dubbed]
                        ?: loaded.episodes.values.flatten()
                    else -> emptyList()
                }
                eps.firstOrNull { (it.season ?: 1) == season && it.episode == episode }?.data
                    ?: eps.firstOrNull { it.episode == episode }?.data
                    ?: return emptyList()
            } else {
                when (loaded) {
                    is MovieLoadResponse -> loaded.dataUrl
                    is LiveStreamLoadResponse -> loaded.dataUrl
                    is TvSeriesLoadResponse -> loaded.episodes.firstOrNull()?.data ?: return emptyList()
                    is AnimeLoadResponse -> loaded.episodes.values.flatten().firstOrNull()?.data ?: return emptyList()
                    else -> return emptyList()
                }
            }
            fetchLinks(api, dataUrl)
        } catch (t: Throwable) {
            CsStorage.log("Stream error (${api.name}): ${t.message}")
            emptyList()
        }
    }

    private suspend fun fetchLinks(api: MainAPI, dataUrl: String): List<JSONObject> {
        val links = CopyOnWriteArrayList<ExtractorLink>()
        val subs = CopyOnWriteArrayList<SubtitleFile>()
        try {
            api.loadLinks(
                data = dataUrl,
                isCasting = false,
                subtitleCallback = { sub -> subs.add(sub) },
                callback = { link -> links.add(link) }
            )
        } catch (t: Throwable) {
            CsStorage.log("loadLinks error (${api.name}): ${t.message}")
        }

        val subsJson = JSONArray()
        subs.forEachIndexed { idx, sub ->
            if (sub.url.startsWith("http")) {
                subsJson.put(
                    JSONObject()
                        .put("id", "cs-sub-$idx")
                        .put("url", sub.url)
                        .put("lang", sub.lang.ifBlank { "und" })
                )
            }
        }

        return links
            .filter { it.url.startsWith("http://") || it.url.startsWith("https://") }
            .filter { it.type != ExtractorLinkType.TORRENT }
            .sortedByDescending { it.quality }
            .map { link ->
                val qLabel = qualityLabel(link.quality)
                val kindLabel = when (link.type) {
                    ExtractorLinkType.M3U8 -> "HLS"
                    ExtractorLinkType.DASH -> "DASH"
                    else -> "HTTP"
                }
                val name = buildString {
                    append(api.name)
                    if (qLabel.isNotEmpty()) append("\n").append(qLabel)
                }
                val title = buildString {
                    append(link.name.ifBlank { link.source.ifBlank { api.name } })
                    append(" · ").append(kindLabel)
                    if (qLabel.isNotEmpty()) append(" · ").append(qLabel)
                }
                val obj = JSONObject()
                    .put("name", name)
                    .put("title", title)
                    .put("url", link.url)

                if (subsJson.length() > 0) {
                    obj.put("subtitles", subsJson)
                }

                val reqHeaders = JSONObject()
                if (link.referer.isNotBlank()) {
                    reqHeaders.put("Referer", link.referer)
                }
                for ((k, v) in link.headers) {
                    if (k.isNotBlank() && v.isNotBlank()) reqHeaders.put(k, v)
                }
                if (reqHeaders.length() > 0) {
                    obj.put(
                        "behaviorHints",
                        JSONObject()
                            .put("notWebReady", true)
                            .put("proxyHeaders", JSONObject().put("request", reqHeaders))
                    )
                }
                obj
            }
    }

    private fun searchToMeta(api: MainAPI, item: SearchResponse): JSONObject {
        val stType = when (item.type) {
            TvType.TvSeries, TvType.Anime, TvType.Cartoon, TvType.AsianDrama, TvType.OVA -> "series"
            else -> "movie"
        }
        return JSONObject()
            .put("id", "cs:${enc(api.name)}:${enc(item.url)}")
            .put("type", stType)
            .put("name", item.name)
            .put("poster", item.posterUrl ?: JSONObject.NULL)
    }

    private fun loadToMeta(api: MainAPI, id: String, type: String, load: LoadResponse): JSONObject {
        val m = JSONObject()
            .put("id", id)
            .put("type", type)
            .put("name", load.name)
            .put("poster", load.posterUrl ?: JSONObject.NULL)
            .put("background", load.backgroundPosterUrl ?: load.posterUrl ?: JSONObject.NULL)
            .put("description", load.plot ?: "")
        load.year?.let { m.put("releaseInfo", it.toString()) }
        load.duration?.let { m.put("runtime", "$it min") }
        load.tags?.let { tags ->
            val g = JSONArray()
            tags.forEach { g.put(it) }
            m.put("genres", g)
        }
        val videos = JSONArray()
        when (load) {
            is TvSeriesLoadResponse -> {
                load.episodes.forEachIndexed { idx, ep ->
                    videos.put(
                        JSONObject()
                            .put("id", "cs:${enc(api.name)}:${enc(ep.data)}")
                            .put("title", ep.name ?: "Episode ${ep.episode ?: (idx + 1)}")
                            .put("season", ep.season ?: 1)
                            .put("episode", ep.episode ?: (idx + 1))
                            .put("thumbnail", ep.posterUrl ?: load.posterUrl ?: JSONObject.NULL)
                            .put("overview", ep.description ?: "")
                    )
                }
            }
            is AnimeLoadResponse -> {
                val list = load.episodes[DubStatus.Subbed]
                    ?: load.episodes[DubStatus.Dubbed]
                    ?: load.episodes.values.flatten()
                list.forEachIndexed { idx, ep ->
                    videos.put(
                        JSONObject()
                            .put("id", "cs:${enc(api.name)}:${enc(ep.data)}")
                            .put("title", ep.name ?: "Episode ${ep.episode ?: (idx + 1)}")
                            .put("season", ep.season ?: 1)
                            .put("episode", ep.episode ?: (idx + 1))
                            .put("thumbnail", ep.posterUrl ?: load.posterUrl ?: JSONObject.NULL)
                            .put("overview", ep.description ?: "")
                    )
                }
            }
            else -> {}
        }
        if (videos.length() > 0) m.put("videos", videos)
        return m
    }

    private fun fetchCinemeta(type: String, imdbId: String): CinemetaMeta? {
        val key = "$type:$imdbId"
        val now = System.currentTimeMillis()
        cinemetaCache[key]?.let { if (now - it.ts < 6 * 3600_000L) return it }
        return try {
            val url = "https://v3-cinemeta.strem.io/meta/$type/$imdbId.json"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", "OriginCloudStream/1.0")
            }
            try {
                if (conn.responseCode !in 200..299) return null
                val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val meta = JSONObject(text).optJSONObject("meta") ?: return null
                val name = meta.optString("name").trim()
                if (name.isEmpty()) return null
                val yearStr = meta.optString("year").ifBlank { meta.optString("releaseInfo") }
                val year = Regex("""\b(19|20)\d{2}\b""").find(yearStr)?.value?.toIntOrNull()
                val res = CinemetaMeta(name, year, now)
                cinemetaCache[key] = res
                res
            } finally {
                conn.disconnect()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun scoreMatch(query: String, candidate: String): Double {
        val a = normalize(query)
        val b = normalize(candidate)
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        if (b.startsWith(a) || a.startsWith(b)) return 0.88
        val ta = a.split(" ").filter { it.isNotEmpty() }.toSet()
        val tb = b.split(" ").filter { it.isNotEmpty() }.toSet()
        if (ta.isEmpty() || tb.isEmpty()) return 0.0
        val overlap = ta.intersect(tb).size.toDouble()
        return overlap / maxOf(ta.size, tb.size)
    }

    private fun normalize(s: String): String =
        s.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9 ]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun qualityLabel(q: Int): String = when {
        q >= Qualities.P2160.value -> "4K"
        q >= Qualities.P1440.value -> "1440p"
        q >= Qualities.P1080.value -> "1080p"
        q >= Qualities.P720.value -> "720p"
        q >= Qualities.P480.value -> "480p"
        q >= Qualities.P360.value -> "360p"
        else -> ""
    }

    private fun parseExtra(raw: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        for (pair in raw.split("&")) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                out[dec(pair.substring(0, eq))] = dec(pair.substring(eq + 1))
            }
        }
        return out
    }

    private fun parseCsId(id: String): Pair<String, String>? {
        val rest = id.removePrefix("cs:")
        val sep = rest.indexOf(':')
        if (sep <= 0) return null
        return dec(rest.substring(0, sep)) to dec(rest.substring(sep + 1))
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    private fun dec(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (_: Throwable) {
        s
    }
}
