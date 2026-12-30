package tv.stremioorigin.app.cloudstream

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

object CsStorage {
    private const val TAG = "OriginCS"
    private const val PREFS = "origin_cloudstream_state"
    private const val KEY_REPOS = "repos"
    private const val KEY_INSTALLED = "installed"
    private const val MAX_LOGS = 200

    private val logs = CopyOnWriteArrayList<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun extensionsDir(context: Context): File {
        val dir = File(context.filesDir, "cloudstream/extensions")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun log(msg: String) {
        Log.i(TAG, msg)
        val line = "${timeFmt.format(Date())}  $msg"
        logs.add(line)
        while (logs.size > MAX_LOGS) {
            try {
                logs.removeAt(0)
            } catch (_: Throwable) {
                break
            }
        }
    }

    fun getLogs(): List<String> = logs.toList()

    fun clearLogs() {
        logs.clear()
    }

    fun loadRepos(context: Context): MutableList<CsRepo> {
        val out = mutableListOf<CsRepo>()
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_REPOS, "[]") ?: "[]"
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url").trim()
                if (url.isEmpty()) continue
                out.add(
                    CsRepo(
                        url = url,
                        name = o.optString("name"),
                        description = o.optString("description"),
                        iconUrl = o.optString("iconUrl"),
                        pluginCount = o.optInt("pluginCount", 0),
                        lastError = o.optString("lastError")
                    )
                )
            }
        } catch (t: Throwable) {
            log("Failed reading repos: ${t.message}")
        }
        return out
    }

    fun saveRepos(context: Context, repos: List<CsRepo>) {
        val arr = JSONArray()
        for (r in repos) {
            arr.put(
                JSONObject()
                    .put("url", r.url)
                    .put("name", r.name)
                    .put("description", r.description)
                    .put("iconUrl", r.iconUrl)
                    .put("pluginCount", r.pluginCount)
                    .put("lastError", r.lastError)
            )
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_REPOS, arr.toString()).apply()
    }

    fun loadInstalled(context: Context): MutableList<CsInstalledPlugin> {
        val out = mutableListOf<CsInstalledPlugin>()
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_INSTALLED, "[]") ?: "[]"
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val internalName = o.optString("internalName").trim()
                val filePath = o.optString("filePath").trim()
                if (internalName.isEmpty() || filePath.isEmpty()) continue
                val types = mutableListOf<String>()
                val tArr = o.optJSONArray("tvTypes")
                if (tArr != null) {
                    for (j in 0 until tArr.length()) types.add(tArr.optString(j))
                }
                out.add(
                    CsInstalledPlugin(
                        internalName = internalName,
                        name = o.optString("name", internalName),
                        repoUrl = o.optString("repoUrl"),
                        downloadUrl = o.optString("downloadUrl"),
                        filePath = filePath,
                        version = o.optInt("version", 1),
                        enabled = o.optBoolean("enabled", true),
                        language = o.optString("language"),
                        tvTypes = types,
                        description = o.optString("description"),
                        fileHash = o.optString("fileHash")
                    )
                )
            }
        } catch (t: Throwable) {
            log("Failed reading installed plugins: ${t.message}")
        }
        return out
    }

    fun saveInstalled(context: Context, list: List<CsInstalledPlugin>) {
        val arr = JSONArray()
        for (p in list) {
            val types = JSONArray()
            p.tvTypes.forEach { types.put(it) }
            arr.put(
                JSONObject()
                    .put("internalName", p.internalName)
                    .put("name", p.name)
                    .put("repoUrl", p.repoUrl)
                    .put("downloadUrl", p.downloadUrl)
                    .put("filePath", p.filePath)
                    .put("version", p.version)
                    .put("enabled", p.enabled)
                    .put("language", p.language)
                    .put("tvTypes", types)
                    .put("description", p.description)
                    .put("fileHash", p.fileHash)
            )
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_INSTALLED, arr.toString()).apply()
    }
}
