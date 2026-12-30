package com.lagradost.cloudstream3.plugins

import android.content.Context
import android.content.res.Resources

/**
 * Host compatibility class for Android CloudStream (.cs3) extensions.
 * Most extensions subclass com.lagradost.cloudstream3.plugins.Plugin (which extends BasePlugin
 * from recloudstream/cloudstream's library).
 */
abstract class Plugin : BasePlugin() {
    /** Called when the extension is loaded. Delegates to cross-platform [load] by default. */
    @Throws(Throwable::class)
    open fun load(context: Context) {
        load()
    }

    /** Populated when the extension manifest sets requiresResources = true. */
    var resources: Resources? = null

    /** Optional per-extension settings screen hook. */
    var openSettings: ((context: Context) -> Unit)? = null
}
