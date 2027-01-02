package com.galaxy.wear.data

import kotlinx.serialization.json.*

/**
 * AIPClient 里**不碰 Android 的那部分**。
 *
 * 为什么单独一个文件
 * ==================
 * 这四段是纯粹的字符串 / JSON / 字节逻辑,和手表、和 Android 框架都没关系。
 * 但它们原先长在 `AIPClient` 里,而那个类的构造要 `android.content.Context`;
 * 本仓单测工具链只有 `junit:junit` 一个依赖 —— 没有 Robolectric,造不出 Context。
 * 结果是:**整条协议链路 1200 行,测试覆盖 0**,连"末尾斜杠会不会拼出双斜杠"这种
 * 一行就能验的事都没人验过。
 *
 * 所以把它们抬出水面。函数体逐字未改,行为不变。
 *
 * 这个文件里的硬规矩
 * ==================
 * **不许 import android.\*,也不许读任何实例状态。** 一旦破例,它就又只能在
 * Android 环境里跑,上面那些测试会静悄悄地全部失效 —— 文件还在,只是没人能调用。
 * `AIPClientPureLogicTest` 里有一条守卫钉着这条规矩。
 *
 * 日志怎么办
 * ==========
 * 原来 msgpack 编解码失败时会 `Log.w`。日志是 Android 的东西,不能留在这儿,
 * 但异常信息不该丢 —— 所以改成 `onError` 回调,由 `AIPClient` 那边照原样打出来。
 */
internal object AipPureLogic {

    /**
     * 把用户在设置页填的地址整理成 ws:// / wss://。
     *
     * 没写协议时(比如只填了 `192.168.1.23:9000`),原先一律补成 `wss://` —— 而网关
     * 默认说明文(没配证书就不开 TLS),内网地址也拿不到可信证书,于是"照着局域网 IP
     * 填进去"这件最自然的事必然握手失败。现在:内网地址补 `ws://`,其余补 `wss://`。
     * 内网的判据与 [com.ufo.galaxy.shared.protocol.CleartextPolicy] 是同一份。
     */
    internal fun normalizeScheme(url: String): String {
        val u = url.trim()
        return when {
            u.startsWith("ws://") || u.startsWith("wss://") -> u
            u.startsWith("https://") -> "wss://" + u.removePrefix("https://")
            u.startsWith("http://") -> "ws://" + u.removePrefix("http://")
            com.ufo.galaxy.shared.protocol.CleartextPolicy.isPermitted("ws://$u") -> "ws://$u"
            else -> "wss://$u"
        }
    }

    /**
     * Build WebSocket URL with auto-path attachment.
     * W2-FIX: Unified port 9000 across all configurations.
     * W13-FIX: If URL has no /ws path, appends /{API_VERSION}/ws/device/{deviceId}.
     */
    internal fun buildWsUrl(baseUrl: String, devId: String): String {
        val url = if (baseUrl.endsWith("/")) baseUrl.dropLast(1) else baseUrl
        return when {
            url.contains("/ws") -> url  // Already has path, don't modify
            else -> {
                // R5-FIX: Use V2 gateway path without API_VERSION prefix
                "$url/ws/device/$devId"
            }
        }
    }

    /**
     * `voice_query` 命令的内层载荷。
     *
     * `session_id` 只在有值时才带:网关读 `payload.session_id`,空串会被当成「没带」,
     * 但不带比带空串更诚实 —— 老网关可能把空串当成一个真的会话号。
     */
    internal fun voiceQueryPayload(text: String, sessionId: String): JsonObject = buildJsonObject {
        put("text", text)
        put("source", "wear_os")
        if (sessionId.isNotBlank()) put("session_id", sessionId)
    }

    /** `transcribe` 命令的内层载荷。 */
    internal fun transcribePayload(audio: ByteArray, mime: String): JsonObject = buildJsonObject {
        put("audio_b64", java.util.Base64.getEncoder().encodeToString(audio))
        put("mime", mime)
    }

    /** 连着失败这么多次之后(约两三分钟),多半是电脑关着,不是网络抖了一下。 */
    private const val QUICK_RECONNECTS = 6
    private const val SLOW_RECONNECT_MS = 5 * 60 * 1000L

    /**
     * 第几次重连之前等多久。头几次照常快;电脑关着时放慢到 5 分钟一次,让手表睡得着。
     * 人抬腕看表、打开 App、开口说话、换了网都会立刻再连,不用等这个时间。
     */
    internal fun reconnectDelayMs(attempt: Int): Long =
        if (attempt < QUICK_RECONNECTS) com.ufo.galaxy.shared.protocol.ReconnectionConfig.computeDelay(attempt)
        else SLOW_RECONNECT_MS

    /** `conversation_recent` 的回包 → 电脑上那条对话的最近几句;不是这种回包为 null。认不出角色的跳过。 */
    internal fun recentLines(data: JsonObject?): List<com.galaxy.wear.conversation.ConversationMessage>? {
        val lines = data?.get("lines") as? JsonArray ?: return null
        return lines.mapNotNull { it as? JsonObject }.mapNotNull { line ->
            val role = when (line.text("role")) {
                "user" -> com.galaxy.wear.conversation.ConversationMessage.Role.USER
                "assistant" -> com.galaxy.wear.conversation.ConversationMessage.Role.ASSISTANT
                else -> return@mapNotNull null
            }
            com.galaxy.wear.conversation.ConversationMessage(
                id = com.galaxy.wear.conversation.ConversationMessage.CENTER_ID + (line.text("id") ?: return@mapNotNull null),
                conversationId = "",
                role = role,
                text = line.text("text") ?: return@mapNotNull null,
                timestampMs = (line["ts_ms"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null,
                inReplyTo = line.text("in_reply_to").orEmpty(),
            )
        }
    }

    /**
     * DEVICE: 解析设备列表响应。
     *
     * 整份解析是**尽力而为**:任何一处缺字段都回落到占位值,整体解析失败回空表。
     * 这是有意的 —— 设备列表是展示用的,少一个字段不该让整屏空掉。
     */
    internal fun parseDeviceList(payload: JsonElement): List<DeviceInfo> {
        val array = try {
            payload.jsonArray
        } catch (e: Exception) {
            return emptyList()
        }
        // 逐项解析:一项坏了(不是对象)只丢那一项,不让整屏变空。
        return array.mapNotNull { element ->
            try {
                val obj = element.jsonObject
                DeviceInfo(
                    deviceId = obj.text("device_id") ?: "unknown",
                    // V2 网关的设备条目叫 `device_name`(UDM 的字段名);`display_name` 是更早的写法。
                    // 只认后者的话,V2 回的每一台设备在手表上都显示 "Unknown Device"。
                    displayName = obj.text("display_name") ?: obj.text("device_name") ?: obj.text("name")
                        ?: "Unknown Device",
                    deviceType = obj.text("device_type") ?: "unknown",
                    status = obj.text("status") ?: "unknown",
                    capabilities = (obj["capabilities"] as? JsonArray)
                        ?.mapNotNull { (it as? JsonPrimitive)?.content }
                        ?: emptyList(),
                    // V2 条目没有这个字段,有的话也可能是 ISO 字符串:读不成毫秒数就用当前时间,
                    // 而不是因为一个展示字段把整条设备丢掉。
                    lastSeen = (obj["last_seen"] as? JsonPrimitive)?.longOrNull ?: System.currentTimeMillis(),
                )
            } catch (e: Exception) {
                null
            }
        }
    }

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.takeIf { it.isNotBlank() }

    private val pureJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    /**
     * C4: Unpack a MessagePack byte array into a JSON string.
     * Uses recursive Value-to-JsonElement conversion for reliable JSON output.
     * Returns null if unpacking fails (caller falls back to JSON).
     */
    fun unpackMsgpack(data: ByteArray, onError: (String) -> Unit = {}): String? {
        val unpacker = org.msgpack.core.MessagePack.newDefaultUnpacker(data)
        return try {
            val value = unpacker.unpackValue()
            // C4: Convert MessagePack Value to kotlinx JsonElement recursively
            val jsonElement = msgpackValueToJsonElement(value)
            pureJson.encodeToString(JsonElement.serializer(), jsonElement)
        } catch (e: Exception) {
            onError(e.message ?: e.toString())
            null
        } finally {
            runCatching { unpacker.close() }
        }
    }

    /**
     * C4: Recursively convert MessagePack Value to kotlinx.serialization JsonElement.
     * This ensures proper JSON type mapping (not just toString).
     */
    private fun msgpackValueToJsonElement(
        value: org.msgpack.value.Value
    ): JsonElement {
        return when {
            value.isNilValue -> JsonNull
            value.isBooleanValue -> JsonPrimitive(value.asBooleanValue().boolean)
            value.isIntegerValue -> {
                val intVal = value.asIntegerValue()
                when {
                    intVal.isInLongRange -> JsonPrimitive(intVal.toLong())
                    else -> JsonPrimitive(intVal.toBigInteger().toString())
                }
            }
            value.isFloatValue -> JsonPrimitive(value.asFloatValue().toDouble())
            value.isStringValue -> JsonPrimitive(value.asStringValue().asString())
            value.isBinaryValue -> {
                // Encode binary as Base64 string
                val bytes = value.asBinaryValue().asByteArray()
                JsonPrimitive(java.util.Base64.getEncoder().encodeToString(bytes))
            }
            value.isArrayValue -> {
                val array = value.asArrayValue()
                JsonArray(array.map { msgpackValueToJsonElement(it) })
            }
            value.isMapValue -> {
                val map = value.asMapValue().map()
                JsonObject(map.mapKeys {
                    // CRITICAL-FIX: Handle non-string keys gracefully — if key is not
                    // a string (e.g., integer key), fall back to toString() instead
                    // of letting asStringValue() throw MessageTypeCastException.
                    try { it.key.asStringValue().asString() }
                    catch (_: Exception) { it.key.toString() }
                }.mapValues { msgpackValueToJsonElement(it.value) })
            }
            value.isExtensionValue -> {
                // Handle extension types as JSON object with type and data
                val ext = value.asExtensionValue()
                buildJsonObject {
                    put("ext_type", ext.type)
                    put("data", java.util.Base64.getEncoder().encodeToString(ext.data))
                }
            }
            else -> JsonPrimitive(value.toString())
        }
    }

    /**
     * C4: Pack a JSON string into a MessagePack byte array.
     * Returns null if packing fails (caller falls back to JSON).
     */
    fun packMsgpack(json: String, onError: (String) -> Unit = {}): ByteArray? {
        return try {
            val parsed = pureJson.parseToJsonElement(json)
            val packer = org.msgpack.core.MessagePack.newDefaultBufferPacker()
            try {
                packJsonElement(packer, parsed)
                packer.toByteArray()
            } finally {
                runCatching { packer.close() }
            }
        } catch (e: Exception) {
            onError(e.message ?: e.toString())
            null
        }
    }

    private fun packJsonElement(packer: org.msgpack.core.MessagePacker, element: JsonElement) {
        when (element) {
            is JsonObject -> {
                packer.packMapHeader(element.size)
                element.forEach { (key, value) ->
                    packer.packString(key)
                    packJsonElement(packer, value)
                }
            }
            is JsonArray -> {
                packer.packArrayHeader(element.size)
                element.forEach { packJsonElement(packer, it) }
            }
            is JsonPrimitive -> {
                val primitive = element
                when {
                    primitive.isString -> packer.packString(primitive.content)
                    primitive.content == "true" -> packer.packBoolean(true)
                    primitive.content == "false" -> packer.packBoolean(false)
                    primitive.content == "null" -> packer.packNil()
                    else -> {
                        // Try int first, then float
                        primitive.content.toLongOrNull()?.let { packer.packLong(it) }
                            ?: primitive.content.toDoubleOrNull()?.let { packer.packDouble(it) }
                            ?: packer.packString(primitive.content)
                    }
                }
            }
            JsonNull -> packer.packNil()
        }
    }
}
