package inc.`fun`.joyride.agent.engine

import android.content.Context
import android.content.Intent
import inc.`fun`.joyride.agent.auth.Credentials
import inc.`fun`.joyride.agent.control.DeviceController
import inc.`fun`.joyride.agent.core.ProviderException
import inc.`fun`.joyride.agent.provider.Providers
import inc.`fun`.joyride.agent.store.*
import inc.`fun`.joyride.agent.tools.ToolStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/** One agent run at a time, owned by the process so it survives the activity going away. */
object AgentRuntime {
    sealed class State {
        object Idle : State()
        data class Running(val step: Int, val text: String) : State()
        data class Confirming(val action: String) : State()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow<State>(State.Idle)
    val state = _state.asStateFlow()
    private val _updates = MutableSharedFlow<String>(extraBufferCapacity = 64)
    /** Emits a conversation id whenever its transcript changed. */
    val updates = _updates.asSharedFlow()
    private var job: Job? = null
    private var pending: CompletableDeferred<Boolean>? = null
    private var lastStatus: State.Running = State.Running(0, "")
    var conversation: Conversation? = null
        private set
    lateinit var app: Context
        private set
    val device by lazy { DeviceController(app) }
    private var overlay: AgentOverlay? = null

    fun init(context: Context) { if (!::app.isInitialized) app = context.applicationContext }

    val running get() = job?.isActive == true

    fun open(c: Conversation) { if (!running) conversation = c }

    fun start(c: Conversation, task: String) {
        if (running) return
        conversation = c
        val store = ConversationStore(app)
        c.lines += ChatLine(ChatLine.Kind.USER, task)
        if (c.title == "New task") c.title = task.take(60)
        store.save(c); _updates.tryEmit(c.id)
        app.startForegroundService(Intent(app, AgentService::class.java))
        job = scope.launch {
            val profile = ProfileStore(app).current
            val providers = ProviderStore(app)
            val config = providers.get(profile.providerId) ?: providers.all.firstOrNull()
            fun post(l: ChatLine) { c.lines += l; store.save(c); _updates.tryEmit(c.id) }
            if (config == null) { post(ChatLine(ChatLine.Kind.ERROR, "Add an AI provider first: Providers → Add.")); return@launch }
            if (!device.available) { post(ChatLine(ChatLine.Kind.ERROR, "Turn on Joyride Controls first (Setup).")); return@launch }
            val model = profile.model.ifBlank { config.model }
            if (model.isBlank()) { post(ChatLine(ChatLine.Kind.ERROR, "Pick a model for ${config.name} first.")); return@launch }
            overlay = SkydiveOverlayHost.create()?.also { o ->
                device.beforeScreenshot = { o.hide() }
                device.afterScreenshot = { o.show() }
            }
            try {
                val tools = ToolStore(app).build(device) { post(ChatLine(ChatLine.Kind.STEP, it)) }
                val provider = Providers.create(config, Credentials(app))
                val engine = AgentEngine(provider, profile, model, tools, device, object : AgentListener {
                    override fun status(step: Int, text: String) {
                        lastStatus = State.Running(step, text); _state.value = lastStatus
                        overlay?.status("Step $step · $text")
                    }
                    override fun line(line: ChatLine) = post(line)
                    override suspend fun confirm(action: String): Boolean {
                        val d = CompletableDeferred<Boolean>()
                        pending = d
                        _state.value = State.Confirming(action)
                        overlay?.confirm(action) { answer(it) }
                        val ok = try { d.await() } finally { pending = null; overlay?.clearConfirm() }
                        _state.value = lastStatus
                        return ok
                    }
                })
                // Start from Home so the agent never drives Joyride itself.
                if (c.history.isEmpty()) { device.global("home"); delay(600) }
                val out = engine.run(c, task)
                post(ChatLine(if (out.success) ChatLine.Kind.AGENT else ChatLine.Kind.ERROR, out.summary))
            } catch (e: CancellationException) {
                post(ChatLine(ChatLine.Kind.ERROR, "Stopped."))
            } catch (e: ProviderException) {
                post(ChatLine(ChatLine.Kind.ERROR, e.message ?: "Provider error"))
            } catch (e: Exception) {
                post(ChatLine(ChatLine.Kind.ERROR, "Error: ${e.message ?: e.javaClass.simpleName}"))
            } finally {
                device.beforeScreenshot = null; device.afterScreenshot = null
                overlay?.close(); overlay = null
            }
        }
        job!!.invokeOnCompletion {
            scope.launch {
                _state.value = State.Idle
                app.stopService(Intent(app, AgentService::class.java))
                bringBack()
            }
        }
    }

    fun answer(allow: Boolean) { pending?.complete(allow) }

    fun stop() { pending?.complete(false); job?.cancel() }

    private fun bringBack() {
        runCatching {
            app.startActivity(Intent(app, inc.`fun`.joyride.agent.ui.AgentActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
    }
}
