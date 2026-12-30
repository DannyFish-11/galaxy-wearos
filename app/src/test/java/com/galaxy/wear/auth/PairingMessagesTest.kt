package com.galaxy.wear.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 配对结果对人说什么 —— 每一档失败的下一步完全不同，糊成一句「失败」等于没说。
 */
class PairingMessagesTest {

    @Test
    fun `each recoverable failure says what to do next`() {
        assertEquals("错太多次，等几分钟", PairingMessages.claimErrorText("too_many_attempts"))
        assertEquals("连不上网关", PairingMessages.claimErrorText("network_error"))
        assertTrue(PairingMessages.claimErrorText("need_server_address").contains("设置"))
        assertTrue(PairingMessages.claimErrorText("cleartext_not_allowed").contains("内网"))
    }

    @Test
    fun `waiting tells what to click and when to compare`() {
        assertTrue(PairingMessages.waitingText(null).contains("「接入」"))
        assertTrue(PairingMessages.waitingText("4827").let { "「接入」" in it && "数字" in it })
        assertTrue(PairingMessages.claimErrorText("need_code").contains("配对码"))
    }

    @Test
    fun `the generic failure is only for a code that is actually wrong`() {
        for (e in listOf(null, "", "claim_rejected", "something_new")) {
            assertEquals(e, "码无效或已过期", PairingMessages.claimErrorText(e))
        }
        assertEquals("电脑回应异常", PairingMessages.claimErrorText("bad_response_502"))
    }

    @Test
    fun `no notice when the gateway handed out a tailnet key`() {
        assertNull(PairingMessages.tailnetNotice(null))
        assertNull(PairingMessages.tailnetNotice(""))
    }

    @Test
    fun `a missing tailnet is explained and the home lan is reassured`() {
        // 没有自己的 headscale 不是毛病:下一步就是用免费账号登录,不弹说明
        assertNull(PairingMessages.tailnetNotice("no_headscale_url"))
        for (reason in listOf(
            "no_api_key", "api_key_rejected", "headscale_unreachable",
            "headscale_error", "no_such_user", "desktop_not_on_tailnet",
        )) {
            val n = PairingMessages.tailnetNotice(reason)
            assertNotNull(reason, n)
            assertTrue(reason, n!!.startsWith("出门直连未开启"))
            assertTrue(reason, n.contains("局域网直连不受影响"))
        }
    }

    @Test
    fun `an agent that is not on the tailnet says how to fix it`() {
        val n = PairingMessages.tailnetNotice("desktop_not_on_tailnet")!!
        assertTrue(n.contains("Tailscale"))
        // 「跨设备」说的是那台设备自己加不加入，从不是手表连智能体的前提：别再叫人去开它
        assertFalse(n.contains("跨设备"))
    }

    @Test
    fun `not finding the gateway offers the two ways out`() {
        val t = PairingMessages.gatewayNotFoundText()
        assertTrue(t.contains("手填地址"))
        assertTrue(t.contains("Wi-Fi"))
        assertFalse(t.contains("跨设备"))
    }

    @Test
    fun `an unknown reason is shown rather than swallowed`() {
        val n = PairingMessages.tailnetNotice("brand_new_reason")!!
        assertTrue(n.contains("brand_new_reason"))
        assertFalse(n.isBlank())
    }
}
