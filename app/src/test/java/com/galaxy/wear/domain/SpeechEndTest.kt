package com.galaxy.wear.domain

import com.galaxy.wear.domain.SpeechEnd.Verdict
import org.junit.Assert.assertEquals
import org.junit.Test

class SpeechEndTest {

    /** 每 80 毫秒一个音量,喂到出结论为止;返回结论和那一刻。 */
    private fun run(level: (Long) -> Int): Pair<Verdict, Long> {
        val end = SpeechEnd()
        var at = 0L
        while (at < 120_000) {
            at += 80
            val v = end.feed(level(at), at)
            if (v != Verdict.LISTENING) return v to at
        }
        return Verdict.LISTENING to at
    }

    @Test
    fun `stops shortly after the wearer stops talking`() {
        val (verdict, at) = run { if (it in 1_000..3_000) 8_000 else 150 }
        assertEquals(Verdict.DONE, verdict)
        assertEquals(3_000 + SpeechEnd.QUIET_MS, at, 100)
    }

    @Test
    fun `a pause to think does not cut the sentence in two`() {
        val (_, at) = run { if (it in 1_000..2_000 || it in 3_200..4_000) 8_000 else 150 }
        assertEquals(4_000 + SpeechEnd.QUIET_MS, at, 100)
    }

    @Test
    fun `street noise is not speech and speech over it still ends`() {
        assertEquals(Verdict.NOTHING, run { 2_500 }.first)
        val (verdict, at) = run { if (it in 1_000..3_000) 12_000 else 2_500 }
        assertEquals(Verdict.DONE, verdict)
        assertEquals(3_000 + SpeechEnd.QUIET_MS, at, 100)
    }

    @Test
    fun `silence gives up and endless talk is cut at a minute`() {
        // 头一下是 0(麦克风刚开),不能让底噪变成 0、之后什么声音都算说话
        assertEquals(Verdict.NOTHING to SpeechEnd.NOTHING_MS, run { if (it == 80L) 0 else 300 }.let { it.first to it.second / 100 * 100 })
        val (verdict, at) = run { if (it % 1_000 < 500) 8_000 else 150 }
        assertEquals(Verdict.DONE, verdict)
        assertEquals(SpeechEnd.LONGEST_MS, at, 100)
    }

    private fun assertEquals(expected: Long, actual: Long, within: Long) =
        org.junit.Assert.assertTrue("$actual 不在 $expected±$within", kotlin.math.abs(actual - expected) <= within)
}
