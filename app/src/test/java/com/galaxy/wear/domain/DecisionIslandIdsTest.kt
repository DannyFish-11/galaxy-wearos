package com.galaxy.wear.domain

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DecisionIslandIdsTest {

    @Test
    fun `an island id round-trips to its decision id`() {
        for (id in listOf("d-1", "abc_def", "decision_nested", "中文")) {
            assertEquals(id, DecisionIslandIds.decisionIdOf(DecisionIslandIds.islandId(id)))
        }
    }

    @Test
    fun `a card that is not a decision has no decision id`() {
        assertNull(DecisionIslandIds.decisionIdOf("msg_42"))
        assertNull(DecisionIslandIds.decisionIdOf(""))
        assertNull(DecisionIslandIds.decisionIdOf("decision_"))
    }

    // ── 接线：语音回复回答的是这条决策，而不是开一次通用语音查询 ─────────────

    private fun source(relative: String): String {
        val candidates = listOf(File(relative), File("app/$relative"), File("../app/$relative"))
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: throw AssertionError("找不到 $relative。试过:" + candidates.joinToString { it.absolutePath })
    }

    @Test
    fun `the application builds and tears down island ids through the same helper`() {
        val app = source("src/main/java/com/galaxy/wear/GalaxyWearApplication.kt")
        assertTrue(app.contains("DecisionIslandIds.islandId(decisionId)"))
        assertTrue("不许再有手写的 decision_ 前缀", !Regex("\"decision_\\$").containsMatchIn(app))
    }

    @Test
    fun `a withdrawn decision also leaves the island`() {
        val app = source("src/main/java/com/galaxy/wear/GalaxyWearApplication.kt")
        val withdraw = app.substringAfter("private fun handleDecisionWithdraw(").substringBefore("private fun handleDecisionRequest(")
        assertTrue(
            "别处已答的决策只收了通知、岛上的卡还在 —— 用户还能点一个已落定的选项",
            withdraw.contains("settleDecision(decisionId)"),
        )
    }

    @Test
    fun `an answer clears both places only once it was handed over`() {
        val app = source("src/main/java/com/galaxy/wear/GalaxyWearApplication.kt")
        val settle = app.substringAfter("private fun settleDecision(").substringBefore("    fun answerDecision(")
        assertTrue("通知没收", settle.contains(".cancel(decisionId.hashCode())"))
        assertTrue("卡没收", settle.contains("dismissIslandItem(DecisionIslandIds.islandId(decisionId))"))
        val answer = app.substringAfter("    fun answerDecision(").substringBefore("private var lostAnswers")
        assertTrue("没交出去也当答过了", answer.contains("if (sent) settleDecision(decisionId)"))
    }

    @Test
    fun `a question the computer stopped waiting for goes away by itself`() {
        // 断网时「撤回」送不到:不自己看着时间,「1 件事等你」就一直挂着
        val request = source("src/main/java/com/galaxy/wear/GalaxyWearApplication.kt")
            .substringAfter("private fun handleDecisionRequest(").substringBefore("private fun settleDecision(")
        assertTrue(request.contains("payload[\"timeout_ms\"]"))
        assertTrue(request.contains("goneAfterMs = goneAfter"))
        assertTrue(request.substringAfter("delay(goneAfter)").contains("settleDecision(decisionId)"))
    }

    @Test
    fun `the conversation page answers the decision on screen by voice`() {
        val page = source("src/main/java/com/galaxy/wear/ui/screens/ConversationScreen.kt")
        assertTrue(page.contains("DecisionIslandIds.decisionIdOf("))
        assertTrue(page.contains("app.answerDecision("))
        // 不是决策卡时才当成新说的一句话
        assertTrue(page.contains("if (answering == null) asking.speak() else answer.speak()"))
    }
}
