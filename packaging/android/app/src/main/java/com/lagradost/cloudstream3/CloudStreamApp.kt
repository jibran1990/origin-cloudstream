package com.lagradost.cloudstream3

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.api.setContext
import java.lang.ref.WeakReference

/**
 * Minimal host compatibility layer for extensions referencing CloudStreamApp static helpers
 * (key-value storage, application context, toast notifications).
 */
open class CloudStreamApp {
    companion object {
        private const val PREFS_NAME = "cs3_plugin_datastore"
        private var contextRef: WeakReference<Context>? = null
        val mapper = jacksonObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

        @JvmStatic
        var context: Context?
            get() = contextRef?.get()
            set(value) {
                contextRef = value?.applicationContext?.let { WeakReference(it) }
                setContext(value?.applicationContext)
            }

        @JvmStatic
        fun init(ctx: Context) {
            val app = ctx.applicationContext ?: ctx
            contextRef = WeakReference(app)
            setContext(app)
        }

        private fun prefs(): SharedPreferences? =
            context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        @JvmStatic
        fun setKeyRaw(path: String, value: Any?) {
            val p = prefs() ?: return
            if (value == null) {
                p.edit().remove(path).apply()
            } else {
                try {
                    p.edit().putString(path, mapper.writeValueAsString(value)).apply()
                } catch (_: Throwable) {
                }
            }
        }

        inline fun <reified T : Any> setKey(path: String, value: T?) {
            setKeyRaw(path, value)
        }

        inline fun <reified T : Any> setKey(folder: String, path: String, value: T?) {
            setKeyRaw("$folder/$path", value)
        }

        @JvmStatic
        fun getKeyRaw(path: String): String? = prefs()?.getString(path, null)

        inline fun <reified T : Any> getKey(path: String, defVal: T?): T? {
            val raw = getKeyRaw(path) ?: return defVal
            return try {
                mapper.readValue(raw, T::class.java)
            } catch (_: Throwable) {
                defVal
            }
        }

        inline fun <reified T : Any> getKey(path: String): T? = getKey(path, null)

        inline fun <reified T : Any> getKey(folder: String, path: String, defVal: T?): T? =
            getKey("$folder/$path", defVal)

        inline fun <reified T : Any> getKey(folder: String, path: String): T? =
            getKey("$folder/$path", null)

        @JvmStatic
        fun removeKey(path: String) {
            prefs()?.edit()?.remove(path)?.apply()
        }

        @JvmStatic
        fun removeKey(folder: String, path: String) {
            removeKey("$folder/$path")
        }

        @JvmStatic
        fun removeKeys(folder: String): Int {
            val p = prefs() ?: return 0
            val prefix = if (folder.endsWith("/")) folder else "$folder/"
            val matching = p.all.keys.filter { it.startsWith(prefix) }
            val ed = p.edit()
            for (k in matching) ed.remove(k)
            ed.apply()
            return matching.size
        }

        @JvmStatic
        fun getKeys(folder: String): List<String> {
            val p = prefs() ?: return emptyList()
            val prefix = if (folder.endsWith("/")) folder else "$folder/"
            return p.all.keys.filter { it.startsWith(prefix) }
        }

        @JvmStatic
        fun showToast(message: String?, duration: Int = Toast.LENGTH_SHORT) {
            val ctx = context ?: return
            if (message.isNullOrBlank()) return
            Handler(Looper.getMainLooper()).post {
                try {
                    Toast.makeText(ctx, message, duration).show()
                } catch (_: Throwable) {
                }
            }
        }
    }
}
