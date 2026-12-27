package com.galaxy.wear.auth

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PairWaitTest {

    private val waiting = PairWait.Answer(202, buildJsonObject { put("pending", true) })
    private val yes = PairWait.Answer(200, buildJsonObject { put("success", true) })

    @Test
    fun `asks again until someone clicks and says so once`() = runBlocking {
        val script = ArrayDeque(listOf<() -> PairWait.Answer>({ waiting }, { throw IOException("断了一下") }, { waiting }, { yes }))
        var told = 0
        val got = PairWait.untilAnswered({ told++ }, againMs = 0) { script.removeFirst()() }
        assertEquals(yes, got)
        assertEquals(1, told)
        assertTrue(script.isEmpty())
    }

    @Test
    fun `the number to compare is handed to the screen`() = runBlocking {
        val asked = PairWait.Answer(202, buildJsonObject { put("pending", true); put("number", "4827") })
        val script = ArrayDeque(listOf(asked, yes))
        val shown = mutableListOf<String?>()
        PairWait.untilAnswered({ shown += it }, againMs = 0) { script.removeFirst() }
        assertEquals(listOf<String?>("4827"), shown)
        assertEquals("凭码来的没有数字", null, waiting.number)
    }

    @Test
    fun `an answer that is there right away is not asked twice`() = runBlocking {
        var asks = 0
        assertEquals(yes, PairWait.untilAnswered({ error("没在等") }, againMs = 0) { asks++; yes })
        assertEquals(1, asks)
    }

    @Test
    fun `nobody clicking ends with still waiting`() = runBlocking {
        assertTrue(PairWait.untilAnswered({}, againMs = 0) { waiting }.waiting)
    }

    @Test(expected = IOException::class)
    fun `not reachable at all is told as it is`() {
        runBlocking { PairWait.untilAnswered({}, againMs = 0) { throw IOException("连不上") } }
    }
}
