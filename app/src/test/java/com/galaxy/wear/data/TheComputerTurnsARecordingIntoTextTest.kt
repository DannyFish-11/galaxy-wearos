package com.galaxy.wear.data

import android.content.ContextWrapper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Base64

/** 手表没有听写时录音交给电脑:发出去的是什么、回来的字交给谁。对着真的 WebSocket 服务端跑。 */
class TheComputerTurnsARecordingIntoTextTest {

    private val computer = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = AIPClient(context = ContextWrapper(null), scope = scope)

    @After
    fun tearDown() {
        runBlocking { client.disconnect() }
        scope.cancel()
        client.dispose()
        computer.shutdown()
    }

    @Test
    fun `each recording gets its own text back`() = runBlocking {
        val asked = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        computer.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = Json.parseToJsonElement(text).jsonObject
                if (asked.isEmpty() && "transcribe" !in text) { webSocket.send("""{"type":"auth_ok"}"""); return }
                if ("transcribe" !in text) return
                asked += frame
                if (asked.size < 2) return
                // 倒着回:后问的先回来,也不能串
                for (f in asked.reversed()) {
                    val payload = f["payload"]!!.jsonObject
                    val said = String(Base64.getDecoder().decode(payload["payload"]!!.jsonObject["audio_b64"]!!.jsonPrimitive.content))
                    val id = f["correlation_id"]!!.jsonPrimitive.content
                    webSocket.send("""{"type":"command_result","correlation_id":"$id","data":{"success":true,"text":"听到:$said"}}""")
                }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
        }))
        scope.launch { client.connect(computer.url("/").toString().replaceFirst("http", "ws").trimEnd('/'), "v1.a.b", "watch-1") }
        withTimeout(10_000) { client.connectionState.first { it == AIPConnectionState.AUTHENTICATED } }

        val first = CompletableDeferred<JsonObject>()
        val second = CompletableDeferred<JsonObject>()
        client.ask("transcribe", AipPureLogic.transcribePayload("开灯".toByteArray(), "audio/mp4"), first)
        client.ask("transcribe", AipPureLogic.transcribePayload("关灯".toByteArray(), "audio/mp4"), second)

        withTimeout(10_000) {
            assertEquals("听到:开灯", first.await()["text"]!!.jsonPrimitive.content)
            assertEquals("听到:关灯", second.await()["text"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `the payload carries the recording untouched`() {
        val audio = ByteArray(300) { it.toByte() }
        val payload = AipPureLogic.transcribePayload(audio, "audio/mp4")
        assertArrayEquals(audio, Base64.getDecoder().decode(payload["audio_b64"]!!.jsonPrimitive.content))
        assertEquals("audio/mp4", payload["mime"]!!.jsonPrimitive.content)
    }
}
