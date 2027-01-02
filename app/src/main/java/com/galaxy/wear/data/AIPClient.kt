package com.galaxy.wear.data

import android.content.Context
import android.os.PowerManager
import android.util.Log
import com.galaxy.wear.BuildConfig
import com.galaxy.wear.GalaxyWearApplication
import com.ufo.galaxy.shared.protocol.DeviceState
import com.ufo.galaxy.shared.protocol.ReconnectionConfig
import com.ufo.galaxy.shared.protocol.AuthMessage
import com.ufo.galaxy.shared.protocol.MsgType
// K2-FIX(801): AipTransportManager 位于共享 transport 模块,补全其包路径导入
// (与 GalaxyWearApplication.kt 中的引用一致)。
import com.ufo.galaxy.transport.AipTransportManager
import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.plugins.logging.*
import io.ktor.client.plugins.websocket.*
// K2-FIX(187/188/189): 请求构建器扩展 url(urlString: String) 与 header(...) 位于
// io.ktor.client.request 包。缺失该导入时 url("...") 只匹配到 URLBuilder 块重载,
// 导致 "expected Function2<URLBuilder,URLBuilder,Unit>" 参数类型不匹配。
import io.ktor.client.request.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
// K2-FIX(1030): 显式导入 kotlinx.serialization.Serializable,避免 @Serializable
// 被通配符导入带入的内部 typealias / java.io.Serializable 遮蔽。显式导入优先级高于
// 通配符导入,恢复后编译器插件才会为 AIPMessage 生成 serializer() 伴生方法,
// 从而连带修复所有 .serializer() 未解析与 T 类型推断/重载歧义问题。
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.*
import kotlin.coroutines.cancellation.CancellationException

/**
 * W21-FIX: AIP v3 WebSocket Client (Wear OS variant)
 * Naming is unified to "AIP" across all project files.
 *
 * Fixes from audit round 2:
 * - C4: MessagePack JSON conversion with recursive Value-to-JsonElement
 * - Heartbeat: pong timeout detection (missing pong -> reconnect)
 * - Reconnect: exponential backoff with 30s cap and jitter
 * - Thread-safe connect/disconnect with Mutex
 * - Proper cancellation propagation
 * - Resource cleanup on all paths
 */
class AIPClient(
    private val context: Context,
    private val scope: CoroutineScope,
    private val useBinaryFormat: Boolean = false,
    /**
     * 会话记录器。非空时,发出去的语音提问与收回来的回复都会被记进手表的上下文。
     *
     * 此前这两个方向**都在线上跑、但都没被存过** —— 尤其是回复:服务端把正文放在
     * `command_result` 的 `payload.data.text` 里送回来,手表侧没有任何代码读它,
     * 问出去的答案到了手表就被丢掉。
     *
     * null(默认,单测用)= 不记录,行为与引入前一致。
     */
    private val conversationRecorder: com.galaxy.wear.conversation.ConversationRecorder? = null,
) : com.galaxy.wear.network.GatewayClient {
    // X-API-CR1: Simplified JSON format — polymorphic serialization removed
    // because AIPMessage is now a plain data class with MsgType enum.
    private val jsonFormat = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    // CRITICAL-FIX: HttpClient is lazy-created so disconnect() can reset without
    // killing the client. Only dispose() permanently closes it.
    private val client by lazy {
        HttpClient(OkHttp) {
            // 这里原先有一段证书固定(certificate pinning),钉的是 "galaxy.ufo.ai" ——
            // 一个本系统从不连的域名,pin 值也是空串(于是整段自动跳过)。设备只拨
            // 内网地址:局域网 IP、tailnet 的 100.x.y.z,那条路的加密与身份由 WireGuard
            // 负责。一段永远不生效、生效了也钉错对象的安全代码,只会让读代码的人以为
            // "这里有 TLS 保护",所以删掉。
            install(WebSockets)
            install(ContentNegotiation) { json(jsonFormat) }
            install(Logging) {
                logger = Logger.DEFAULT
                level = if (BuildConfig.DEBUG) LogLevel.INFO else LogLevel.NONE
            }
            install(HttpTimeout) {
                requestTimeoutMillis = 15000
                connectTimeoutMillis = 10000
            }
        }
    }

    private var _session: DefaultClientWebSocketSession? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    private val messageId = AtomicInteger(0)
    private val connectMutex = Mutex()
    private var isDisposed = false

    // PR-RECONNECT-UNIFIED: Use shared ReconnectionConfig constants.
    // Heartbeat: track last pong time for timeout detection (thread-safe)
    private val lastPongTimeMs = AtomicLong(0L)
    private val pongTimeoutMs = ReconnectionConfig.HEARTBEAT_TIMEOUT_MS // 10s pong timeout (unified)

    // Reconnect: exponential backoff state (unified with Android).
    // ROUND-2-FIX: zero-based attempt counter instead of a delay field. The old
    // delay field only ever grew inside scheduleReconnect's inner catch — but
    // connect() swallows its own exceptions and reschedules internally, so that
    // catch never ran and every retry was pinned at a constant ~10s forever
    // (no exponential backoff, no cap). Reset to 0 on TCP connect and auth_ok.
    private var reconnectAttempt = 0

    // PR-CR1: AtomicBoolean (not ThreadLocal) for coroutine-safe routing loop detection.
    // ThreadLocal is unreliable in coroutines ( Dispatchers.IO thread migration ).
    private val _isRouting = java.util.concurrent.atomic.AtomicBoolean(false)

    private val _connectionState = MutableStateFlow(AIPConnectionState.DISCONNECTED)
    val connectionState: StateFlow<AIPConnectionState> = _connectionState.asStateFlow()

    private val _messages = MutableSharedFlow<AIPMessage>(extraBufferCapacity = 64)
    val messages: SharedFlow<AIPMessage> = _messages.asSharedFlow()

    /**
     * ROUND-3-FIX: guaranteed delivery to upstream observers.
     * `_messages` is a MutableSharedFlow(extraBufferCapacity = 64) and every producer
     * used tryEmit(), which DROPS the value (returns false) when the 64-slot buffer is
     * momentarily full — e.g. a burst of state_event/task_progress frames arriving while
     * the single collector is briefly blocked on a binder call (startForegroundService /
     * Vibrator). A dropped DECISION_REQUEST means the HITL loop waits on a human who was
     * never shown the decision. Fall back to a suspending emit so nothing is silently lost.
     */
    private fun emitMessage(msg: AIPMessage) {
        if (_messages.tryEmit(msg)) return
        scope.launch {
            try {
                _messages.emit(msg)
            } catch (e: CancellationException) {
                // scope disposed — nothing more to do
            } catch (e: Exception) {
                Log.w(GalaxyWearApplication.TAG, "emitMessage fallback failed: ${e.message}")
            }
        }
    }

    private var serverUrl: String = ""
    private var token: String = ""
    private var deviceId: String = ""

    /**
     * 此刻真做得了的动作(看传感器与权限),登记时报给网关。由 Application 设;没设时只报不依赖传感器的那几个。
     */
    @Volatile
    var memberActions: () -> List<String> = { WatchMember.reportable { false } }

    /** 一次重连要去的地方和要用的令牌。 */
    data class Attempt(val url: String, val token: String)

    /**
     * 每次自己重连之前问一次:这回连哪个地址、用哪枚令牌。由 Application 设;没设(或返回 null)就沿用上一次的。
     *
     * 此前一直拿断线前那两样重试:令牌早在别处续过了,这里还用旧的,网关不认,手表就此停在 ERROR;人已经出了门,
     * 这里还在拨家里的局域网地址。
     */
    @Volatile
    var nextAttempt: (suspend () -> Attempt?)? = null

    /** 网关明确不认手里的令牌(自动重连随之停下)。由 Application 设,据此提示重新配对。 */
    @Volatile
    var onAuthRejected: (reason: String) -> Unit = {}

    /** 心跳回执里智能体说它现在怎么连。由 Application 设。 */
    @Volatile
    var onWayIn: (payload: JsonObject) -> Unit = {}

    /** 表上有、此刻做不了的动作 → 原因(进设备自述的 `unavailable`)。由 Application 设。 */
    @Volatile
    var memberUnavailable: () -> Map<String, String> = { emptyMap() }

    private fun capabilityReport(nowMs: Long) = WatchMember.capabilityReportFrame(
        deviceId = deviceId,
        nowMs = nowMs,
        actions = memberActions(),
        unavailable = memberUnavailable(),
        deviceName = android.os.Build.MODEL.orEmpty(),
    )

    // -----------------------------------------------------------------
    // Lifecycle
    // -----------------------------------------------------------------

    suspend fun connect(url: String, authToken: String, devId: String) {
        connectMutex.withLock {
            if (isDisposed) {
                Log.w(GalaxyWearApplication.TAG, "AIPClient already disposed")
                return
            }

            // Guard against concurrent connect
            if (_connectionState.value == AIPConnectionState.CONNECTED ||
                _connectionState.value == AIPConnectionState.AUTHENTICATED ||
                _connectionState.value == AIPConnectionState.CONNECTING
            ) {
                Log.d(GalaxyWearApplication.TAG, "Connection already in progress or established")
                return
            }

            serverUrl = url
            token = authToken
            deviceId = devId
            _connectionState.value = AIPConnectionState.CONNECTING
        }

        try {
            var wsUrl = AipPureLogic.normalizeScheme(url)

            // 明文只许对内网地址说(与手机同一份判定,见 shared-protocol 的
            // CleartextPolicy)。系统层的 network_security_config 已放开明文 —— 它不认
            // 网段,原先的白名单把真实的局域网地址和 tailnet 地址全拦了 —— 所以"不许拿
            // 明文连公网"这条在这里守。自动发现的候选已在 ConnectionPathPlanner 里过滤过,
            // 这里拦的是设置页手填的那一个。
            require(com.ufo.galaxy.shared.protocol.CleartextPolicy.isPermitted(wsUrl)) {
                "明文 ws:// 只能连内网地址(局域网 / tailnet / *.local):$wsUrl"
            }

            // Auto-append /ws/device/{deviceId} if path is missing
            wsUrl = buildWsUrl(wsUrl, devId)

            // DUAL-FORMAT: opt-in to MessagePack via query parameter
            if (useBinaryFormat) {
                wsUrl = wsUrl + if (wsUrl.contains("?")) "&format=msgpack" else "?format=msgpack"
            }

            client.webSocket({
                url(wsUrl)
                header("Authorization", "Bearer $authToken")  // HTTP Bearer token auth
                header("X-Device-ID", devId)                  // Device identification
            }) {
                connectMutex.withLock {
                    // FIX: Only guard against disposed state. When WebSocket connects
                    // successfully, always set CONNECTED even if previous state was ERROR.
                    if (isDisposed) return@withLock
                    _session = this
                    _connectionState.value = AIPConnectionState.CONNECTED
                }
                if (isDisposed) return@webSocket

                Log.i(GalaxyWearApplication.TAG, "WebSocket connected: $wsUrl")

                // Reset reconnect backoff on successful connection (unified initial delay)
                reconnectAttempt = 0

                // PR-AUTH-UNIFIED: Send canonical AuthMessage (shared with Android).
                // The HTTP Authorization header is retained as a compatibility fallback
                // for legacy gateways; the WebSocket auth message is the canonical auth path.
                try {
                    val authMsg = AuthMessage(
                        token = token,
                        deviceId = deviceId,
                        deviceType = AuthMessage.DEVICE_TYPE_WEAROS,
                        protocolVersion = "3.0"
                    )
                    sendJson(AIPMessage(
                        type = MsgType.AUTH,
                        payload = jsonFormat.encodeToJsonElement(AuthMessage.serializer(), authMsg),
                        deviceId = deviceId,
                        traceId = "auth_${System.currentTimeMillis()}"
                    ))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(GalaxyWearApplication.TAG, "Auth send failed: ${e.message}")
                    return@webSocket
                }

                // AUTH-WATCHDOG: if the gateway completes the WS upgrade but never
                // answers auth_ok/auth_failed, the heartbeat is not running yet and
                // the session would hang forever. Close it so the reconnect logic
                // (finally-block below) can take over.
                val authWatchdogJob = scope.launch {
                    delay(AUTH_TIMEOUT_MS)
                    if (!isDisposed && _connectionState.value != AIPConnectionState.AUTHENTICATED) {
                        Log.w(GalaxyWearApplication.TAG, "Auth timeout after ${AUTH_TIMEOUT_MS}ms — closing session")
                        runCatching { close(CloseReason(CloseReason.Codes.NORMAL, "auth timeout")) }
                    }
                }

                // Listen for messages
                try {
                    for (frame in incoming) {
                        if (isDisposed) break
                        // ROUND-4-FIX(跨仓契约错读): 心跳活性不能只认 "pong"。
                        // 本端心跳发的是 AIP JSON {"type":"ping"},而 V2 网关把
                        // PING 委派给 android_bridge 后按"graceful no-op"处理
                        // (android_bridge: "ACK/PING need no handler"),整个网关
                        // 从不下发 "pong";"heartbeat_ack" 也只回给 heartbeat/
                        // agent_ping 类型。于是 lastPongTimeMs 自 startHeartbeat()
                        // 起从不更新,interval+timeout(默认 30s)后 pong-timeout
                        // 分支必然误判"链路已死"——关闭健康会话并重连,循环往复,
                        // 形成每 ~30s 一次的重连风暴。任何入站帧都证明链路活着,
                        // 故在此按"收到即活"更新;真正的死链(无任何帧到达)仍会
                        // 被 pong-timeout 正确捕获。
                        lastPongTimeMs.set(System.currentTimeMillis())
                        when (frame) {
                            is Frame.Text -> {
                                // P2-FIX: Enforce maximum message size for text frames too
                                val textBytes = frame.data.size
                                if (textBytes > MAX_MESSAGE_SIZE) {
                                    Log.w(GalaxyWearApplication.TAG, "Text message too large: $textBytes bytes, max=$MAX_MESSAGE_SIZE")
                                    close(CloseReason(CloseReason.Codes.TOO_BIG, "Message exceeds maximum size"))
                                    break
                                }
                                handleMessage(frame.readText())
                            }
                            is Frame.Binary -> {
                                // P2-FIX: Enforce maximum message size to prevent OOM on malicious payloads
                                if (frame.data.size > MAX_MESSAGE_SIZE) {
                                    Log.w(GalaxyWearApplication.TAG, "Message too large: ${frame.data.size} bytes, max=$MAX_MESSAGE_SIZE")
                                    close(CloseReason(CloseReason.Codes.TOO_BIG, "Message exceeds maximum size"))
                                    break
                                }
                                // DUAL-FORMAT: handle MessagePack binary frames
                                // C4: Try MessagePack first, then fall back to UTF-8 text
                                val unpacked = unpackMsgpack(frame.data)
                                if (unpacked != null) {
                                    handleMessage(unpacked)
                                } else {
                                    try {
                                        // K2-FIX(257): readText() 是 Frame.Text 的扩展,不能用于 Frame.Binary。
                                        // 此处是 MessagePack 解包失败后的 UTF-8 文本回退,直接对字节解码。
                                        val rawText = frame.data.decodeToString()
                                        handleMessage(rawText)
                                    } catch (e: Exception) {
                                        Log.w(GalaxyWearApplication.TAG, "Failed to parse binary frame: ${e.message}")
                                    }
                                }
                            }
                            is Frame.Close -> {
                                val reason = frame.readReason()
                                Log.w(GalaxyWearApplication.TAG, "WebSocket closed: ${reason?.message}")
                                break
                            }
                            is Frame.Ping -> outgoing.send(Frame.Pong(frame.data))
                            is Frame.Pong -> {
                                // Heartbeat: record pong receipt time
                                lastPongTimeMs.set(System.currentTimeMillis())
                            }
                            else -> {}
                        }
                    }
                } catch (e: CancellationException) {
                    Log.d(GalaxyWearApplication.TAG, "WebSocket receive cancelled")
                    throw e
                } catch (e: Exception) {
                    Log.e(GalaxyWearApplication.TAG, "WebSocket receive error: ${e.message}")
                } finally {
                    authWatchdogJob.cancel()
                }
            }
        } catch (e: CancellationException) {
            Log.d(GalaxyWearApplication.TAG, "Connection cancelled")
            throw e
        } catch (e: Exception) {
            Log.e(GalaxyWearApplication.TAG, "WebSocket error: ${e.message}")
            val current = _connectionState.value
            if (current != AIPConnectionState.DISCONNECTED) {
                _connectionState.value = AIPConnectionState.ERROR
            }
            scheduleReconnect()
        } finally {
            heartbeatJob?.cancel()
            conversationRecorder?.connectionLost()
            val endedHealthySession = connectMutex.withLock {
                _session = null
                val current = _connectionState.value
                if (current == AIPConnectionState.CONNECTED ||
                    current == AIPConnectionState.AUTHENTICATED ||
                    current == AIPConnectionState.CONNECTING
                ) {
                    _connectionState.value = AIPConnectionState.DISCONNECTED
                }
                // A session that reached CONNECTED/AUTHENTICATED and ends here
                // WITHOUT an exception (no catch ran) and WITHOUT a user
                // disconnect (those set DISCONNECTED first) means the server
                // closed a healthy connection cleanly.
                current == AIPConnectionState.CONNECTED || current == AIPConnectionState.AUTHENTICATED
            }
            // RECONNECT-FIX: auto-reconnect after a server-initiated close of a
            // healthy session; otherwise the watch silently stayed offline until
            // the next network change. user disconnect()/dispose() never reaches
            // this branch (state is DISCONNECTED / isDisposed by then).
            if (endedHealthySession && !isDisposed) {
                scheduleReconnect()
            }
        }
    }

    /** 人在等着用:失败次数从头算,接下来几次又快起来。 */
    fun hurryReconnect() {
        reconnectAttempt = 0
    }

    suspend fun disconnect() {
        connectMutex.withLock {
            reconnectJob?.cancel()
            heartbeatJob?.cancel()
            _session?.close()
            _session = null
            _connectionState.value = AIPConnectionState.DISCONNECTED
            // CRITICAL-FIX: Do NOT close HttpClient here — it's lazy-created and
            // must survive disconnect() so connect() can be called again.
            // Only dispose() permanently closes the client.
            // SECURITY: Clear sensitive credentials from memory
            serverUrl = ""
            token = ""
            deviceId = ""
        }
    }

    // PR-AIP-UNIFIED-WEAR: GatewayClient implementation for unified transport.
    override fun isConnected(): Boolean {
        return _connectionState.value == AIPConnectionState.CONNECTED ||
               _connectionState.value == AIPConnectionState.AUTHENTICATED
    }

    override fun sendJson(json: String): Boolean {
        // If already inside a TransportManager routing chain, break the loop by
        // sending directly via WebSocket instead of routing back to TransportManager.
        if (_isRouting.get()) {
            return try {
                val msg = jsonFormat.decodeFromString(AIPMessage.serializer(), json)
                // CRITICAL-FIX: Use scope.launch (not runBlocking) to avoid blocking IO thread.
                // GatewayClient.sendJson is a fire-and-forget API; Boolean indicates acceptance.
                scope.launch {
                    runCatching { sendJson(msg) }
                        .onFailure { ex ->
                            Log.w(GalaxyWearApplication.TAG, "Direct WS send failed in routing break: ${ex.message}")
                        }
                }
                true
            } catch (e: Exception) {
                Log.w(GalaxyWearApplication.TAG, "Routing-break send failed: ${e.message}")
                false
            }
        }

        return try {
            val msg = jsonFormat.decodeFromString(AIPMessage.serializer(), json)
            _isRouting.set(true)
            try {
                // CRITICAL-FIX: Use scope.launch instead of runBlocking(scope.coroutineContext)
                // to avoid blocking Dispatchers.IO threads. GatewayClient.sendJson is a
                // fire-and-forget API; the Boolean return indicates message was accepted
                // for delivery, not delivery confirmation.
                scope.launch {
                    runCatching {
                        kotlinx.coroutines.withTimeout(5000) {
                            sendJson(msg)
                        }
                    }.onFailure { ex ->
                        Log.w(GalaxyWearApplication.TAG, "GatewayClient.sendJson send failed: ${ex.message}")
                    }
                }
                true
            } finally {
                _isRouting.set(false)
            }
        } catch (e: CancellationException) {
            Log.w(GalaxyWearApplication.TAG, "GatewayClient.sendJson cancelled: scope inactive")
            false
        } catch (e: Exception) {
            Log.w(GalaxyWearApplication.TAG, "GatewayClient.sendJson failed: ${e.message}")
            false
        }
    }

    fun dispose() {
        // Non-blocking dispose for Activity.onDestroy
        isDisposed = true
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        if (scope.isActive) {
            scope.launch {
                disconnect()
                runCatching { client.close() }
            }
        } else {
            // Scope already cancelled, force cleanup synchronously
            runCatching {
                // K2-FIX(396): WebSocketSession.close() 是 suspend,此处 scope 已取消无法启动协程。
                // WebSocketSession 实现了 CoroutineScope,用非挂起的 cancel() 强制终止会话即可。
                _session?.cancel()
                _session = null
                serverUrl = ""
                token = ""
                deviceId = ""
                client.close()
            }
        }
    }

    // -----------------------------------------------------------------
    // Messaging
    // -----------------------------------------------------------------

    // X-API-CR1: Command now uses data class with MsgType + JsonObject payload
    suspend fun sendCommand(
        command: String,
        payload: JsonObject? = null,
        /** 调用方指定的相关 id;留空时内部生成。语音提问要指定,回复靠它认领。 */
        correlationId: String = "",
    ) {
        val cmdPayload = buildJsonObject {
            put("id", messageId.incrementAndGet())
            put("command", command)
            if (payload != null) {
                put("payload", payload)
            }
        }
        val msg = AIPMessage(
            type = MsgType.COMMAND,
            payload = cmdPayload,
            deviceId = deviceId,
            correlationId = correlationId.ifBlank { "cmd_${messageId.get()}" }
        )
        sendJson(msg)
    }

    /**
     * 把一句话交给智能体。
     *
     * @param sessionId 这句话接着哪条对话说。回复智能体发来的消息时,传那条消息带的
     *   `conversation_id` —— 否则这句话落进手表自己的对话,智能体那条会话里看不到你的回复。
     *   留空 = 手表自己的对话(网关按设备另起一条,同一块表跨句续得上)。
     */
    suspend fun sendVoiceQuery(transcript: String, sessionId: String = "") {
        // 自己造 correlationId 而不是让 sendCommand 内部生成:回复回来时要靠它认领。
        // command_result 同时也是**设备命令**的结果,不配对就无从分辨哪条是对话。
        // 断过线后还要凭它在电脑的对话里认回答,所以重开 App 也不能重号。
        val correlationId = "say_${java.util.UUID.randomUUID()}"
        conversationRecorder?.recordUserQuery(transcript, correlationId = correlationId, conversationId = sessionId)
        try {
            sendCommand(
                "voice_query",
                AipPureLogic.voiceQueryPayload(transcript, sessionId),
                correlationId = correlationId,
            )
        } catch (e: Exception) {
            conversationRecorder?.withdraw(correlationId) // 没发出去的话不留在会话里装作说过
            throw e
        }
    }

    /** 问了电脑、在等答案的那些:相关 id → 等着的人。 */
    private val waitingForAnswer = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<JsonObject>>()

    /** 向电脑要一样东西(不是说给智能体听的话,不进对话)。回包的 `data` 交给 [answer]。 */
    suspend fun ask(command: String, payload: JsonObject, answer: kotlinx.coroutines.CompletableDeferred<JsonObject>) {
        val correlationId = "ask_${messageId.incrementAndGet()}"
        waitingForAnswer[correlationId] = answer
        answer.invokeOnCompletion { waitingForAnswer.remove(correlationId) }
        sendCommand(command, payload, correlationId = correlationId)
    }

    /** 取电脑上那条对话的最近几句,回来就并进会话。没连着就算了,连上时会再取。 */
    suspend fun syncConversation() {
        if (_connectionState.value != AIPConnectionState.AUTHENTICATED) return
        try {
            sendCommand("conversation_recent", correlationId = "recent_${messageId.incrementAndGet()}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(GalaxyWearApplication.TAG, "没取到电脑上的对话: ${e.message}")
        }
    }

    /**
     * 上报这块表此刻的状态(心跳帧的 `payload.state`,V2 `core/device_state.py` 读),
     * 可打扰性也在里面 —— 手表回答"现在能不能打扰他",而**不**交出身体数据。
     *
     * 状态由 [com.galaxy.wear.sensing.WatchState] 拼,只有 `DeviceState` 那几个键(`WatchStateTest` 钉死);
     * 心率/加速度/静息基线这些原始信号只在手表本地参与运算,不经过这条路。
     */
    suspend fun sendState(state: DeviceState, timestampMs: Long = System.currentTimeMillis()) {
        sendRawJson(WatchMember.stateFrame(deviceId, state.toJson(), timestampMs))
    }

    /** 请智能体在电脑上打开登录页。 */
    suspend fun sendSignIn(url: String) = sendRawJson(WatchMember.signInFrame(deviceId, url, System.currentTimeMillis()))

    /**
     * 向网关登记这块表并报告它能替智能体做的动作。失败不致命(连接还在,只是智能体暂时看不见这块表),
     * 记日志,下次重连再来。
     */
    private suspend fun registerAsMember() {
        val now = System.currentTimeMillis()
        try {
            sendRawJson(
                WatchMember.registerFrame(
                    deviceId = deviceId,
                    token = token,
                    deviceName = android.os.Build.MODEL ?: "Wear OS",
                    appVersion = BuildConfig.VERSION_NAME,
                    nowMs = now,
                ),
            )
            sendRawJson(capabilityReport(now))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(GalaxyWearApplication.TAG, "成员登记没发出去(下次重连再试): ${e.message}")
        }
    }

    /**
     * 能做的动作变了(用户给了 / 收回了心率、计步权限)就重报一次,智能体那边的设备卡跟着变。
     * 还没认证就不报 —— 认证通过时本来就会报。
     */
    suspend fun refreshCapabilityReport() {
        if (_connectionState.value != AIPConnectionState.AUTHENTICATED) return
        try {
            sendRawJson(capabilityReport(System.currentTimeMillis()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(GalaxyWearApplication.TAG, "重报能力没发出去(下次重连再报): ${e.message}")
        }
    }

    /** 回话:智能体下发的动作执行完了(或没能执行)。按 `command_id` 回,网关据此唤醒等待。 */
    suspend fun sendCommandResult(commandId: String, success: Boolean, data: JsonObject, error: String?) {
        sendRawJson(WatchMember.commandResultFrame(deviceId, commandId, success, data, error, System.currentTimeMillis()))
    }

    /**
     * HUMAN-INPUT: 发送人类决策回复到 Galaxy Mesh 网络。
     *
     * 当用户在决策通知上选择选项、语音输入或在 DecisionScreen 中操作时，
     * 调用此方法将人类输入发送到后端 OpenClawd 认知闭环。
     *
     * @param decisionId 决策唯一标识
     * @param selectedOption 用户选择的选项 ID（可为 null）
     * @param voiceInput 语音输入文本（可为 null）
     */
    suspend fun sendHumanInput(
        decisionId: String,
        selectedOption: String? = null,
        voiceInput: String? = null,
    ) {
        sendCommand("human_input", buildJsonObject {
            put("decision_id", decisionId)
            selectedOption?.let { put("selected_option", it) }
            voiceInput?.let { put("voice_input", it) }
            put("device", "wear_os")
            put("timestamp", System.currentTimeMillis())
        })
    }


    // -----------------------------------------------------------------
    // Internal
    // -----------------------------------------------------------------

    // X-API-CR1 + X-DATA-CR1: Handle incoming messages using unified data class format.
    // Messages from Android/Gateway may carry string type values; map them to MsgType enum.
    private fun handleMessage(raw: String) {
        try {
            val json = jsonFormat.parseToJsonElement(raw).jsonObject
            // Try MsgType enum first (new unified format), fall back to raw string
            val typeStr = json["type"]?.jsonPrimitive?.content ?: "unknown"
            val msgType = MsgType.fromValue(typeStr)

            // Route by string type for maximum compatibility with both old and new formats
            when (typeStr) {
                "auth_ok" -> {
                    _connectionState.value = AIPConnectionState.AUTHENTICATED
                    // Reset backoff on successful auth
                    reconnectAttempt = 0
                    startHeartbeat()
                    // 认证通过后向网关登记并报能力:智能体靠这个才知道有这块表、能让它做什么。
                    // 每次(重)连都发 —— 网关那边的登记随连接而来,断开即作废。
                    scope.launch {
                        registerAsMember()
                        syncConversation()
                    }
                }
                "heartbeat_ack" -> (json["payload"] as? JsonObject)?.let(onWayIn)
                "device_register_ack" -> {
                    // 登记失败不会让连接断掉,但智能体会因此看不见这块表 —— 必须留一行能查的日志。
                    if (json["success"]?.jsonPrimitive?.booleanOrNull == false) {
                        Log.w(
                            GalaxyWearApplication.TAG,
                            "网关拒绝了手表登记: ${json["message"]?.jsonPrimitive?.contentOrNull} " +
                                "(${json["error_code"]?.jsonPrimitive?.contentOrNull})",
                        )
                    }
                }
                "command" -> {
                    // 智能体经 devices__invoke 下发给手表的动作(V2 UnifiedConnectionManager.send_command_and_wait:
                    // {type:"command", command_id, command, params})。整帧上抛,由 Application 执行并
                    // 回同一个 command_id 的 command_result;网关默认只等 15 秒。
                    emitMessage(AIPMessage(type = MsgType.COMMAND, payload = json, deviceId = deviceId))
                }
                "auth_failed", "auth_invalid" -> {
                    val reason = json["reason"]?.jsonPrimitive?.contentOrNull ?: typeStr
                    Log.e(GalaxyWearApplication.TAG, "Gateway rejected the token: $reason")
                    _connectionState.value = AIPConnectionState.ERROR
                    onAuthRejected(reason)
                }
                "command_result" -> {
                    // X-DATA-CR1: Emit unified AIPMessage data class with COMMAND_RESULT type
                    val resultPayload = buildJsonObject {
                        put("id", json["id"] ?: JsonPrimitive(0))
                        put("success", json["success"] ?: JsonPrimitive(false))
                        put("data", json["data"] ?: JsonNull)
                    }
                    val resultCorrelationId = json["correlation_id"]?.jsonPrimitive?.content ?: ""
                    // 服务端把语音回复的正文放在 data.text(兼容 data.response)。
                    // 只有能和先前的提问配上对的才算对话内容 —— 配不上的是设备命令结果。
                    val data = json["data"] as? JsonObject
                    waitingForAnswer[resultCorrelationId]?.let {
                        it.complete(data ?: JsonObject(emptyMap()))
                        return
                    }
                    AipPureLogic.recentLines(data)?.let { lines ->
                        conversationRecorder?.mergeFromCenter(lines)
                        return
                    }
                    conversationRecorder?.let { rec ->
                        val replyText = data?.get("text")?.jsonPrimitive?.contentOrNull
                            ?: data?.get("response")?.jsonPrimitive?.contentOrNull
                            ?: ""
                        val error = data?.get("error")?.jsonPrimitive?.contentOrNull ?: "没有给回答"
                        rec.recordCommandResult(resultCorrelationId, replyText, error)
                    }
                    emitMessage(AIPMessage(
                        type = MsgType.COMMAND_RESULT,
                        payload = resultPayload,
                        deviceId = deviceId,
                        correlationId = resultCorrelationId
                    ))
                }
                "agent_message" -> {
                    // 智能体主动发来的一条消息 —— 不回答任何提问,那正是这条协议
                    // 类型存在的理由(见 v2 galaxy_gateway/protocol/aip_v3.AGENT_MESSAGE)。
                    val text = json["text"]?.jsonPrimitive?.contentOrNull
                        ?: (json["payload"] as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull
                        ?: ""
                    val conversationId = json["conversation_id"]?.jsonPrimitive?.contentOrNull
                        ?: (json["payload"] as? JsonObject)?.get("conversation_id")?.jsonPrimitive?.contentOrNull
                        ?: ""
                    // 标题原先在这里被丢掉了:下游通知读 payload["title"],而这里重新拼的
                    // payload 里没有它 —— 智能体给的标题永远显示不出来。
                    val title = json["title"]?.jsonPrimitive?.contentOrNull
                        ?: (json["payload"] as? JsonObject)?.get("title")?.jsonPrimitive?.contentOrNull
                        ?: ""
                    // 用服务端给的 message_id 去重:断线补发才不会记成两条、弹两次通知。
                    val serverId = json["message_id"]?.jsonPrimitive?.contentOrNull ?: ""
                    // 协议里的 reply_expected:只有它为真,通知上才给回复入口。原先这里没往上带,
                    // 于是智能体说「我在等你回话」,手表上却永远没有回复框。
                    val replyExpected = json["reply_expected"]?.jsonPrimitive?.booleanOrNull
                        ?: (json["payload"] as? JsonObject)?.get("reply_expected")?.jsonPrimitive?.booleanOrNull
                        ?: false
                    val recorded = conversationRecorder?.recordAgentMessage(
                        text = text,
                        conversationId = conversationId,
                        messageId = serverId,
                    )
                    // 只有**真的记进去了**才往上抛(去重掉的那条不该再弹一次通知)。
                    if (recorded != null) {
                        emitMessage(AIPMessage(
                            type = MsgType.AGENT_MESSAGE,
                            payload = buildJsonObject {
                                put("text", recorded.text)
                                put("title", title)
                                put("conversation_id", recorded.conversationId)
                                put("message_id", recorded.id)
                                put("reply_expected", replyExpected)
                            },
                            deviceId = deviceId,
                        ))
                    }
                }
                "event" -> {
                    // X-DATA-CR1: Emit unified AIPMessage data class with EVENT type
                    val eventPayload = buildJsonObject {
                        put("event", json["event"]?.jsonPrimitive?.content ?: "")
                        put("data", json["data"] ?: JsonObject(emptyMap()))
                    }
                    emitMessage(AIPMessage(
                        type = MsgType.EVENT,
                        payload = eventPayload,
                        deviceId = deviceId
                    ))
                }
                "pong" -> {
                    // Heartbeat: record pong receipt time for timeout detection
                    lastPongTimeMs.set(System.currentTimeMillis())
                }
                "takeover_request" -> {
                    // 诚实拒绝(相对主体原则:设备如实申报自己做不到的事)。
                    // Wear 没有执行运行时,不能接管任务;裸 ack 只表示"收到",
                    // 中心的 takeover 协调器等的是带 accepted 裁决的
                    // takeover_response——不给裁决它只能挂到超时。
                    val reqPayload = json["payload"]?.jsonObject
                    val declinePayload = buildJsonObject {
                        put("takeover_id", reqPayload?.get("takeover_id") ?: JsonPrimitive(""))
                        put("session_id", reqPayload?.get("session_id") ?: JsonPrimitive(""))
                        put("task_id", reqPayload?.get("task_id") ?: JsonPrimitive(""))
                        put("trace_id", reqPayload?.get("trace_id") ?: (json["trace_id"] ?: JsonPrimitive("")))
                        put("accepted", JsonPrimitive(false))
                        put("reason", JsonPrimitive("wearos_no_execution_runtime"))
                        put("device", JsonPrimitive("wear_os"))
                    }
                    scope.launch {
                        sendJson(AIPMessage(
                            type = MsgType.TAKEOVER_RESPONSE,
                            payload = declinePayload,
                            deviceId = deviceId,
                            correlationId = json["correlation_id"]?.jsonPrimitive?.content ?: ""
                        ))
                    }
                    Log.i(GalaxyWearApplication.TAG, "takeover_request declined honestly (no execution runtime)")
                }
                "handoff_envelope_v2" -> {
                    // 诚实终局失败:handoff 派发方等的是终局 result/failure。
                    // 带 PR-46 跨仓 schema 门要求的双版本字段,否则终局上行会
                    // 在中心的 canonical 真相链之前被 REJECT。
                    val hoPayload = json["payload"]?.jsonObject
                    val failurePayload = buildJsonObject {
                        put("handoff_id", hoPayload?.get("handoff_id") ?: JsonPrimitive(""))
                        put("task_id", hoPayload?.get("task_id") ?: JsonPrimitive(""))
                        put("trace_id", hoPayload?.get("trace_id") ?: (json["trace_id"] ?: JsonPrimitive("")))
                        put("response_kind", JsonPrimitive("failure"))
                        put("error", JsonPrimitive("wearos_no_execution_runtime"))
                        put("schema_version", JsonPrimitive("1"))
                        put("completion_closure_contract_version", JsonPrimitive("1"))
                    }
                    scope.launch {
                        sendJson(AIPMessage(
                            type = MsgType.HANDOFF_ENVELOPE_V2_RESULT,
                            payload = failurePayload,
                            deviceId = deviceId,
                            correlationId = json["correlation_id"]?.jsonPrimitive?.content ?: ""
                        ))
                    }
                    Log.i(GalaxyWearApplication.TAG, "handoff_envelope_v2 declined honestly (terminal failure sent)")
                }
                // LOW-FIX (Cross-repo): Minimal-compat handling for advanced message types.
                // Wear OS acknowledges receipt of advanced types to maintain protocol
                // compatibility with Android/Gateway without full processing.
                // (takeover_request / handoff_envelope_v2 已上移为诚实拒绝分支。)
                "device_register", "capability_report", "heartbeat",
                "diagnostics_payload", "device_state_snapshot",
                "takeover_response", "operator_action_request",
                "relay", "wake_event", "broadcast", "ack" -> {
                    if (msgType != null && MsgType.ACK_ON_RECEIPT_TYPES.contains(msgType)) {
                        // Send minimal ack for types that require acknowledgement
                        try {
                            val ackPayload = buildJsonObject {
                                put("ack_type", typeStr)
                                put("device", "wear_os")
                            }
                            scope.launch {
                                sendJson(AIPMessage(
                                    type = MsgType.ACK,
                                    payload = ackPayload,
                                    deviceId = deviceId,
                                    correlationId = json["correlation_id"]?.jsonPrimitive?.content ?: ""
                                ))
                            }
                        } catch (e: Exception) {
                            Log.w(GalaxyWearApplication.TAG, "Failed to send ack for $typeStr: ${e.message}")
                        }
                    }
                    // Emit the message for upstream observers (e.g., logging)
                    if (msgType != null) {
                        emitMessage(AIPMessage(
                            type = msgType,
                            payload = json["payload"] ?: JsonObject(json.toMap()),
                            deviceId = deviceId,
                            correlationId = json["correlation_id"]?.jsonPrimitive?.content ?: ""
                        ))
                    }
                }
                "liquid_event" -> {
                    // LIQUID-ISLAND: 灵动岛式消息
                    // X-DATA-CR1: Emit unified AIPMessage data class with LIQUID_EVENT type
                    val liquid = json["liquid"]?.jsonObject
                    if (liquid != null) {
                        val liquidPayload = buildJsonObject {
                            put("msg_type", liquid["msg_type"]?.jsonPrimitive?.content ?: "")
                            put("content", liquid)
                        }
                        emitMessage(AIPMessage(
                            type = MsgType.LIQUID_EVENT,
                            payload = liquidPayload,
                            deviceId = deviceId
                        ))
                    }
                }
                "decision_request" -> {
                    // HITL: V2 asks the human to choose. Emit the payload so the
                    // app observer can raise a decision notification; the reply
                    // returns via human_input (ReplyReceiver → sendCommand).
                    emitMessage(AIPMessage(
                        type = MsgType.DECISION_REQUEST,
                        payload = json["payload"]?.jsonObject ?: JsonObject(emptyMap()),
                        deviceId = deviceId,
                        correlationId = json["correlation_id"]?.jsonPrimitive?.content ?: ""
                    ))
                }
                else -> {
                    // X-API-CR1: Handle any other known MsgType enum values
                    if (msgType != null) {
                        emitMessage(AIPMessage(
                            type = msgType,
                            payload = json["payload"] ?: JsonObject(json.toMap()),
                            deviceId = deviceId,
                            correlationId = json["correlation_id"]?.jsonPrimitive?.content
                                ?: json["correlationId"]?.jsonPrimitive?.content ?: ""
                        ))
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(GalaxyWearApplication.TAG, "Failed to parse message: ${e.message}")
        }
    }

    /**
     * P2-FIX: Dynamic heartbeat interval based on device power state.
     * PR-RECONNECT-UNIFIED: Normal interval aligned with Android via ReconnectionConfig.
     * Extends interval in Doze mode (60s) and Power Save mode (40s) to reduce battery drain.
     */
    private fun getHeartbeatIntervalMs(): Long {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return when {
            powerManager?.isDeviceIdleMode == true -> 60000L // Doze: 60s
            powerManager?.isPowerSaveMode == true -> 40000L  // Power Save: 40s
            else -> ReconnectionConfig.HEARTBEAT_INTERVAL_MS // Normal: 20s (unified)
        }
    }

    private fun startHeartbeat() {
        // Cancel existing first
        heartbeatJob?.cancel()
        lastPongTimeMs.set(System.currentTimeMillis())
        heartbeatJob = scope.launch {
            while (isActive && !isDisposed) {
                val heartbeatIntervalMs = getHeartbeatIntervalMs() // P2-FIX: dynamic interval
                delay(heartbeatIntervalMs)
                if (!isActive || isDisposed) break
                try {
                    val session = _session
                    if (session == null || session.outgoing.isClosedForSend) {
                        Log.w(GalaxyWearApplication.TAG, "Heartbeat: session closed, stopping")
                        break
                    }

                    // Check pong timeout before sending next ping
                    val timeSinceLastPong = System.currentTimeMillis() - lastPongTimeMs.get()
                    if (timeSinceLastPong > heartbeatIntervalMs + pongTimeoutMs) { // interval + timeout grace
                        Log.w(GalaxyWearApplication.TAG, "Heartbeat: pong timeout (${timeSinceLastPong}ms), reconnecting")
                        _connectionState.value = AIPConnectionState.ERROR
                        // ROUND-2-FIX: close the stale session BEFORE reconnecting.
                        // Previously the dead session's receive loop kept running while
                        // the reconnect opened a second WebSocket; when the old session
                        // finally ended, its finally-block nulled the NEW session's
                        // _session reference and clobbered its state to DISCONNECTED.
                        runCatching {
                            session.close(CloseReason(CloseReason.Codes.NORMAL, "pong timeout"))
                        }.onFailure { Log.w(GalaxyWearApplication.TAG, "Heartbeat: stale session close failed: ${it.message}") }
                        scheduleReconnect()
                        break
                    }

                    // X-API-CR1: Use data class with MsgType.PING instead of sealed subtype
                    val pingPayload = buildJsonObject {
                        put("id", messageId.incrementAndGet())
                    }
                    val pingMsg = AIPMessage(
                        type = MsgType.PING,
                        payload = pingPayload,
                        deviceId = deviceId,
                        traceId = "ping_${System.currentTimeMillis()}"
                    )
                    val pingJson = jsonFormat.encodeToString(AIPMessage.serializer(), pingMsg)
                    session.outgoing.send(Frame.Text(pingJson))
                } catch (e: CancellationException) {
                    break
                } catch (e: Exception) {
                    Log.w(GalaxyWearApplication.TAG, "Heartbeat failed: ${e.message}")
                    // ROUND-2-FIX: close the broken session before reconnecting so
                    // its receive loop exits instead of running alongside the new
                    // connection (same double-session corruption as pong timeout).
                    // (session is scoped to the try-block; re-read _session here.)
                    runCatching {
                        _session?.close(CloseReason(CloseReason.Codes.NORMAL, "heartbeat failure"))
                    }.onFailure { Log.w(GalaxyWearApplication.TAG, "Heartbeat: session close failed: ${it.message}") }
                    scheduleReconnect()
                    break
                }
            }
        }
    }

    private fun scheduleReconnect() {
        // Don't schedule if disposed or already reconnecting
        if (isDisposed) return
        // ROUND-2-FIX: never reconnect with cleared credentials. disconnect()
        // blanks serverUrl/token; if an in-flight connect() fails right after a
        // user disconnect, the old code scheduled a reconnect to an empty URL
        // and looped on it forever.
        if (serverUrl.isBlank() || token.isBlank()) {
            Log.w(GalaxyWearApplication.TAG, "Reconnect skipped — no stored credentials (disconnected)")
            return
        }
        reconnectJob?.cancel()

        // ROUND-2-FIX: true exponential backoff — grow the attempt counter on
        // every consecutive failure right here (the previous growth site in the
        // job's catch was unreachable, pinning retries at a constant delay).
        // 0→5s, 1→10s, 2→20s, 30s…, 连着不通就放慢到 5 分钟(见 AipPureLogic.reconnectDelayMs)。
        val attempt = reconnectAttempt
        reconnectAttempt = (reconnectAttempt + 1).coerceAtMost(MAX_BACKOFF_ATTEMPT)
        val actualDelay = AipPureLogic.reconnectDelayMs(attempt)

        reconnectJob = scope.launch {
            var wakeLock: PowerManager.WakeLock? = null
            try {
                Log.i(GalaxyWearApplication.TAG, "Reconnect scheduled in ${actualDelay}ms (attempt ${attempt + 1})")
                // 等的时候让手表睡:以前整段都握着唤醒锁,电脑关一夜,手表就醒一夜。只在真去连的那几秒握着。
                delay(actualDelay)
                wakeLock = try {
                    (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
                        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Galaxy:Reconnect")
                        .apply { setReferenceCounted(false); acquire(CONNECT_AWAKE_MS) }
                } catch (e: Exception) {
                    Log.w(GalaxyWearApplication.TAG, "Failed to acquire wake lock: ${e.message}")
                    null
                }
                if (isDisposed) return@launch
                val current = _connectionState.value
                if (current != AIPConnectionState.AUTHENTICATED && current != AIPConnectionState.CONNECTING) {
                    Log.i(GalaxyWearApplication.TAG, "Attempting reconnect...")
                    try {
                        val id = deviceId
                        val fresh = nextAttempt?.invoke()
                        // 问的这一会儿里人可能已经断开 / 解除配对了
                        if (isDisposed || serverUrl.isBlank()) return@launch
                        connect(fresh?.url ?: serverUrl, fresh?.token ?: token, id)
                    } catch (e: CancellationException) {
                        // Normal shutdown
                    } catch (e: Exception) {
                        // connect() normally handles its own failures and
                        // reschedules via scheduleReconnect(); reaching here is
                        // unexpected — backoff already advanced above.
                        Log.e(GalaxyWearApplication.TAG, "Reconnect failed: ${e.message}")
                    }
                }
            } finally {
                // W14-FIX: Always release wake lock
                wakeLock?.let {
                    try { it.release() } catch (e: Exception) { Log.w(GalaxyWearApplication.TAG, "WakeLock release failed: ${e.message}") }
                }
            }
        }
    }

    private suspend fun sendJson(msg: AIPMessage) {
        sendEncoded(jsonFormat.encodeToString(AIPMessage.serializer(), msg))
    }

    /**
     * 直接发一个 JSON 对象(不经 [AIPMessage] 信封)。
     *
     * 手表作为成员说的几种帧(`device_register` / `capability_report` / `command_result`)的字段位置
     * 由 V2 网关的处理器决定 —— 例如 `command_id` 在顶层 —— 而共享协议的信封没有这个字段,
     * 所以这几种帧直接造 JsonObject(见 [WatchMember])。
     */
    private suspend fun sendRawJson(obj: JsonObject) {
        sendEncoded(jsonFormat.encodeToString(JsonObject.serializer(), obj))
    }

    private suspend fun sendEncoded(json: String) {
        // CRITICAL-FIX: Send directly via WebSocket FIRST to break the infinite loop:
        // sendJson(msg) → transportManager.sendJson() → callback sendJson(json:String) →
        // runBlocking → sendJson(msg) → ... (was causing stack overflow / deadlock)
        // Only if WebSocket is unavailable do we attempt TransportManager as fallback.

        val session = _session
        if (session != null && !session.outgoing.isClosedForSend) {
            // WebSocket is available — send directly
            // DUAL-FORMAT: send as MessagePack binary if opted in
            if (useBinaryFormat) {
                try {
                    val packed = packMsgpack(json)
                    if (packed != null) {
                        session.outgoing.send(Frame.Binary(fin = true, data = packed))
                        return
                    }
                } catch (e: Exception) {
                    Log.w(GalaxyWearApplication.TAG, "Msgpack send failed, falling back to JSON: ${e.message}")
                }
            }
            session.outgoing.send(Frame.Text(json))
            return
        }

        // WebSocket not connected — try TransportManager as fallback
        // Guard: if _isRouting is true, TransportManager called us; don't loop back.
        if (!_isRouting.get()) {
            try {
                val transportManager = AipTransportManager.getInstance()
                if (transportManager.isConnected()) {
                    val sent = transportManager.sendJson(json)
                    if (sent) return // Successfully routed through transportManager
                }
            } catch (e: Exception) {
                Log.d(GalaxyWearApplication.TAG, "TransportManager unavailable: ${e.message}")
            }
        }

        // Nothing worked — report error
        throw IllegalStateException("WebSocket not connected and TransportManager unavailable")
    }

    // -----------------------------------------------------------------
    // DUAL-FORMAT: MessagePack helpers (C4 fix)
    // -----------------------------------------------------------------

    companion object {
        /** P2-FIX: Maximum WebSocket frame size (512KB) to prevent OOM on malicious payloads. */
        const val MAX_MESSAGE_SIZE = 512 * 1024 // 512KB

        // ── 四个纯函数搬去了 AipPureLogic.kt ─────────────────────────────
        //
        // 搬的理由只有一个:**它们本来测不了**。AIPClient 的构造要
        // android.content.Context,而本仓单测工具链只有 JUnit(没有 Robolectric),
        // 造不出 Context —— 于是 URL 拼接、设备列表解析、msgpack 编解码这四段
        // 纯粹的字符串/字节逻辑,跟着一个拿不到的对象一起沉在水下,一条测试都没有。
        //
        // 函数体逐字未改。唯一的差别是**日志挪到了这里**:纯逻辑文件里不许出现
        // android.util.Log,否则它就又只能在 Android 环境里跑了。异常信息没有丢,
        // 靠 onError 回调带出来。
        //
        // 下面这四个名字保持原样,所以本类里原有的调用点一行都不用改。

        internal fun buildWsUrl(baseUrl: String, devId: String): String =
            AipPureLogic.buildWsUrl(baseUrl, devId)

        fun unpackMsgpack(data: ByteArray): String? =
            AipPureLogic.unpackMsgpack(data) { why ->
                Log.w("AIPClient", "Msgpack unpack failed: $why")
            }

        fun packMsgpack(json: String): ByteArray? =
            AipPureLogic.packMsgpack(json) { why ->
                Log.w("AIPClient", "Msgpack pack failed: $why")
            }


        /** Max time to wait for auth_ok after the WS session opens before closing it. */
        const val AUTH_TIMEOUT_MS = 10_000L

        /** Cap on the backoff attempt counter; delay is already capped at 30s by attempt 3. */
        private const val MAX_BACKOFF_ATTEMPT = 8

        /** 去连一次最多让 CPU 醒这么久(TCP 10 秒 + 认证 10 秒)。 */
        private const val CONNECT_AWAKE_MS = 20_000L

    }

    /**
     * 暴露 deviceId 给 DevicesScreen 使用。
     */
    fun getDeviceId(): String = deviceId
}

// -----------------------------------------------------------------
// Data types
// -----------------------------------------------------------------

// AIPConnectionState 搬去了 AIPConnectionState.kt —— 它不碰 Android，
// 单独一个文件才测得到（理由同 AipPureLogic.kt）。

// X-DATA-CR1 → PR-SHARED-ENVELOPE: 本地信封已删除。canonical 信封是
// shared-protocol 的 com.ufo.galaxy.shared.protocol.AipMessage(Android 与 Wear
// 的单一线格式真相源,payloadObject/token/command 等访问器齐备)。typealias 让
// 既有 13 处构造与 serializer() 调用零改动。
typealias AIPMessage = com.ufo.galaxy.shared.protocol.AipMessage
