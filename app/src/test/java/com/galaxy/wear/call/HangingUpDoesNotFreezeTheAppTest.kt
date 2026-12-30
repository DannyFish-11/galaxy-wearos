package com.galaxy.wear.call

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 关 PeerConnection 会等 WebRTC 自己的线程;那个线程若在回调里等同一把锁,整个 App 就卡死在「呼叫中」。
 * 真机库没法在 JVM 里跑,这里守住写法:控制器不加锁,每个会动状态的回调都排回主线程。
 */
class HangingUpDoesNotFreezeTheAppTest {

    private val source = listOf("src/main/java", "app/src/main/java")
        .map { File(it, "com/galaxy/wear/call/VoiceCallController.kt") }
        .first { it.exists() }.readText()

    @Test
    fun `the controller takes no lock`() {
        assertFalse(source.contains("@Synchronized"))
        assertFalse(source.contains("synchronized("))
    }

    @Test
    fun `callbacks from the call library go back to the main thread`() {
        for (callback in listOf(
            "fun onCreateSuccess(sdp: SessionDescription) = onMain(connection)",
            "fun onCreateFailure(error: String) = onMain(connection)",
            "fun onSetFailure(error: String) = onMain(connection)",
            "fun onIceCandidate(candidate: IceCandidate) = onMain(connection)",
            "onMain(connection) { hangup(\"网络断了，电话掉了\") }",
        )) assertTrue("没排回主线程:$callback", source.contains(callback))
    }
}
