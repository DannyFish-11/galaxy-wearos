package com.galaxy.wear.domain

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HandOverTest {
    @Test
    fun `换网络那一下没发出去,接着用新连接发,只说一遍`() = runBlocking<Unit> {
        var tries = 0
        var said = 0
        assertTrue(handOver(25_000, connected = {}, send = { if (++tries < 3) error("旧连接刚断") else said++ }))
        assertEquals(1, said)
    }

    @Test
    fun `一直连不上,到时间就说没发出去`() = runBlocking<Unit> {
        assertFalse(handOver(200, connected = { awaitCancellation() }, send = { error("走不到这里") }))
    }

    @Test
    fun `连上了却怎么也发不出去,也不会没完没了`() = runBlocking<Unit> {
        assertFalse(handOver(1_200, connected = {}, send = { error("发不出去") }))
    }
}
