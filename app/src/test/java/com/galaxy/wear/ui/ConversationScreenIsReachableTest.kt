package com.galaxy.wear.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对话页:**写了,得走得到**。
 *
 * 守的是接线:路由、清单里的入口名都是字符串,差一个字照样编译通过,只是点下去什么都不会发生。
 */
class ConversationScreenIsReachableTest {

    private fun source(relative: String): String {
        val f = File(locateMainSourceRoot(), relative)
        assertTrue("源文件不存在:${f.absolutePath}", f.isFile)
        return f.readText()
    }

    @Test
    fun `打开 App 就是对话页,别的页都从那里进得去`() {
        val src = source("com/galaxy/wear/MainActivity.kt")
        assertTrue("第一页不是对话页", src.contains("startDestination = \"conversation\""))
        assertTrue("注册了路由却没调 ConversationScreen —— 打开是一片空白", src.contains("ConversationScreen("))
        for ((name, route) in listOf("onCall" to "call", "onDevices" to "agents", "onSettings" to "settings", "onPair" to "auth")) {
            assertTrue("$name 没有导航到 $route", src.contains("$name = { navController.navigate(\"$route\") }"))
            assertTrue("NavHost 没有注册 $route,导航过去会崩", src.contains("composable(\"$route\")"))
        }
    }

    @Test
    fun `双击实体键、小卡片和通知都进得来`() {
        val manifest = File(locateMainSourceRoot().parentFile, "AndroidManifest.xml").readText()
        val main = source("com/galaxy/wear/MainActivity.kt")
        val talk = Regex("""TALK_NOW = "([^"]+)"""").find(main)!!.groupValues[1]
        // 手表设置里「双击实体键」列的是桌面入口:得是一个带 LAUNCHER 的入口,名字和 MainActivity 认的一致
        val alias = Regex("""<activity-alias.*?</activity-alias>""", RegexOption.DOT_MATCHES_ALL).find(manifest)!!.value
        assertTrue("清单里的入口名和代码里认的不一样", alias.contains("android:name=\"$talk\""))
        assertTrue(alias.contains("android.intent.category.LAUNCHER"))
        // 小卡片的话筒走同一个入口
        assertTrue(source("com/galaxy/wear/tile/GalaxyTileService.kt").contains("micButton(opens(MainActivity.TALK_NOW))"))
        // 回答的通知、决策的通知,点了都进到对话
        val notifications = source("com/galaxy/wear/service/WatchNotifications.kt")
        assertTrue(Regex("""setContentIntent\(openConversation\(context\)\)""").findAll(notifications).count() == 2)
    }

    @Test
    fun `会话界面读的是可观察的快照,不是进来那一刻读一次`() {
        val src = source("com/galaxy/wear/ui/screens/ConversationScreen.kt")
        assertTrue(
            "界面没有 collect 会话快照 —— 开着界面时来的消息不会出现,看起来像没收到",
            src.contains("conversationRecorder.messages.collectAsState()"),
        )
        // history() 是一次性快照,给非界面的调用方用的。界面用它就是那个"死列表"缺陷。
        assertTrue(
            "界面用了一次性的 history() 而不是可观察的快照",
            !src.contains("conversationRecorder.history("),
        )
    }

    @Test
    fun `排版规则来自 ConversationDisplay,没有在界面里重写一遍`() {
        // 规则写两份必然会漂,而且界面里那份没法测 —— 只能靠肉眼在表上看。
        val src = source("com/galaxy/wear/ui/screens/ConversationScreen.kt")
        assertTrue(
            "界面没有走 ConversationDisplay.rowsFor —— 那套排版判定被绕开了",
            src.contains("ConversationDisplay.rowsFor("),
        )
        assertTrue(
            "界面里自己算了一遍时间间隔 —— 这是 ConversationDisplay 的事",
            !src.contains("TIMESTAMP_GAP_MS"),
        )
    }

    private fun locateMainSourceRoot(): File {
        val candidates = listOf(
            File("src/main/java"),
            File("app/src/main/java"),
            File("../app/src/main/java"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: throw AssertionError(
                "找不到 src/main/java。试过:${candidates.joinToString { it.absolutePath }}。" +
                    "这里刻意不跳过 —— 一个『找不到就当通过』的守卫等于没有守卫。"
            )
    }
}
