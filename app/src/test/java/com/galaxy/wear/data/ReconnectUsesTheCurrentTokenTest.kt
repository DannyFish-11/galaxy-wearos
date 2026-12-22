package com.galaxy.wear.data

import android.content.ContextWrapper
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 手表断线后自己重连:用**现在**的令牌、下一条地址,不是断线前那一份。对着真的 WebSocket 服务端跑。
 *
 * 此前令牌在别处续过了,这里仍拿旧的去连 —— 网关不认,手表停在 ERROR,直到有人重新配对。
 */
class ReconnectUsesTheCurrentTokenTest {

    private val home = MockWebServer()
    private val away = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clients = CopyOnWriteArrayList<AIPClient>()

    @After
    fun tearDown() {
        runBlocking { clients.forEach { it.disconnect() } }
        scope.cancel()
        clients.forEach { it.dispose() }
        home.shutdown()
        away.shutdown()
    }

    /** 收到第一帧(认证)时照 [answer] 做。 */
    private fun MockWebServer.onAuth(answer: (WebSocket) -> Unit) =
        enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            private var answered = false
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!answered) { answered = true; answer(webSocket) }
            }
            // 真网关会回关闭帧;MockWebServer 不会,不回的话客户端与 shutdown 都一直等着
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
        }))

    private fun MockWebServer.wsUrl() = url("/").toString().replaceFirst("http", "ws").trimEnd('/')

    private fun client() = AIPClient(context = ContextWrapper(null), scope = scope).also { clients += it }

    @Test
    fun `after a drop it asks again for the address and the token`() {
        home.onAuth { it.send("""{"type":"auth_ok"}"""); it.close(1001, "gateway restarting") }
        away.onAuth { it.send("""{"type":"auth_ok"}""") }
        val client = client()
        client.nextAttempt = { AIPClient.Attempt(away.wsUrl(), "v1.renewed.sig") }
        scope.launch { client.connect(home.wsUrl(), "v1.first.sig", "watch-1") }

        assertEquals("Bearer v1.first.sig", home.takeRequest(10, TimeUnit.SECONDS)?.getHeader("Authorization"))
        val again = away.takeRequest(20, TimeUnit.SECONDS) // 头一次退避 5 秒多
        assertNotNull("没有去连下一条地址", again)
        assertEquals("Bearer v1.renewed.sig", again!!.getHeader("Authorization"))
        assertEquals("/ws/device/watch-1", again.path)
    }

    @Test
    fun `a refused token is reported and not retried`() {
        home.onAuth { it.send("""{"type":"auth_failed","reason":"invalid_token"}"""); it.close(4401, "invalid_token") }
        home.onAuth { }
        val refused = CopyOnWriteArrayList<String>()
        val client = client()
        client.onAuthRejected = { refused += it }
        scope.launch { client.connect(home.wsUrl(), "v1.dead.sig", "watch-1") }

        assertNotNull(home.takeRequest(10, TimeUnit.SECONDS))
        assertNull("拿同一枚令牌又连了一次", home.takeRequest(8, TimeUnit.SECONDS))
        assertEquals(listOf("invalid_token"), refused.toList())
        assertTrue(client.connectionState.value.isTerminal)
    }
}
