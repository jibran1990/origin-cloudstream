package tv.stremioorigin.app.cloudstream

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dual-mode CloudStream (.cs3) extension manager styled to match Origin.
 * Works cleanly with both touch (phones/tablets) and D-pad remotes (Android TV / Fire TV).
 */
class CloudStreamActivity : Activity() {
    private val bgColor = Color.parseColor("#0C0B11")
    private val cardColor = Color.parseColor("#171520")
    private val cardHiColor = Color.parseColor("#232032")
    private val accentColor = Color.parseColor("#7C5CFF")
    private val okColor = Color.parseColor("#34D399")
    private val warnColor = Color.parseColor("#F59E0B")
    private val errColor = Color.parseColor("#F87171")
    private val textPrimary = Color.parseColor("#F4F3F8")
    private val textMuted = Color.parseColor("#9B96B0")
    private val borderColor = Color.parseColor("#2A2638")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var manager: CsPluginManager
    private lateinit var statusLine: TextView
    private lateinit var contentContainer: LinearLayout
    private val tabButtons = mutableListOf<Button>()

    private var activeTab = 0 // 0=Installed, 1=Browse, 2=Repos, 3=Status
    private var browseQuery = ""
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CloudStreamBridge.init(this)
        val mgr = CloudStreamBridge.getManager()
        if (mgr == null) {
            Toast.makeText(this, "CloudStream engine unavailable", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        manager = mgr
        window.decorView.setBackgroundColor(bgColor)
        if (Build.VERSION.SDK_INT >= 21) {
            window.statusBarColor = bgColor
            window.navigationBarColor = bgColor
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor)
            val p = dp(18)
            setPadding(p, p, p, p)
        }
        if (Build.VERSION.SDK_INT >= 20) {
            root.setOnApplyWindowInsetsListener { v, insets ->
                @Suppress("DEPRECATION")
                val top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                val bot = insets.systemWindowInsetBottom
                @Suppress("DEPRECATION")
                val left = insets.systemWindowInsetLeft
                @Suppress("DEPRECATION")
                val right = insets.systemWindowInsetRight
                v.setPadding(left + dp(18), top + dp(14), right + dp(18), bot + dp(14))
                insets
            }
        }

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        val titleBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleBox.addView(TextView(this).apply {
            text = "CloudStream Extensions"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        })
        statusLine = TextView(this).apply {
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(2), 0, 0)
        }
        titleBox.addView(statusLine)
        header.addView(titleBox)
        header.addView(actionButton("Back to Origin", false) {
            CloudStreamBridge.markDirty()
            finish()
        })
        root.addView(header)

        // Tabs
        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(12))
        }
        val labels = listOf("Installed", "Browse", "Repos", "Status")
        labels.forEachIndexed { index, label ->
            val b = Button(this).apply {
                text = label
                isAllCaps = false
                isFocusable = true
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener {
                    activeTab = index
                    updateTabs()
                    renderTab()
                }
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (index > 0) marginStart = dp(8)
            }
            tabBar.addView(b, lp)
            tabButtons.add(b)
        }
        root.addView(tabBar)

        // Scrollable content area
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            isFillViewport = true
        }
        contentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(24))
        }
        scroll.addView(contentContainer)
        root.addView(scroll)

        setContentView(root)
        updateStatusLine()
        updateTabs()
        renderTab()
    }

    override fun onDestroy() {
        CloudStreamBridge.markDirty()
        scope.cancel()
        super.onDestroy()
    }

    private fun updateStatusLine() {
        val port = CloudStreamBridge.port()
        val inst = manager.getInstalled()
        val en = inst.count { it.enabled }
        val provs = manager.getActiveProviders().size
        val state = if (busy) "Working…  ·  " else ""
        statusLine.text = "$state$en/${inst.size} enabled  ·  $provs provider(s)  ·  127.0.0.1:$port"
    }

    private fun updateTabs() {
        tabButtons.forEachIndexed { idx, b ->
            val selected = idx == activeTab
            b.background = focusableCardBg(
                normalColor = if (selected) accentColor else cardColor,
                pressedColor = cardHiColor,
                strokeNormal = if (selected) accentColor else borderColor,
                radiusDp = 10
            )
            b.setTextColor(if (selected) Color.WHITE else textMuted)
        }
    }

    private fun renderTab() {
        updateStatusLine()
        contentContainer.removeAllViews()
        when (activeTab) {
            0 -> renderInstalled()
            1 -> renderBrowse()
            2 -> renderRepos()
            3 -> renderStatus()
        }
    }

    private fun renderInstalled() {
        val installed = manager.getInstalled()
        val infos = manager.getLoadedInfos()

        val bar = rowLayout().apply { setPadding(0, 0, 0, dp(10)) }
        bar.addView(TextView(this).apply {
            text = "${installed.size} installed extension(s)"
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        bar.addView(actionButton("Reload All", false) {
            if (busy) return@actionButton
            busy = true; updateStatusLine()
            scope.launch {
                withContext(Dispatchers.IO) { manager.reloadAll() }
                busy = false; renderTab()
                toast("Reloaded extensions")
            }
        })
        contentContainer.addView(bar)

        if (installed.isEmpty()) {
            contentContainer.addView(emptyCard(
                "No extensions installed yet",
                "Open the Repos tab to add a CloudStream repository URL (repo.json or cloudstreamrepo://), then install extensions from Browse."
            ))
            return
        }

        for (p in installed.sortedBy { it.name.lowercase() }) {
            val info = infos[p.internalName]
            val card = cardLayout()
            val top = rowLayout()
            val left = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            left.addView(TextView(this).apply {
                text = "${p.name}  v${p.version}"
                setTextColor(textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            })
            val meta = buildString {
                if (p.language.isNotBlank()) append(p.language.uppercase()).append(" · ")
                if (p.tvTypes.isNotEmpty()) append(p.tvTypes.joinToString(", ")).append(" · ")
                if (info?.loaded == true) {
                    append("${info.providerNames.size} provider(s)")
                    if (info.extractorCount > 0) append(", ${info.extractorCount} extractor(s)")
                } else if (!p.enabled) {
                    append("Disabled")
                } else {
                    append("Not loaded")
                }
            }
            left.addView(TextView(this).apply {
                text = meta
                setTextColor(when {
                    info?.loaded == true -> okColor
                    !p.enabled -> textMuted
                    !info?.error.isNullOrBlank() -> errColor
                    else -> warnColor
                })
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(3), 0, 0)
            })
            if (!info?.error.isNullOrBlank()) {
                left.addView(TextView(this).apply {
                    text = info!!.error
                    setTextColor(errColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setPadding(0, dp(3), 0, 0)
                })
            }
            top.addView(left)
            card.addView(top)

            val actions = rowLayout().apply { setPadding(0, dp(10), 0, 0) }
            actions.addView(actionButton(if (p.enabled) "Disable" else "Enable", !p.enabled) {
                if (busy) return@actionButton
                busy = true; updateStatusLine()
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { manager.setPluginEnabled(p.internalName, !p.enabled) }
                    busy = false; renderTab()
                    if (!ok && !p.enabled) toast("Failed to load ${p.name} — check Status log")
                }
            })
            actions.addView(space(8))
            actions.addView(actionButton("Uninstall", false) {
                AlertDialog.Builder(this)
                    .setTitle("Uninstall ${p.name}?")
                    .setMessage("This removes the .cs3 file from this device.")
                    .setPositiveButton("Uninstall") { _, _ ->
                        scope.launch {
                            withContext(Dispatchers.IO) { manager.uninstallPlugin(p.internalName) }
                            renderTab()
                            toast("Removed ${p.name}")
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            })
            card.addView(actions)
            contentContainer.addView(card)
        }
    }

    private fun renderBrowse() {
        val controls = rowLayout().apply { setPadding(0, 0, 0, dp(10)) }
        val searchInput = EditText(this).apply {
            hint = "Search extensions…"
            setHintTextColor(textMuted)
            setTextColor(textPrimary)
            setText(browseQuery)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = focusableCardBg(cardColor, cardHiColor, borderColor, 8)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    browseQuery = s?.toString().orEmpty()
                }
                override fun afterTextChanged(s: Editable?) {
                    renderBrowseListOnly()
                }
            })
        }
        controls.addView(searchInput)
        controls.addView(space(8))
        controls.addView(actionButton("Refresh", false) {
            if (busy) return@actionButton
            busy = true; updateStatusLine()
            scope.launch {
                withContext(Dispatchers.IO) { manager.refreshAllRepos() }
                busy = false; renderTab()
                toast("Repositories refreshed")
            }
        })
        contentContainer.addView(controls)

        val listHost = LinearLayout(this).apply {
            tag = "browse_list"
            orientation = LinearLayout.VERTICAL
        }
        contentContainer.addView(listHost)
        populateBrowseList(listHost)
    }

    private fun renderBrowseListOnly() {
        val listHost = contentContainer.findViewWithTag<LinearLayout>("browse_list") ?: return
        listHost.removeAllViews()
        populateBrowseList(listHost)
    }

    private fun populateBrowseList(host: LinearLayout) {
        val repos = manager.getRepos()
        if (repos.isEmpty()) {
            host.addView(emptyCard(
                "No repositories added",
                "Switch to the Repos tab and add a CloudStream repository URL first."
            ))
            return
        }
        val all = manager.getAllRemotePlugins()
        if (all.isEmpty()) {
            host.addView(emptyCard(
                "No extensions fetched yet",
                "Tap Refresh to load extension lists from your ${repos.size} repository(s)."
            ))
            return
        }
        val q = browseQuery.trim().lowercase()
        val filtered = if (q.isEmpty()) all else all.filter {
            it.name.lowercase().contains(q) ||
                it.description.lowercase().contains(q) ||
                it.language.lowercase().contains(q) ||
                it.repoName.lowercase().contains(q)
        }
        val installedMap = manager.getInstalled().associateBy { it.internalName }

        host.addView(TextView(this).apply {
            text = "Showing ${filtered.size} of ${all.size} extension(s)"
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, 0, dp(8))
        })

        for (r in filtered.take(150)) {
            val inst = installedMap[r.internalName]
            val canUpdate = inst != null && r.version > inst.version
            val card = cardLayout()
            val row = rowLayout()
            val left = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            left.addView(TextView(this).apply {
                text = "${r.name}  v${r.version}"
                setTextColor(textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            })
            val sub = buildString {
                append(r.repoName)
                if (r.language.isNotBlank()) append(" · ").append(r.language.uppercase())
                if (r.tvTypes.isNotEmpty()) append(" · ").append(r.tvTypes.joinToString(", "))
                if (r.status == 0) append(" · DOWN")
                else if (r.status == 2) append(" · SLOW")
                else if (r.status == 3) append(" · BETA")
            }
            left.addView(TextView(this).apply {
                text = sub
                setTextColor(if (r.status == 0) errColor else textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(2), 0, 0)
            })
            if (r.description.isNotBlank()) {
                left.addView(TextView(this).apply {
                    text = r.description
                    setTextColor(textMuted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(3), 0, 0)
                })
            }
            row.addView(left)
            row.addView(space(10))

            val btnLabel = when {
                canUpdate -> "Update"
                inst != null -> "Reinstall"
                else -> "Install"
            }
            row.addView(actionButton(btnLabel, inst == null || canUpdate) {
                if (busy) return@actionButton
                busy = true; updateStatusLine()
                scope.launch {
                    val res = withContext(Dispatchers.IO) { manager.installOrUpdate(r) }
                    busy = false; renderTab()
                    res.fold(
                        onSuccess = { toast("Installed ${r.name}!") },
                        onFailure = { toast("Error: ${it.message}") }
                    )
                }
            })
            card.addView(row)
            host.addView(card)
        }
    }

    private fun renderRepos() {
        val addCard = cardLayout()
        addCard.addView(TextView(this).apply {
            text = "Add CloudStream Repository"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(0, 0, 0, dp(8))
        })
        val input = EditText(this).apply {
            hint = "https://.../repo.json  or  cloudstreamrepo://..."
            setHintTextColor(textMuted)
            setTextColor(textPrimary)
            setSingleLine(true)
            background = focusableCardBg(bgColor, cardHiColor, borderColor, 8)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        addCard.addView(input)

        val btns = rowLayout().apply { setPadding(0, dp(10), 0, 0) }
        btns.addView(actionButton("Add Repository", true) {
            val raw = input.text?.toString()?.trim().orEmpty()
            if (raw.isEmpty()) {
                toast("Paste a repo.json URL first")
                return@actionButton
            }
            if (busy) return@actionButton
            busy = true; updateStatusLine()
            scope.launch {
                val res = withContext(Dispatchers.IO) { manager.addRepo(raw) }
                busy = false; renderTab()
                res.fold(
                    onSuccess = { toast("Added ${it.name} (${it.pluginCount} extensions)") },
                    onFailure = { toast("Failed: ${it.message}") }
                )
            }
        })
        btns.addView(space(8))
        btns.addView(actionButton("Refresh All", false) {
            if (busy) return@actionButton
            busy = true; updateStatusLine()
            scope.launch {
                withContext(Dispatchers.IO) { manager.refreshAllRepos() }
                busy = false; renderTab()
                toast("All repositories refreshed")
            }
        })
        addCard.addView(btns)
        contentContainer.addView(addCard)

        val repos = manager.getRepos()
        if (repos.isEmpty()) {
            contentContainer.addView(emptyCard(
                "No repositories configured",
                "Paste any CloudStream repo.json URL above. Extensions install locally on this device and sync straight into Origin."
            ))
            return
        }
        for (repo in repos) {
            val card = cardLayout()
            val row = rowLayout()
            val left = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            left.addView(TextView(this).apply {
                text = repo.name.ifBlank { repo.url }
                setTextColor(textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            })
            left.addView(TextView(this).apply {
                text = repo.url
                setTextColor(textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(0, dp(2), 0, 0)
            })
            left.addView(TextView(this).apply {
                text = if (repo.lastError.isNotBlank()) "Error: ${repo.lastError}"
                else "${repo.pluginCount} extension(s)"
                setTextColor(if (repo.lastError.isNotBlank()) errColor else okColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(3), 0, 0)
            })
            row.addView(left)
            row.addView(space(8))
            row.addView(actionButton("Remove", false) {
                manager.removeRepo(repo.url)
                renderTab()
            })
            card.addView(row)
            contentContainer.addView(card)
        }
    }

    private fun renderStatus() {
        val port = CloudStreamBridge.port()
        val url = "http://127.0.0.1:$port/manifest.json"
        val providers = manager.getActiveProviders()
        val card = cardLayout()
        card.addView(TextView(this).apply {
            text = "Local Stremio Bridge"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        })
        card.addView(TextView(this).apply {
            text = "URL: $url\nActive providers: ${providers.size}\nActive extractors: ${manager.getActiveExtractorCount()}"
            setTextColor(okColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(6), 0, dp(6))
        })
        if (providers.isNotEmpty()) {
            card.addView(TextView(this).apply {
                text = "Providers: ${providers.joinToString(", ") { it.name }}"
                setTextColor(textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            })
        }
        val btns = rowLayout().apply { setPadding(0, dp(10), 0, 0) }
        btns.addView(actionButton("Sync to Origin", true) {
            CloudStreamBridge.markDirty()
            toast("Origin will refresh CloudStream addon")
        })
        btns.addView(space(8))
        btns.addView(actionButton("Copy Logs", false) {
            val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("CloudStream Logs", CsStorage.getLogs().joinToString("\n")))
            toast("Logs copied")
        })
        btns.addView(space(8))
        btns.addView(actionButton("Clear", false) {
            CsStorage.clearLogs()
            renderTab()
        })
        card.addView(btns)
        contentContainer.addView(card)

        val logCard = cardLayout()
        logCard.addView(TextView(this).apply {
            text = "Engine Log"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(0, 0, 0, dp(6))
        })
        val logs = CsStorage.getLogs()
        logCard.addView(TextView(this).apply {
            text = if (logs.isEmpty()) "No log entries yet." else logs.takeLast(80).joinToString("\n")
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        })
        contentContainer.addView(logCard)
    }

    private fun cardLayout(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(cardColor)
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), borderColor)
        }
        val p = dp(14)
        setPadding(p, p, p, p)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) }
    }

    private fun emptyCard(title: String, body: String): LinearLayout = cardLayout().apply {
        addView(TextView(this@CloudStreamActivity).apply {
            text = title
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        })
        addView(TextView(this@CloudStreamActivity).apply {
            text = body
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(6), 0, 0)
        })
    }

    private fun rowLayout(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun space(wDp: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(wDp), 1)
    }

    private fun actionButton(label: String, primary: Boolean, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            isFocusable = true
            setTextColor(if (primary) Color.WHITE else textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            minimumHeight = dp(38)
            minHeight = dp(38)
            background = focusableCardBg(
                normalColor = if (primary) accentColor else cardHiColor,
                pressedColor = accentColor,
                strokeNormal = if (primary) accentColor else borderColor,
                radiusDp = 8
            )
            setOnClickListener { onClick() }
        }

    private fun focusableCardBg(
        normalColor: Int,
        pressedColor: Int,
        strokeNormal: Int,
        radiusDp: Int
    ): StateListDrawable {
        val r = dp(radiusDp).toFloat()
        val focused = GradientDrawable().apply {
            setColor(pressedColor)
            cornerRadius = r
            setStroke(dp(2), Color.WHITE)
        }
        val pressed = GradientDrawable().apply {
            setColor(accentColor)
            cornerRadius = r
            setStroke(dp(2), Color.WHITE)
        }
        val normal = GradientDrawable().apply {
            setColor(normalColor)
            cornerRadius = r
            setStroke(dp(1), strokeNormal)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
