package tv.stremioorigin.app.cloudstream

import android.content.Context
import android.content.res.AssetManager
import android.content.res.Resources
import android.system.Os
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.extractorApis
import dalvik.system.PathClassLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

class CsPluginManager(private val appContext: Context) {

    private class LoadedEntry(
        val internalName: String,
        val filePath: String,
        val instance: BasePlugin,
        val classLoader: PathClassLoader,
        val providers: List<MainAPI>,
        val extractors: List<ExtractorApi>
    )

    private val loadedEntries = ConcurrentHashMap<String, LoadedEntry>() // keyed by internalName
    private val loadErrors = ConcurrentHashMap<String, String>()
    private val remoteCache = ConcurrentHashMap<String, List<CsRemotePlugin>>() // keyed by repoUrl

    @Volatile
    private var repos: MutableList<CsRepo> = mutableListOf()

    @Volatile
    private var installed: MutableList<CsInstalledPlugin> = mutableListOf()

    @Volatile
    var onChanged: (() -> Unit)? = null

    private val lock = Any()

    init {
        CloudStreamApp.init(appContext)
        repos = CsStorage.loadRepos(appContext)
        installed = CsStorage.loadInstalled(appContext)
    }

    fun getRepos(): List<CsRepo> = synchronized(lock) { repos.toList() }

    fun getInstalled(): List<CsInstalledPlugin> = synchronized(lock) { installed.toList() }

    fun getAllRemotePlugins(): List<CsRemotePlugin> =
        remoteCache.values.flatten().sortedBy { it.name.lowercase() }

    fun getLoadedInfos(): Map<String, CsLoadedInfo> {
        val out = mutableMapOf<String, CsLoadedInfo>()
        for (p in getInstalled()) {
            val e = loadedEntries[p.internalName]
            if (e != null) {
                out[p.internalName] = CsLoadedInfo(
                    internalName = p.internalName,
                    loaded = true,
                    providerNames = e.providers.map { it.name },
                    extractorCount = e.extractors.size,
                    error = ""
                )
            } else {
                out[p.internalName] = CsLoadedInfo(
                    internalName = p.internalName,
                    loaded = false,
                    providerNames = emptyList(),
                    extractorCount = 0,
                    error = loadErrors[p.internalName] ?: ""
                )
            }
        }
        return out
    }

    fun getActiveProviders(): List<MainAPI> =
        loadedEntries.values.flatMap { it.providers }

    fun getActiveExtractorCount(): Int =
        loadedEntries.values.sumOf { it.extractors.size }

    fun normalizeRepoUrl(raw: String): String {
        val t = raw.trim()
        return when {
            t.startsWith("cloudstreamrepo://", ignoreCase = true) -> {
                val rest = t.substring("cloudstreamrepo://".length)
                if (rest.startsWith("http://") || rest.startsWith("https://")) rest else "https://$rest"
            }
            t.startsWith("https://cs.repo/?", ignoreCase = true) -> {
                val rest = t.substring("https://cs.repo/?".length)
                if (rest.startsWith("http://") || rest.startsWith("https://")) rest else "https://$rest"
            }
            t.startsWith("http://") || t.startsWith("https://") -> t
            t.isNotEmpty() -> "https://$t"
            else -> ""
        }
    }

    suspend fun addRepo(rawUrl: String): Result<CsRepo> = withContext(Dispatchers.IO) {
        val url = normalizeRepoUrl(rawUrl)
        if (url.isEmpty()) return@withContext Result.failure(IllegalArgumentException("Enter a repository URL"))
        synchronized(lock) {
            if (repos.none { it.url == url }) {
                repos.add(CsRepo(url = url))
                CsStorage.saveRepos(appContext, repos)
            }
        }
        val res = refreshRepo(url)
        res
    }

    fun removeRepo(url: String) {
        synchronized(lock) {
            repos.removeAll { it.url == url }
            CsStorage.saveRepos(appContext, repos)
        }
        remoteCache.remove(url)
        CsStorage.log("Removed repo: $url")
        notifyChanged()
    }

    suspend fun refreshAllRepos() = withContext(Dispatchers.IO) {
        val list = getRepos()
        for (r in list) {
            refreshRepo(r.url)
        }
    }

    suspend fun refreshRepo(url: String): Result<CsRepo> = withContext(Dispatchers.IO) {
        try {
            val text = httpGetText(url)
            val obj = JSONObject(text)
            val repoName = obj.optString("name").ifBlank { url.substringAfterLast("/").ifBlank { url } }
            val repoDesc = obj.optString("description")
            val iconUrl = obj.optString("iconUrl")
            val listsArr = obj.optJSONArray("pluginLists") ?: JSONArray()
            val plugins = mutableListOf<CsRemotePlugin>()
            val visited = mutableSetOf<String>()
            for (i in 0 until listsArr.length()) {
                val listUrl = listsArr.optString(i).trim()
                if (listUrl.isEmpty() || !visited.add(listUrl)) continue
                try {
                    fetchPluginList(listUrl, url, repoName, plugins, visited, 0)
                } catch (t: Throwable) {
                    CsStorage.log("Repo list failed ($listUrl): ${t.message}")
                }
            }
            val deduped = plugins.distinctBy { it.internalName.ifBlank { it.url } }
            remoteCache[url] = deduped
            val updated = CsRepo(
                url = url,
                name = repoName,
                description = repoDesc,
                iconUrl = iconUrl,
                pluginCount = deduped.size,
                lastError = ""
            )
            synchronized(lock) {
                val idx = repos.indexOfFirst { it.url == url }
                if (idx >= 0) repos[idx] = updated else repos.add(updated)
                CsStorage.saveRepos(appContext, repos)
            }
            CsStorage.log("Repo refreshed: $repoName (${deduped.size} extensions)")
            notifyChanged()
            Result.success(updated)
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            synchronized(lock) {
                val idx = repos.indexOfFirst { it.url == url }
                if (idx >= 0) {
                    repos[idx] = repos[idx].copy(lastError = msg)
                    CsStorage.saveRepos(appContext, repos)
                }
            }
            CsStorage.log("Repo error ($url): $msg")
            Result.failure(t)
        }
    }

    private fun fetchPluginList(
        listUrl: String,
        repoUrl: String,
        repoName: String,
        out: MutableList<CsRemotePlugin>,
        visited: MutableSet<String>,
        depth: Int
    ) {
        if (depth > 3) return
        val raw = httpGetText(listUrl).trim()
        if (raw.startsWith("[")) {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val cs3Url = o.optString("url").trim()
                if (cs3Url.isEmpty()) continue
                val internal = o.optString("internalName").ifBlank { o.optString("name") }.trim()
                if (internal.isEmpty()) continue
                val authors = mutableListOf<String>()
                o.optJSONArray("authors")?.let { a ->
                    for (j in 0 until a.length()) authors.add(a.optString(j))
                }
                val tvTypes = mutableListOf<String>()
                o.optJSONArray("tvTypes")?.let { t ->
                    for (j in 0 until t.length()) tvTypes.add(t.optString(j))
                }
                out.add(
                    CsRemotePlugin(
                        repoUrl = repoUrl,
                        repoName = repoName,
                        internalName = internal,
                        name = o.optString("name", internal),
                        url = cs3Url,
                        version = o.optInt("version", 1),
                        apiVersion = o.optInt("apiVersion", 1),
                        status = o.optInt("status", 1),
                        authors = authors,
                        description = o.optString("description"),
                        tvTypes = tvTypes,
                        language = o.optString("language"),
                        iconUrl = o.optString("iconUrl"),
                        fileSize = o.optLong("fileSize", 0L),
                        fileHash = o.optString("fileHash")
                    )
                )
            }
        } else if (raw.startsWith("{")) {
            val obj = JSONObject(raw)
            val nested = obj.optJSONArray("pluginLists") ?: return
            for (i in 0 until nested.length()) {
                val u = nested.optString(i).trim()
                if (u.isNotEmpty() && visited.add(u)) {
                    fetchPluginList(u, repoUrl, repoName, out, visited, depth + 1)
                }
            }
        }
    }

    suspend fun installOrUpdate(remote: CsRemotePlugin): Result<CsInstalledPlugin> = withContext(Dispatchers.IO) {
        try {
            val safeName = remote.internalName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val dir = CsStorage.extensionsDir(appContext)
            val tmpFile = File(dir, "$safeName.cs3.tmp")
            val finalFile = File(dir, "$safeName.cs3")

            CsStorage.log("Downloading ${remote.name} v${remote.version}…")
            httpDownload(remote.url, tmpFile)

            if (remote.fileHash.startsWith("sha256-")) {
                val actual = sha256Hex(tmpFile)
                val expected = remote.fileHash.removePrefix("sha256-").lowercase()
                if (actual != expected) {
                    tmpFile.delete()
                    return@withContext Result.failure(SecurityException("SHA-256 mismatch for ${remote.name}"))
                }
            }

            // Unload existing instance before replacing the file
            unloadPlugin(remote.internalName)

            if (finalFile.exists()) {
                finalFile.setWritable(true)
                finalFile.delete()
            }
            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.copyTo(finalFile, overwrite = true)
                tmpFile.delete()
            }

            // Android 14+ requires dynamic DEX archives to be read-only
            makeReadOnly(finalFile)

            val record = CsInstalledPlugin(
                internalName = remote.internalName,
                name = remote.name,
                repoUrl = remote.repoUrl,
                downloadUrl = remote.url,
                filePath = finalFile.absolutePath,
                version = remote.version,
                enabled = true,
                language = remote.language,
                tvTypes = remote.tvTypes,
                description = remote.description,
                fileHash = remote.fileHash
            )

            synchronized(lock) {
                installed.removeAll { it.internalName == record.internalName }
                installed.add(record)
                CsStorage.saveInstalled(appContext, installed)
            }

            val loaded = loadPluginFile(record)
            notifyChanged()
            if (loaded) Result.success(record)
            else Result.failure(IllegalStateException(loadErrors[record.internalName] ?: "Failed to load plugin"))
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            loadErrors[remote.internalName] = msg
            CsStorage.log("Install failed (${remote.name}): $msg")
            Result.failure(t)
        }
    }

    fun setPluginEnabled(internalName: String, enabled: Boolean): Boolean {
        val target = synchronized(lock) {
            val idx = installed.indexOfFirst { it.internalName == internalName }
            if (idx < 0) return false
            val updated = installed[idx].copy(enabled = enabled)
            installed[idx] = updated
            CsStorage.saveInstalled(appContext, installed)
            updated
        }
        val ok = if (enabled) {
            loadPluginFile(target)
        } else {
            unloadPlugin(internalName)
            true
        }
        notifyChanged()
        return ok
    }

    fun uninstallPlugin(internalName: String) {
        unloadPlugin(internalName)
        loadErrors.remove(internalName)
        val removed = synchronized(lock) {
            val item = installed.firstOrNull { it.internalName == internalName }
            installed.removeAll { it.internalName == internalName }
            CsStorage.saveInstalled(appContext, installed)
            item
        }
        removed?.let {
            val f = File(it.filePath)
            if (f.exists()) {
                f.setWritable(true)
                f.delete()
            }
        }
        CsStorage.log("Uninstalled $internalName")
        notifyChanged()
    }

    fun loadAllEnabled() {
        val list = getInstalled().filter { it.enabled }
        var ok = 0
        for (p in list) {
            if (loadPluginFile(p)) ok++
        }
        CsStorage.log("Loaded $ok/${list.size} extensions (${getActiveProviders().size} providers)")
        notifyChanged()
    }

    fun reloadAll() {
        for (k in loadedEntries.keys.toList()) {
            unloadPlugin(k)
        }
        loadErrors.clear()
        loadAllEnabled()
    }

    private fun loadPluginFile(plugin: CsInstalledPlugin): Boolean {
        val file = File(plugin.filePath)
        if (!file.exists()) {
            loadErrors[plugin.internalName] = "File missing: ${file.name}"
            CsStorage.log("Missing .cs3 file for ${plugin.internalName}")
            return false
        }
        unloadPlugin(plugin.internalName)
        return try {
            makeReadOnly(file)
            val manifest = readManifest(file)
            val className = manifest?.optString("pluginClassName")?.trim().orEmpty()
            if (className.isEmpty()) {
                throw IllegalStateException("manifest.json missing pluginClassName")
            }
            val requiresResources = manifest?.optBoolean("requiresResources", false) ?: false

            val loader = PathClassLoader(file.absolutePath, appContext.classLoader)
            val clazz = loader.loadClass(className)
            val instance = clazz.getDeclaredConstructor().newInstance() as BasePlugin
            instance.filename = file.absolutePath

            if (requiresResources && instance is Plugin) {
                try {
                    val am = AssetManager::class.java.getDeclaredConstructor().newInstance()
                    val addAssetPath = AssetManager::class.java.getMethod("addAssetPath", String::class.java)
                    addAssetPath.invoke(am, file.absolutePath)
                    val baseRes = appContext.resources
                    @Suppress("DEPRECATION")
                    instance.resources = Resources(am, baseRes.displayMetrics, baseRes.configuration)
                } catch (t: Throwable) {
                    CsStorage.log("Resources attach warning (${plugin.internalName}): ${t.message}")
                }
            }

            // Snapshot registered providers & extractors before calling load()
            val beforeProviders = APIHolder.allProviders.withLock { APIHolder.allProviders.toSet() }
            val beforeExtractors = extractorApis.withLock { extractorApis.toSet() }

            if (instance is Plugin) {
                instance.load(appContext)
            } else {
                instance.load()
            }

            val addedProviders = APIHolder.allProviders.withLock {
                APIHolder.allProviders.filter { it !in beforeProviders }
            }
            val addedExtractors = extractorApis.withLock {
                extractorApis.filter { it !in beforeExtractors }
            }

            loadedEntries[plugin.internalName] = LoadedEntry(
                internalName = plugin.internalName,
                filePath = file.absolutePath,
                instance = instance,
                classLoader = loader,
                providers = addedProviders,
                extractors = addedExtractors
            )
            loadErrors.remove(plugin.internalName)
            CsStorage.log(
                "Loaded ${plugin.name} v${plugin.version}: " +
                    "${addedProviders.size} provider(s), ${addedExtractors.size} extractor(s)"
            )
            true
        } catch (t: Throwable) {
            val msg = "${t.javaClass.simpleName}: ${t.message ?: "load error"}"
            loadErrors[plugin.internalName] = msg
            CsStorage.log("Failed loading ${plugin.name}: $msg")
            false
        }
    }

    private fun unloadPlugin(internalName: String) {
        val entry = loadedEntries.remove(internalName) ?: return
        try {
            entry.instance.beforeUnload()
        } catch (_: Throwable) {
        }
        if (entry.providers.isNotEmpty()) {
            APIHolder.allProviders.withLock {
                APIHolder.allProviders.removeAll(entry.providers.toSet())
            }
        }
        if (entry.extractors.isNotEmpty()) {
            extractorApis.withLock {
                extractorApis.removeAll(entry.extractors.toSet())
            }
        }
        CsStorage.log("Unloaded $internalName")
    }

    private fun readManifest(cs3File: File): JSONObject? {
        ZipFile(cs3File).use { zip ->
            val entry = zip.getEntry("manifest.json") ?: return null
            zip.getInputStream(entry).use { input ->
                val text = input.bufferedReader(Charsets.UTF_8).readText()
                return JSONObject(text)
            }
        }
    }

    private fun makeReadOnly(file: File) {
        try {
            file.setWritable(false, false)
            file.setReadable(true, false)
            Os.chmod(file.absolutePath, 0b100_100_100) // 0444
        } catch (_: Throwable) {
            file.setReadOnly()
        }
    }

    private fun notifyChanged() {
        try {
            onChanged?.invoke()
        } catch (_: Throwable) {
        }
    }

    private fun httpGetText(url: String): String {
        val conn = openConn(url)
        try {
            val code = conn.responseCode
            val stream: InputStream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val bytes = readAll(stream)
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }
            return String(bytes, Charsets.UTF_8)
        } finally {
            conn.disconnect()
        }
    }

    private fun httpDownload(url: String, dest: File) {
        val conn = openConn(url)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code downloading $url")
            }
            conn.inputStream.use { input ->
                FileOutputStream(dest).use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun openConn(url: String): HttpURLConnection {
        var cur = url
        repeat(5) {
            val conn = (URL(cur).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 25000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0 (Android; OriginCloudStream)")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException("Empty redirect from $cur")
                cur = URL(URL(cur), loc).toString()
            } else {
                return conn
            }
        }
        throw IllegalStateException("Too many redirects for $url")
    }

    private fun readAll(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        input.use {
            while (true) {
                val n = it.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { fis ->
            val buf = ByteArray(8192)
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
