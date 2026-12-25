package com.galaxy.wear.network

import com.galaxy.wear.network.AwayFromHome.Step
import com.galaxy.wear.network.TailnetDaemon.State
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** 用 Tailscale 账号登录:网址交给电脑打开,登好了出门也能连。 */
class AwayFromHomeTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var joined = false
    private var reachable = true
    private val sent = CopyOnWriteArrayList<String>()
    private val node = object : AwayFromHome.Node {
        override val state = MutableStateFlow<State>(State.Off)
        val calls = CopyOnWriteArrayList<String>()
        override fun signIn() { calls += "signIn"; state.value = State.Starting }
        override fun forget() { calls += "forget"; state.value = State.Off }
    }

    private fun away(waitMs: Long = 5_000) = AwayFromHome(
        scope, node, now = { if (joined) Step.READY else Step.SIGN_IN }, send = { sent += it },
        reaches = { reachable }, onSignedIn = { joined = true }, waitMs = waitMs,
    )

    private fun AwayFromHome.until(step: Step) = runBlocking { withTimeout(5_000) { this@until.step.first { it == step } } }
    private fun sentReaches(n: Int) { val t = System.nanoTime(); while (sent.size < n && System.nanoTime() - t < 5_000_000_000) Thread.sleep(5); assertEquals(n, sent.size) }

    @After fun done() = scope.cancel()

    @Test
    fun `the computer gets the page to open and then the watch connects from outside`() {
        val away = away()
        assertEquals(Step.SIGN_IN, away.step.value)
        away.signIn()
        away.until(Step.WAITING)
        node.awaitStarted()
        node.state.value = State.Login("https://login.example/a/1")
        sentReaches(1)
        away.signIn() // 又点一下:不重来
        away.refresh() // 等着的时候别的动静不打断它
        assertEquals(Step.WAITING, away.step.value)
        node.state.value = State.Login("https://login.example/a/2") // 网址隔久了会换
        sentReaches(2)
        node.state.value = State.Ready("127.0.0.1:4000", "100.64.0.2", "100.64.0.1:9000")
        away.until(Step.READY)
        assertEquals(listOf("forget", "signIn"), node.calls)
    }

    @Test
    fun `another account is said and its identity is dropped`() {
        reachable = false
        val away = away()
        away.signIn()
        node.awaitStarted()
        node.state.value = State.Ready("127.0.0.1:4000", "100.64.0.2", "100.64.0.1:9000")
        away.until(Step.WRONG_ACCOUNT)
        assertEquals("forget", node.calls.last())
        assertFalse(joined)
    }

    @Test
    fun `nobody confirming stops the radio and offers it again`() {
        val away = away(waitMs = 100)
        away.signIn()
        node.awaitStarted()
        away.until(Step.SIGN_IN)
        assertEquals("forget", node.calls.last())
    }

    private fun AwayFromHome.Node.awaitStarted() = runBlocking { withTimeout(5_000) { state.first { it == State.Starting } } }

    @Test
    fun `every step a paired watch can be in says what to do`() {
        for (s in Step.values()) if (s != Step.UNAVAILABLE) assertNotNull(s.name, AwayFromHome.text(s))
    }

    @Test
    fun `the program is told to wait for a person only while someone signs in`() {
        fun args(signIn: Boolean) = TailnetProtocol.buildArgs("b", "s", "c", "h", "t", 1, signIn)
        assertEquals(listOf("--sign-in"), args(true) - args(false).toSet())
        assertEquals(TailnetProtocol.Event.Login("https://x"), TailnetProtocol.parseEvent("""{"event":"login","url":"https://x"}"""))
    }
}
