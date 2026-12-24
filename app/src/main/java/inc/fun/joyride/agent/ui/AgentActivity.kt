package inc.`fun`.joyride.agent.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import inc.`fun`.joyride.agent.auth.Credentials
import inc.`fun`.joyride.agent.core.ChatRequest
import inc.`fun`.joyride.agent.core.Message
import inc.`fun`.joyride.agent.engine.AgentRuntime
import inc.`fun`.joyride.agent.provider.AuthMethod
import inc.`fun`.joyride.agent.provider.Presets
import inc.`fun`.joyride.agent.provider.Protocol
import inc.`fun`.joyride.agent.provider.ProviderConfig
import inc.`fun`.joyride.agent.provider.Providers
import inc.`fun`.joyride.agent.store.AgentProfile
import inc.`fun`.joyride.agent.store.ChatLine
import inc.`fun`.joyride.agent.store.Conversation
import inc.`fun`.joyride.agent.store.ConversationStore
import inc.`fun`.joyride.agent.store.ProfileStore
import inc.`fun`.joyride.agent.store.ProviderStore
import inc.`fun`.joyride.agent.store.Workflow
import inc.`fun`.joyride.agent.store.WorkflowStore
import inc.`fun`.joyride.agent.tools.DeviceTools
import inc.`fun`.joyride.agent.tools.HttpTool
import inc.`fun`.joyride.agent.tools.McpServer
import inc.`fun`.joyride.agent.tools.ToolStore
import inc.`fun`.joyride.agent.ui.Glass.add
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The provider-independent agent: chat, live task status, providers, agents, tools, setup.
 * Every screen is built from plain views so the app stays light.
 */
class AgentActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var root: FrameLayout
    private val pages = ArrayList<() -> View>()
    private var watchers: List<Job> = emptyList()

    private val providers by lazy { ProviderStore(this) }
    private val profiles by lazy { ProfileStore(this) }
    private val credentials by lazy { Credentials(this) }
    private val toolStore by lazy { ToolStore(this) }
    private val conversations by lazy { ConversationStore(this) }
    private val workflows by lazy { WorkflowStore(this) }

    private var chatInput: android.widget.EditText? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AgentRuntime.init(this)
        window.statusBarColor = Glass.BG
        window.navigationBarColor = Glass.BG
        root = FrameLayout(this).apply { setBackgroundColor(Glass.BG); fitsSystemWindows = true }
        setContentView(root)
        if (AgentRuntime.conversation == null) {
            val last = conversations.list().firstOrNull()?.first?.let { conversations.load(it) }
            AgentRuntime.open(last ?: Conversation())
        }
        show { chatPage() }
        handleOAuth(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleOAuth(intent) }

    override fun onResume() { super.onResume(); if (pages.size == 1) render() }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    @Deprecated("Activity back handling")
    override fun onBackPressed() {
        if (pages.size > 1) { pages.removeAt(pages.size - 1); render() } else @Suppress("DEPRECATION") super.onBackPressed()
    }

    // ---- navigation ----

    private fun show(page: () -> View) { pages += page; render() }
    private fun back() { if (pages.size > 1) { pages.removeAt(pages.size - 1); render() } }
    private fun render() {
        watchers.forEach { it.cancel() }; watchers = emptyList()
        chatInput = null
        root.removeAllViews()
        val builder: () -> View = pages[pages.size - 1]
        val v = builder()
        v.alpha = 0f
        root.addView(v, FrameLayout.LayoutParams(-1, -1))
        v.animate().alpha(1f).setDuration(160).start()
    }

    private fun dp(v: Int) = Glass.dp(this, v)
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    /** A scrolling page with a back arrow and a title. */
    private fun page(title: String, build: LinearLayout.() -> Unit): View {
        val col = Glass.column(this).apply { setPadding(dp(20), dp(8), dp(20), dp(40)) }
        val head = Glass.hrow(this)
        head.addView(TextView(this).apply {
            text = "‹"; textSize = 30f; setTextColor(Glass.TEXT); setPadding(0, 0, dp(14), dp(4))
            setOnClickListener { back() }
        })
        head.addView(Glass.title(this, title))
        col.addView(head)
        col.build()
        return ScrollView(this).apply { isFillViewport = true; addView(col) }
    }

    // ---- chat ----

    private fun currentConfig(): ProviderConfig? {
        val p = profiles.current
        return providers.get(p.providerId) ?: providers.all.firstOrNull()
    }

    private fun chatPage(): View {
        val conv = AgentRuntime.conversation ?: Conversation().also { AgentRuntime.open(it) }
        val outer = Glass.column(this)

        // Header: agent, provider and model, with history and settings.
        val head = Glass.hrow(this).apply { setPadding(dp(20), dp(10), dp(12), dp(6)) }
        val names = Glass.column(this)
        names.addView(Glass.text(this, "Joyride", 22f, Glass.TEXT, true))
        val cfg = currentConfig()
        val model = profiles.current.model.ifBlank { cfg?.model.orEmpty() }
        names.addView(Glass.text(this, listOfNotNull(profiles.current.name, cfg?.name, model.ifBlank { null }).joinToString(" · "), 13f, Glass.SILVER).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        })
        names.setOnClickListener { switcher() }
        head.addView(names, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(iconButton("☰") { show { historyPage() } })
        head.addView(iconButton("⚙") { show { settingsPage() } })
        outer.addView(head)

        // Setup prompts until the agent can actually run.
        val banners = Glass.column(this).apply { setPadding(dp(16), 0, dp(16), 0) }
        if (!AgentRuntime.device.available) banners.add(banner("Joyride Controls is off", "The agent needs Accessibility to see and operate apps.", "Set up") { show { setupPage() } }, 6)
        if (providers.all.isEmpty()) banners.add(banner("No AI provider yet", "Connect OpenAI, Gemini, Claude, a local Ollama model, or any compatible API.", "Add") { show { providersPage() } }, 6)
        outer.addView(banners)

        // Transcript.
        val lines = Glass.column(this).apply { setPadding(dp(16), dp(8), dp(16), dp(12)) }
        val scroll = ScrollView(this).apply { addView(lines) }
        fun fill() {
            lines.removeAllViews()
            if (conv.lines.isEmpty()) {
                lines.add(Glass.text(this, "What should I do on your phone?", 24f, Glass.TEXT, true).apply { setPadding(dp(4), dp(40), 0, 0) }, 0)
                lines.add(Glass.note(this, "Try “Open Settings and turn on dark mode” or “Find the weather for tomorrow”. I'll ask before anything sensitive."), 6)
            }
            conv.lines.forEach { lines.add(bubble(it), 8) }
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
        fill()
        outer.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        // Live status: running step, Stop, or an Allow / Deny prompt.
        val status = Glass.column(this).apply { setPadding(dp(16), 0, dp(16), 0) }
        outer.addView(status)

        // Workflows and input.
        val chips = Glass.hrow(this).apply { setPadding(dp(16), dp(6), dp(16), 0) }
        outer.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips) })
        val input = Glass.field(this, "Tell Joyride what to do…", multiline = false).apply {
            imeOptions = EditorInfo.IME_ACTION_SEND
            isSingleLine = false; maxLines = 4
        }
        chatInput = input
        fun send() {
            val t = input.text.toString().trim()
            if (t.isEmpty() || AgentRuntime.running) return
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3)
            input.setText("")
            AgentRuntime.start(conv, t)
        }
        input.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_SEND) { send(); true } else false }
        fun fillChips() {
            chips.removeAllViews()
            workflows.all.forEach { w ->
                chips.addView(chip(w.name, onLong = {
                    confirm("Delete workflow “${w.name}”?") { workflows.delete(w.id); fillChips() }
                }) { input.setText(w.prompt); input.setSelection(input.text.length) })
            }
            chips.addView(chip("+ Save as workflow") {
                val p = input.text.toString().trim()
                if (p.isEmpty()) toast("Type a task first, then save it.")
                else prompt("Workflow name", p.take(24)) { n -> workflows.save(Workflow(name = n, prompt = p)); fillChips() }
            })
        }
        fillChips()
        val bar = Glass.hrow(this).apply { setPadding(dp(12), dp(8), dp(12), dp(12)) }
        bar.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(iconButton("🎙") { voice() })
        bar.addView(Glass.button(this, "Send", primary = true) { send() }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        outer.addView(bar)

        watchers = listOf(
            scope.launch { AgentRuntime.updates.collect { id -> if (id == conv.id) fill() } },
            scope.launch {
                AgentRuntime.state.collect { s ->
                    status.removeAllViews()
                    when (s) {
                        is AgentRuntime.State.Running -> status.add(statusCard("Step ${s.step}", s.text.ifBlank { "Working…" }, "Stop" to { AgentRuntime.stop() }), 4)
                        is AgentRuntime.State.Confirming -> status.add(statusCard("Allow this?", s.action,
                            "Deny" to { AgentRuntime.answer(false) }, "Allow" to { AgentRuntime.answer(true) }), 4)
                        AgentRuntime.State.Idle -> Unit
                    }
                }
            },
        )
        return outer
    }

    private fun bubble(l: ChatLine): View {
        val t = Glass.text(this, l.text, if (l.kind == ChatLine.Kind.STEP) 13f else 15f)
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        when (l.kind) {
            ChatLine.Kind.USER -> {
                wrap.gravity = Gravity.END
                t.setTextColor(android.graphics.Color.BLACK)
                t.background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(20).toFloat(); setColor(android.graphics.Color.WHITE) }
                t.setPadding(dp(14), dp(10), dp(14), dp(10))
            }
            ChatLine.Kind.AGENT -> { t.background = Glass.surface(this, 20); t.setPadding(dp(14), dp(10), dp(14), dp(10)) }
            ChatLine.Kind.STEP -> { t.setTextColor(Glass.SILVER); t.setPadding(dp(6), 0, 0, 0); t.text = "› " + l.text }
            ChatLine.Kind.ERROR -> { t.setTextColor(Glass.ERROR); t.background = Glass.surface(this, 16, stroke = android.graphics.Color.parseColor("#55FF8A80")); t.setPadding(dp(14), dp(10), dp(14), dp(10)) }
        }
        t.maxWidth = (resources.displayMetrics.widthPixels * 0.82).toInt()
        wrap.addView(t)
        return wrap
    }

    private fun statusCard(head: String, body: String, vararg actions: Pair<String, () -> Unit>): View {
        val card = Glass.hrow(this).apply { setPadding(dp(14), dp(10), dp(10), dp(10)); background = Glass.surface(this@AgentActivity, 18, Glass.FILL_STRONG) }
        val txt = Glass.column(this)
        txt.addView(Glass.text(this, head, 12f, Glass.SILVER, true))
        txt.addView(Glass.text(this, body, 14f).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.END })
        card.addView(txt, LinearLayout.LayoutParams(0, -2, 1f))
        actions.forEachIndexed { i, (label, f) ->
            card.addView(Glass.button(this, label, primary = i == actions.lastIndex && actions.size > 1) { f() },
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        }
        return card
    }

    private fun banner(head: String, body: String, action: String, f: () -> Unit) = statusCard(head, body, action to f)

    private fun iconButton(s: String, f: () -> Unit) = TextView(this).apply {
        text = s; textSize = 20f; setTextColor(Glass.TEXT); gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        setOnClickListener { f() }
    }

    private fun chip(s: String, onLong: (() -> Unit)? = null, f: () -> Unit) = TextView(this).apply {
        text = s; textSize = 13f; setTextColor(Glass.TEXT)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        background = Glass.pressable(this@AgentActivity, Glass.surface(this@AgentActivity, 16))
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) }
        setOnClickListener { f() }
        onLong?.let { g -> setOnLongClickListener { g(); true } }
    }

    private fun switcher() {
        val opts = arrayOf("Switch agent", "Switch model", "Providers")
        AlertDialog.Builder(this).setItems(opts) { _, i ->
            when (i) {
                0 -> show { agentsPage() }
                1 -> pickModel(currentConfig()) { m -> profiles.save(profiles.current.copy(model = m)); render() }
                else -> show { providersPage() }
            }
        }.show()
    }

    private fun voice() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "What should Joyride do?")
        try { startActivityForResult(i, VOICE) } catch (e: Exception) { toast("No speech recognizer is installed on this device.") }
    }

    @Deprecated("Activity result handling")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == VOICE && resultCode == RESULT_OK) {
            val said = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull() ?: return
            chatInput?.let { it.setText(said); it.setSelection(said.length) }
        }
    }

    // ---- history ----

    private fun historyPage() = page("Tasks") {
        add(Glass.button(this@AgentActivity, "New task", primary = true) {
            if (AgentRuntime.running) toast("Stop the current task first.")
            else { AgentRuntime.open(Conversation()); pages.clear(); show { chatPage() } }
        }, 16)
        val list = conversations.list()
        if (list.isEmpty()) add(Glass.note(this@AgentActivity, "No tasks yet."))
        list.forEach { (id, title) ->
            add(Glass.row(this@AgentActivity, title.ifBlank { "Untitled" }, onLong = {
                confirm("Delete this task?") { conversations.delete(id); render() }
            }) {
                if (AgentRuntime.running) toast("Stop the current task first.")
                else conversations.load(id)?.let { AgentRuntime.open(it); pages.clear(); show { chatPage() } }
            }, 8)
        }
        add(Glass.note(this@AgentActivity, "Long-press a task to delete it."), 12)
    }

    // ---- settings hub ----

    private fun settingsPage() = page("Settings") {
        val c = this@AgentActivity
        add(Glass.row(c, "Providers", "${providers.all.size} connected · keys stored with Android Keystore") { show { providersPage() } }, 16)
        add(Glass.row(c, "Agents", "Model, system prompt, limits and confirmations") { show { agentsPage() } })
        add(Glass.row(c, "Tools", "Device controls, MCP servers and custom APIs") { show { toolsPage() } })
        add(Glass.row(c, "Permissions & setup", if (AgentRuntime.device.available) "Joyride Controls is on" else "Joyride Controls is off") { show { setupPage() } })
        add(Glass.label(c, "Legacy"))
        add(Glass.row(c, "Skydive mode", "The original Joyride session with a ChatGPT Pro account") {
            startActivity(Intent(c, inc.`fun`.joyride.MainActivity::class.java))
        }, 0)
        add(Glass.label(c, "Data"))
        add(Glass.row(c, "Clear all tasks", "Deletes saved transcripts on this phone") {
            confirm("Delete every saved task?") { conversations.list().forEach { conversations.delete(it.first) }; toast("Cleared.") }
        }, 0)
    }

    // ---- providers ----

    private fun providersPage() = page("Providers") {
        val c = this@AgentActivity
        add(Glass.button(c, "Add provider", primary = true) {
            val presets = Presets.all
            AlertDialog.Builder(c).setTitle("Choose a provider")
                .setItems(presets.map { it.name }.toTypedArray()) { _, i ->
                    val preset = presets[i]
                    show { providerEditor(preset.create(), preset.fixedHeaders, preset.keyUrl) }
                }.show()
        }, 16)
        providers.all.forEach { p ->
            val active = currentConfig()?.id == p.id
            val key = when { p.auth == AuthMethod.NONE -> "no key needed"; credentials.hasKey(p) -> "key saved"; else -> "no key yet" }
            add(Glass.row(c, p.name + if (active) "  ·  in use" else "", "${p.model.ifBlank { "no model" }} · ${p.protocol.label} · $key") {
                show { providerEditor(p, emptyMap(), Presets.byKey(p.preset)?.keyUrl.orEmpty()) }
            }, 8)
        }
        if (providers.all.isEmpty()) add(Glass.note(c, "Your keys never leave this phone except in requests to the provider you choose."))
    }

    private fun providerEditor(start: ProviderConfig, presetHeaders: Map<String, String>, keyUrl: String): View = page(start.name) {
        val c = this@AgentActivity
        var protocol = start.protocol
        var auth = start.auth
        val isNew = providers.get(start.id) == null

        val name = Glass.field(c, "Name", start.name)
        val base = Glass.field(c, "Base URL", start.baseUrl)
        val protoBtn = Glass.button(c, "Protocol: ${protocol.label}") {}
        val authBtn = Glass.button(c, "Auth: ${auth.label}") {}
        val authParam = Glass.field(c, "Header or query parameter name", start.authParam)
        val key = Glass.field(c, if (credentials.hasKey(start)) "Saved — leave blank to keep" else "API key or token", secret = true)
        val headerText = (start.headerNames.map { h -> "$h: " + (presetHeaders[h] ?: if (credentials.secrets.has(credentials.headerName(start, h))) "••••" else "") }).joinToString("\n")
        val headers = Glass.field(c, "Extra headers, one per line: Name: value", headerText, multiline = true)
        val model = Glass.field(c, "Model", start.model)
        var vision = start.vision; var tools = start.tools
        val temp = Glass.field(c, "Temperature (blank = provider default)", start.temperature?.toString().orEmpty())
        val maxTok = Glass.field(c, "Max output tokens", start.maxTokens.toString())
        val extra = Glass.field(c, "Extra request JSON, e.g. {\"provider\":{\"sort\":\"price\"}}", start.extraBody, multiline = true)
        val oAuthUrl = Glass.field(c, "Authorization URL", start.oauthAuthUrl)
        val oTokenUrl = Glass.field(c, "Token URL", start.oauthTokenUrl)
        val oClient = Glass.field(c, "Client ID", start.oauthClientId)
        val oScope = Glass.field(c, "Scope", start.oauthScope)
        val oSecret = Glass.field(c, "Client secret (optional)", secret = true)
        val cBody = Glass.field(c, "Body template; use {{messages}}, {{prompt}}, {{model}}", start.customBodyTemplate, multiline = true)
        val cPath = Glass.field(c, "Response path, e.g. choices.0.message.content", start.customResponsePath)

        val oauthBox = Glass.column(c); val customBox = Glass.column(c); val paramBox = Glass.column(c)
        fun refresh() {
            protoBtn.text = "Protocol: ${protocol.label}"; authBtn.text = "Auth: ${auth.label}"
            oauthBox.visibility = if (auth == AuthMethod.OAUTH2) View.VISIBLE else View.GONE
            customBox.visibility = if (protocol == Protocol.CUSTOM_HTTP) View.VISIBLE else View.GONE
            paramBox.visibility = if (auth == AuthMethod.HEADER || auth == AuthMethod.QUERY) View.VISIBLE else View.GONE
            key.visibility = if (auth == AuthMethod.NONE) View.GONE else View.VISIBLE
        }
        protoBtn.setOnClickListener {
            AlertDialog.Builder(c).setItems(Protocol.values().map { it.label }.toTypedArray()) { _, i -> protocol = Protocol.values()[i]; refresh() }.show()
        }
        authBtn.setOnClickListener {
            AlertDialog.Builder(c).setItems(AuthMethod.values().map { it.label }.toTypedArray()) { _, i -> auth = AuthMethod.values()[i]; refresh() }.show()
        }

        fun build(): ProviderConfig? {
            val url = base.text.toString().trim()
            if (!url.startsWith("http://") && !url.startsWith("https://")) { toast("Base URL must start with http:// or https://"); return null }
            val hdr = headers.text.toString().lines().mapNotNull { l -> l.indexOf(':').takeIf { it > 0 }?.let { l.substring(0, it).trim() to l.substring(it + 1).trim() } }
            val cfg = start.copy(
                name = name.text.toString().trim().ifBlank { start.name }, protocol = protocol, baseUrl = url, auth = auth,
                authParam = authParam.text.toString().trim(), model = model.text.toString().trim(),
                vision = vision, tools = tools, temperature = temp.text.toString().trim().toDoubleOrNull(),
                maxTokens = maxTok.text.toString().trim().toIntOrNull() ?: 2048,
                headerNames = hdr.map { it.first }, extraBody = extra.text.toString().trim(),
                oauthAuthUrl = oAuthUrl.text.toString().trim(), oauthTokenUrl = oTokenUrl.text.toString().trim(),
                oauthClientId = oClient.text.toString().trim(), oauthScope = oScope.text.toString().trim(),
                customBodyTemplate = cBody.text.toString(), customResponsePath = cPath.text.toString().trim(),
            )
            if (cfg.extraBody.isNotBlank() && runCatching { org.json.JSONObject(cfg.extraBody) }.isFailure) { toast("Extra request JSON isn't valid JSON."); return null }
            // Secrets go to the Keystore-backed store only; "••••" keeps the stored value.
            key.text.toString().trim().takeIf { it.isNotEmpty() }?.let { credentials.secrets.put(credentials.apiKeyName(cfg), it) }
            hdr.forEach { (h, v) -> if (v != "••••") credentials.secrets.put(credentials.headerName(cfg, h), v) }
            oSecret.text.toString().trim().takeIf { it.isNotEmpty() }?.let { credentials.secrets.put(credentials.clientSecretName(cfg), it) }
            providers.save(cfg)
            if (profiles.current.providerId == null || providers.all.size == 1) profiles.save(profiles.current.copy(providerId = cfg.id))
            return cfg
        }

        add(Glass.label(c, "Connection"), 8)
        add(name, 0); add(base, 8); add(protoBtn, 8); add(authBtn, 8)
        paramBox.add(authParam, 8); add(paramBox, 0)
        add(key, 8)
        if (keyUrl.isNotBlank()) add(Glass.note(c, "Get a key: $keyUrl").apply { setOnClickListener { open(keyUrl) } }, 4)
        if (base.text.startsWith("http://")) add(Glass.note(c, "Plain HTTP is meant for a model on your own network. Traffic isn't encrypted."), 4)
        add(headers, 8)

        oauthBox.add(Glass.label(c, "OAuth 2.0"), 0)
        if (start.preset != "openrouter") { oauthBox.add(oAuthUrl, 0); oauthBox.add(oTokenUrl); oauthBox.add(oClient); oauthBox.add(oScope); oauthBox.add(oSecret) }
        oauthBox.add(Glass.button(c, "Sign in with ${start.name}") {
            val cfg = build() ?: return@button
            val pkce = credentials.newPkce()
            pendingOAuth = cfg.id to pkce
            open(credentials.authorizeUri(cfg, pkce).toString())
        })
        add(oauthBox, 0)
        if (start.preset == "openrouter") add(Glass.button(c, "Or sign in with OpenRouter (no key copy-paste)") {
            val cfg = build()?.copy(auth = AuthMethod.BEARER) ?: return@button
            providers.save(cfg)
            val pkce = credentials.newPkce(); pendingOAuth = cfg.id to pkce
            open(credentials.authorizeUri(cfg, pkce).toString())
        })

        add(Glass.label(c, "Model"))
        val modelRow = Glass.hrow(c)
        modelRow.addView(model, LinearLayout.LayoutParams(0, -2, 1f))
        modelRow.addView(Glass.button(c, "Fetch") {
            val cfg = build() ?: return@button
            pickModel(cfg) { m -> model.setText(m) }
        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        add(modelRow, 0)
        add(Glass.toggle(c, "Model can see screenshots (vision)", vision) { vision = it })
        add(Glass.toggle(c, "Model supports tool calling", tools) { tools = it }, 0)
        add(Glass.note(c, "Without tool calling the agent asks for JSON actions in plain text. Without vision it works from the accessibility tree only."), 0)
        add(temp); add(maxTok); add(extra)

        customBox.add(Glass.label(c, "Custom HTTP"), 0); customBox.add(cBody, 0); customBox.add(cPath)
        add(customBox, 0)

        add(Glass.gap(c, 12), 0)
        add(Glass.button(c, "Save", primary = true) { if (build() != null) { toast("Saved."); back() } }, 16)
        add(Glass.button(c, "Test connection") {
            val cfg = build() ?: return@button
            toast("Testing…")
            scope.launch {
                val msg = try {
                    val m = cfg.model.ifBlank { throw IllegalStateException("Pick a model first.") }
                    val r = Providers.create(cfg, credentials).chat(ChatRequest("Reply with the single word OK.", listOf(Message.user("ping")), emptyList(), m, 16, null))
                    "Connected. ${cfg.name} replied: ${r.message.text.take(60)}"
                } catch (e: Exception) { "Failed: ${e.message}" }
                AlertDialog.Builder(c).setMessage(msg).setPositiveButton("OK", null).show()
            }
        })
        if (!isNew) add(Glass.button(c, "Use for current agent") { build()?.let { profiles.save(profiles.current.copy(providerId = it.id)); toast("${it.name} is now in use.") } })
        if (!isNew) add(Glass.button(c, "Delete provider") {
            confirm("Delete ${start.name} and its saved key?") { credentials.forget(start); providers.delete(start.id); back() }
        })
        refresh()
    }

    private fun pickModel(cfg: ProviderConfig?, onPick: (String) -> Unit) {
        if (cfg == null) { toast("Add a provider first."); return }
        toast("Fetching models…")
        scope.launch {
            val list = runCatching { Providers.create(cfg, credentials).listModels() }
            val models = list.getOrNull().orEmpty().sorted()
            if (models.isEmpty()) {
                prompt("${cfg.name} didn't list models${list.exceptionOrNull()?.message?.let { ": $it" } ?: ""}. Type a model name", cfg.model, onPick)
            } else {
                AlertDialog.Builder(this@AgentActivity).setTitle("Models on ${cfg.name}")
                    .setItems(models.toTypedArray()) { _, i -> onPick(models[i]) }.show()
            }
        }
    }

    // ---- agents ----

    private fun agentsPage() = page("Agents") {
        val c = this@AgentActivity
        add(Glass.button(c, "New agent", primary = true) { show { agentEditor(AgentProfile(name = "New agent", providerId = currentConfig()?.id)) } }, 16)
        profiles.all.forEach { a ->
            val p = providers.get(a.providerId)
            add(Glass.row(c, a.name + if (a.id == profiles.currentId) "  ·  active" else "",
                "${p?.name ?: "no provider"} · ${a.model.ifBlank { p?.model ?: "default model" }} · ${a.maxSteps} steps max") {
                show { agentEditor(a) }
            }, 8)
        }
    }

    private fun agentEditor(a: AgentProfile): View = page(a.name) {
        val c = this@AgentActivity
        var providerId = a.providerId
        var shots = a.screenshots; var confirmSensitive = a.confirmSensitive
        val name = Glass.field(c, "Name", a.name)
        val provBtn = Glass.button(c, "Provider: ${providers.get(providerId)?.name ?: "choose"}") {}
        provBtn.setOnClickListener {
            val all = providers.all
            if (all.isEmpty()) toast("Add a provider first.")
            else AlertDialog.Builder(c).setItems(all.map { it.name }.toTypedArray()) { _, i -> providerId = all[i].id; provBtn.text = "Provider: ${all[i].name}" }.show()
        }
        val model = Glass.field(c, "Model override (blank = provider default)", a.model)
        val sys = Glass.field(c, "Extra instructions added to the system prompt", a.systemPrompt, multiline = true)
        val steps = Glass.field(c, "Max steps", a.maxSteps.toString())
        val mins = Glass.field(c, "Max minutes", a.maxMinutes.toString())
        add(name, 16); add(provBtn)
        val mr = Glass.hrow(c)
        mr.addView(model, LinearLayout.LayoutParams(0, -2, 1f))
        mr.addView(Glass.button(c, "Fetch") { pickModel(providers.get(providerId)) { model.setText(it) } }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        add(mr)
        add(Glass.label(c, "Behaviour")); add(sys, 0)
        add(Glass.label(c, "Limits")); add(steps, 0); add(mins)
        add(Glass.toggle(c, "Send screenshots when the model has vision", shots) { shots = it })
        add(Glass.toggle(c, "Ask before sensitive actions (payments, sending, deleting)", confirmSensitive) { confirmSensitive = it }, 0)
        fun build() = a.copy(name = name.text.toString().trim().ifBlank { "Agent" }, providerId = providerId, model = model.text.toString().trim(),
            systemPrompt = sys.text.toString(), maxSteps = steps.text.toString().toIntOrNull()?.coerceIn(1, 200) ?: a.maxSteps,
            maxMinutes = mins.text.toString().toIntOrNull()?.coerceIn(1, 120) ?: a.maxMinutes, screenshots = shots, confirmSensitive = confirmSensitive)
        add(Glass.button(c, "Save", primary = true) { profiles.save(build()); back() }, 18)
        add(Glass.button(c, "Save and use") { val b = build(); profiles.save(b); profiles.currentId = b.id; back() })
        if (profiles.all.size > 1 && profiles.all.any { it.id == a.id }) add(Glass.button(c, "Delete agent") { confirm("Delete ${a.name}?") { profiles.delete(a.id); back() } })
    }

    // ---- tools ----

    private fun toolsPage() = page("Tools") {
        val c = this@AgentActivity
        add(Glass.label(c, "Device controls"), 8)
        val off = toolStore.disabled.toMutableSet()
        DeviceTools.all(AgentRuntime.device).forEach { t ->
            add(Glass.toggle(c, t.spec.name, t.spec.name !in off) { on ->
                if (on) off.remove(t.spec.name) else off.add(t.spec.name); toolStore.disabled = off.toSet()
            }, 0)
        }
        add(Glass.label(c, "MCP servers"))
        toolStore.mcpServers.forEach { s ->
            add(Glass.row(c, s.name, "${s.url} · ${if (s.enabled) "on" else "off"} · ${if (s.trusted) "runs without asking" else "asks before each call"}") {
                AlertDialog.Builder(c).setTitle(s.name).setItems(arrayOf(if (s.enabled) "Turn off" else "Turn on",
                    if (s.trusted) "Ask before each call" else "Trust (don't ask)", "Test", "Delete")) { _, i ->
                    val list = toolStore.mcpServers
                    when (i) {
                        0 -> toolStore.mcpServers = list.map { if (it.id == s.id) it.copy(enabled = !s.enabled) else it }
                        1 -> toolStore.mcpServers = list.map { if (it.id == s.id) it.copy(trusted = !s.trusted) else it }
                        2 -> scope.launch {
                            val r = runCatching { toolStore.mcpClient(s).listTools() }
                            AlertDialog.Builder(c).setMessage(r.fold({ "${it.size} tools: " + it.joinToString { t -> t.name } }, { "Failed: ${it.message}" }))
                                .setPositiveButton("OK", null).show()
                        }
                        else -> { toolStore.setMcpToken(s, null); toolStore.mcpServers = list.filter { it.id != s.id } }
                    }
                    render()
                }.show()
            }, 8)
        }
        add(Glass.button(c, "Add MCP server (Streamable HTTP)") {
            form("Add MCP server", listOf("Name", "Server URL (https://…/mcp)", "Bearer token (optional)"), setOf(2)) { v ->
                val s = McpServer(name = v[0].ifBlank { "MCP" }, url = v[1])
                toolStore.mcpServers = toolStore.mcpServers + s
                if (v[2].isNotBlank()) toolStore.setMcpToken(s, v[2])
                render()
            }
        })
        add(Glass.label(c, "Custom APIs"))
        toolStore.httpTools.forEach { t ->
            add(Glass.row(c, t.name, "${t.method} ${t.url}", onLong = {
                confirm("Delete ${t.name}?") { toolStore.setHttpHeader(t, null); toolStore.httpTools = toolStore.httpTools.filter { it.id != t.id }; render() }
            }) {
                toolStore.httpTools = toolStore.httpTools.map { if (it.id == t.id) it.copy(enabled = !t.enabled) else it }
                toast(if (t.enabled) "${t.name} off" else "${t.name} on"); render()
            }, 8)
        }
        add(Glass.button(c, "Add custom API tool") {
            form("Custom API tool", listOf("Tool name (letters, digits, _)", "What it does (the model reads this)", "Method (GET/POST)",
                "URL, with {param} placeholders", "JSON body, with {param} placeholders", "Parameters, comma-separated", "Auth header, e.g. Authorization: Bearer …"), setOf(6)) { v ->
                val n = v[0].replace(Regex("[^A-Za-z0-9_]"), "_").take(48)
                if (n.isBlank() || !v[3].startsWith("http")) { toast("Needs a name and an http(s) URL."); return@form }
                val t = HttpTool(name = n, description = v[1], method = v[2].ifBlank { "GET" }.uppercase(), url = v[3], body = v[4],
                    params = v[5].split(',').map { it.trim() }.filter { it.isNotEmpty() })
                toolStore.httpTools = toolStore.httpTools + t
                if (v[6].isNotBlank()) toolStore.setHttpHeader(t, v[6])
                render()
            }
        })
        add(Glass.note(c, "Tap a custom API to switch it on or off; long-press to delete. Custom APIs ask before running."), 6)
    }

    // ---- setup ----

    private fun setupPage() = page("Permissions") {
        val c = this@AgentActivity
        val on = AgentRuntime.device.available
        add(Glass.label(c, "Joyride Controls (Accessibility)"), 16)
        add(Glass.note(c, "Lets the agent read what's on screen, take screenshots for vision models, and tap, swipe and type for you. " +
            "It only acts during a task you start, shows a status pill with Stop, and asks before sensitive actions."), 0)
        add(Glass.button(c, if (on) "Controls are on · Open settings" else "Turn on Joyride Controls", primary = !on) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        add(Glass.note(c, "On Samsung: Accessibility → Installed apps → Joyride Controls. If the switch is greyed out, open App info → ⋮ → Allow restricted settings first."), 4)
        add(Glass.label(c, "Notifications"))
        add(Glass.note(c, "Shows “Joyride is working” while a task runs, with a tap to stop."), 0)
        val notif = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        add(Glass.button(c, if (notif) "Notifications allowed" else "Allow notifications") {
            if (!notif) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3)
        })
        add(Glass.label(c, "Voice input"))
        add(Glass.note(c, "The mic button uses your phone's speech recognizer. Audio goes to that recognizer, not to your AI provider."), 0)
        add(Glass.label(c, "Screen understanding"))
        add(Glass.note(c, "Each step sends the accessibility tree, plus a screenshot when the model has vision. Standard chat APIs don't stream live video, so the agent works step by step: look, act, check."), 0)
    }

    // ---- dialogs & helpers ----

    private fun confirm(msg: String, yes: () -> Unit) {
        AlertDialog.Builder(this).setMessage(msg).setPositiveButton("OK") { _, _ -> yes() }.setNegativeButton("Cancel", null).show()
    }

    private fun prompt(title: String, value: String, ok: (String) -> Unit) {
        val f = Glass.field(this, "", value)
        val box = FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(f) }
        AlertDialog.Builder(this).setTitle(title).setView(box)
            .setPositiveButton("OK") { _, _ -> f.text.toString().trim().takeIf { it.isNotEmpty() }?.let(ok) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun form(title: String, hints: List<String>, secret: Set<Int>, ok: (List<String>) -> Unit) {
        val col = Glass.column(this).apply { setPadding(dp(20), dp(8), dp(20), 0) }
        val fields = hints.mapIndexed { i, h -> Glass.field(this, h, secret = i in secret).also { col.add(it, 8) } }
        AlertDialog.Builder(this).setTitle(title).setView(ScrollView(this).apply { addView(col) })
            .setPositiveButton("Add") { _, _ -> ok(fields.map { it.text.toString().trim() }) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun open(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { toast("No browser to open $url") }
    }

    private fun handleOAuth(i: Intent?) {
        val data = i?.data ?: return
        if (data.scheme != "joyride" || data.host != "oauth") return
        val (id, pkce) = pendingOAuth ?: run { toast("Sign-in expired. Start it again."); return }
        pendingOAuth = null
        val cfg = providers.get(id) ?: return
        val err = data.getQueryParameter("error")
        val code = data.getQueryParameter("code")
        val state = data.getQueryParameter("state")
        if (err != null || code == null) { toast("Sign-in cancelled${err?.let { ": $it" } ?: ""}."); return }
        if (cfg.preset != "openrouter" && state != pkce.state) { toast("Sign-in rejected: state mismatch."); return }
        scope.launch {
            val r = runCatching { credentials.finishAuthorization(cfg, pkce, code) }
            toast(r.fold({ "Signed in to ${cfg.name}." }, { "Sign-in failed: ${it.message}" }))
            render()
        }
    }

    companion object {
        private const val VOICE = 41
        /** Survives the activity being recreated while the browser is open. */
        private var pendingOAuth: Pair<String, Credentials.Pkce>? = null
    }
}
