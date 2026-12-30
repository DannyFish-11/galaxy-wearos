package com.galaxy.wear.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.wear.compose.foundation.ExperimentalWearFoundationApi
import androidx.wear.compose.foundation.rememberActiveFocusRequester
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Text
import com.galaxy.wear.GalaxyWearApplication
import com.galaxy.wear.conversation.ConversationDisplay
import com.galaxy.wear.conversation.ConversationMessage
import com.galaxy.wear.data.AIPConnectionState
import com.galaxy.wear.domain.DecisionIslandIds
import com.galaxy.wear.domain.HomeStatus
import com.galaxy.wear.network.HoldWifi
import com.galaxy.wear.ui.components.DynamicIsland
import com.galaxy.wear.ui.components.Pill
import com.galaxy.wear.ui.components.RoundButton
import com.galaxy.wear.ui.rememberAsking
import com.galaxy.wear.ui.theme.SpaceBlack
import com.galaxy.wear.ui.theme.StatusVisual
import com.galaxy.wear.ui.theme.SurfaceGlass
import com.galaxy.wear.ui.theme.WhitePrimary
import com.galaxy.wear.ui.theme.WhiteSecondary
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 打开手表 App 就是这一页:上面是连着没有,中间是对话,下面是打字、说话、通话。
 *
 * 和电脑、手机上的是**同一条对话**:在哪儿说的都在这条时间轴上,从这儿也能接着说。打开时向电脑要最近几句,
 * 亮着的时候隔几秒看一眼有没有新的;电脑没开时显示上次取回来的。
 *
 * 还没连过电脑(或要重新配对)时,这一页只有那一件要做的事;还没说过话时,中间就是一颗大话筒。
 * 「设备」「设置」在对话最下面,往上推一下就到。
 *
 * 哪条显示时间、哪条算「接着上一句说的」,在 [ConversationDisplay] 里算。
 *
 * @param welcome 刚接上电脑:先只给一颗大话筒,说出第一句(或打一句)才换成对话。
 * @param talkNow 从「跟它说话」图标、双击实体键、小卡片进来:马上开始听。听起来了就调 [onTalkStarted]。
 */
@Composable
fun ConversationScreen(
    isAmbient: Boolean = false,
    welcome: Boolean = false,
    onWelcomed: () -> Unit = {},
    talkNow: Boolean = false,
    onTalkStarted: () -> Unit = {},
    onCall: () -> Unit,
    onDevices: () -> Unit,
    onSettings: () -> Unit,
    /** 去配对页:还没连过电脑,或者令牌失效了。 */
    onPair: () -> Unit,
) {
    val app = LocalContext.current.applicationContext as GalaxyWearApplication
    val messages by app.conversationRecorder.messages.collectAsState()
    val waiting by app.conversationRecorder.waiting.collectAsState()
    val outgoing by app.outgoing.collectAsState()
    val connection by app.connectionState.collectAsState()
    val connected = connection == AIPConnectionState.AUTHENTICATED
    // 在这一页里读,不从导航那边传进来:导航会留着旧的那份内容,断了线顶上还写着「已连接」
    val needsRepair by app.needsRepair.collectAsState()
    val paired by app.paired.collectAsState()
    val islandItems by app.islandItems.collectAsState()
    val status = HomeStatus.of(connection, needsRepair, pending = islandItems.size, paired = paired)

    // 说出第一句就换成对话。不看 [outgoing]:听写页还盖着时它已经发完、又空了,这一页看不到它来过
    val asking = rememberAsking(onText = { app.ask(it); onWelcomed() })
    // 决策卡上的「语音回复」回答的是**那一条**。听写界面是另一个 Activity,回来时靠这里记着在回答哪一条。
    var answering by rememberSaveable { mutableStateOf<String?>(null) }
    val answer = rememberAsking(onText = { text -> answering?.let { app.answerDecision(it, words = text) } })

    LaunchedEffect(talkNow) {
        if (!talkNow) return@LaunchedEffect
        onTalkStarted()
        if (status.pair == null) asking.speak() else onPair()
    }

    // 没连着时让 Wi-Fi 醒着去连家里的电脑;已经连着(哪怕经手机的蓝牙)就不动它
    if (remember { !connected }) HoldWifi()

    // 人看着这一屏:来了回答震一下就行,不用再弹通知
    val lit by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val watching = !isAmbient && lit.isAtLeast(Lifecycle.State.RESUMED)
    DisposableEffect(watching) {
        app.conversationOnScreen = watching
        onDispose { app.conversationOnScreen = false }
    }
    LaunchedEffect(watching, connected) {
        while (watching && connected) {
            app.aipClient.syncConversation()
            delay(SYNC_WHILE_WATCHING_MS)
        }
    }

    Box(Modifier.fillMaxSize().background(SpaceBlack)) {
        val empty = (welcome || messages.isEmpty()) && outgoing == null
        when {
            status.pair != null -> Middle { Pill(status.pair, onClick = onPair) }
            empty -> Middle {
                RoundButton(Icons.Default.Mic, "说话", 64.dp, main = true, onClick = asking.speak)
                Text("说一句试试", style = MaterialTheme.typography.caption1, color = WhiteSecondary)
            }
            else -> Lines(
                messages, outgoing, waiting, isAmbient,
                top = if (islandItems.isEmpty()) 28.dp else 56.dp, // 给顶上的胶囊让出位置
                why = if (connected) "没发出去" else "没发出去:连不上电脑",
                onAgain = { outgoing?.let { app.ask(it.text, it.conversationId) } },
                onDrop = app::dropOutgoing,
                onDevices = onDevices,
                onSettings = onSettings,
            )
        }

        if (islandItems.isEmpty()) {
            Text(
                status.label,
                style = MaterialTheme.typography.caption2,
                color = Color(StatusVisual.argbLong(status.tone)),
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp),
            )
        }
        if (!isAmbient) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp),
            ) {
                val usable = status.pair == null
                if (usable) RoundButton(Icons.Default.Keyboard, "打字", 34.dp, onClick = asking.type)
                // 话筒已经在中间了,这一格就给设置
                if (usable && !empty) RoundButton(Icons.Default.Mic, "说话", 46.dp, main = true, onClick = asking.speak)
                else RoundButton(Icons.Default.Settings, "设置", 34.dp, onClick = onSettings)
                if (usable) RoundButton(Icons.Default.Call, "通话", 34.dp, onClick = onCall)
            }
        }

        DynamicIsland(
            items = islandItems,
            onVoiceReply = { item ->
                answering = DecisionIslandIds.decisionIdOf(item.id)
                if (answering == null) asking.speak() else answer.speak()
            },
            onDismiss = { app.dismissIslandItem(it.id) },
        )
    }
}

@Composable
private fun Middle(content: @Composable () -> Unit) = Column(
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
    modifier = Modifier.fillMaxSize().padding(bottom = 16.dp),
) { content() }

@OptIn(ExperimentalWearFoundationApi::class)
@Composable
private fun Lines(
    messages: List<ConversationMessage>,
    outgoing: GalaxyWearApplication.Outgoing?,
    waiting: Boolean,
    isAmbient: Boolean,
    top: Dp,
    why: String,
    onAgain: () -> Unit,
    onDrop: () -> Unit,
    onDevices: () -> Unit,
    onSettings: () -> Unit,
) {
    val listState = rememberLazyListState()
    val rows = remember(messages) { ConversationDisplay.rowsFor(messages) }

    // 新消息进来就停在它上面。只看最后一条变没变:从电脑上补回几句旧的,不该把正在往回翻的人拽到底。
    val last = rows.size - 1 + (if (outgoing != null) 1 else 0) + (if (waiting) 1 else 0)
    val newest = rows.lastOrNull()?.message
    LaunchedEffect(newest?.text, newest?.timestampMs, waiting, outgoing, top) { listState.restOn(last) }

    Box(Modifier.fillMaxSize().padding(top = top, bottom = if (isAmbient) 28.dp else 64.dp)) {
        LazyColumn(
            state = listState,
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier
                .fillMaxSize()
                .rotaryScrollable(RotaryScrollableDefaults.behavior(listState), rememberActiveFocusRequester())
                .padding(horizontal = 18.dp),
        ) {
            rows.forEach { row -> item(key = row.message.id) { MessageRow(row, isAmbient) } }
            outgoing?.let { item(key = "outgoing") { OutgoingRow(it, why, onAgain, onDrop) } }
            if (waiting) item(key = "waiting") { Text("在想…", style = MaterialTheme.typography.caption1, color = WhiteSecondary) }
            item(key = "more") {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                ) {
                    Pill("设备", quiet = true, onClick = onDevices)
                    Pill("设置", quiet = true, onClick = onSettings)
                }
            }
        }
    }
    PositionIndicator(lazyListState = listState)
}

/** 停在第 [index] 条:放得下就贴着底边,放不下就从它的开头看起。 */
private suspend fun LazyListState.restOn(index: Int) {
    scrollToItem(index)
    val size = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.size ?: return
    val spare = layoutInfo.viewportSize.height - size
    if (spare > 0) scrollToItem(index, -spare)
}

/** 正在往外发、或者没发出去的那句。 */
@Composable
private fun OutgoingRow(out: GalaxyWearApplication.Outgoing, why: String, onAgain: () -> Unit, onDrop: () -> Unit) {
    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
        Bubble(out.text, mine = true, dim = true)
        Text(if (out.failed) why else "正在发…", style = MaterialTheme.typography.caption2, color = WhiteSecondary)
        if (out.failed) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Pill("算了", quiet = true, onClick = onDrop)
                Pill("再发一次", quiet = true, onClick = onAgain)
            }
        }
    }
}

/** 我说的靠右、白底黑字;它说的靠左、深灰底。靠位置就分得清是谁,不再每句顶一行名字。 */
@Composable
private fun MessageRow(row: ConversationDisplay.Row, isAmbient: Boolean) {
    val message = row.message
    Column(Modifier.fillMaxWidth().padding(top = if (row.continuesPrevious) 0.dp else 4.dp)) {
        if (row.showTimestamp) {
            Text(
                formatTimestamp(message.timestampMs),
                style = MaterialTheme.typography.caption3,
                color = WhiteSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            )
        }
        if (message.role == ConversationMessage.Role.SYSTEM) {
            Text(
                message.text,
                style = MaterialTheme.typography.caption2,
                color = WhiteSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            val mine = message.role == ConversationMessage.Role.USER
            Bubble(message.text, mine, isAmbient = isAmbient, modifier = Modifier.align(if (mine) Alignment.End else Alignment.Start))
        }
    }
}

@Composable
private fun Bubble(text: String, mine: Boolean, modifier: Modifier = Modifier, dim: Boolean = false, isAmbient: Boolean = false) {
    // 常亮态不铺底色:OLED 上大片色块最费电,也最容易烧屏
    val background = when {
        isAmbient -> SpaceBlack
        mine -> if (dim) WhiteSecondary else WhitePrimary
        else -> SurfaceGlass
    }
    Text(
        text,
        style = MaterialTheme.typography.body2,
        color = if (mine && !isAmbient) SpaceBlack else WhitePrimary,
        modifier = modifier.background(background, RoundedCornerShape(14.dp)).padding(horizontal = 11.dp, vertical = 6.dp),
    )
}

private fun formatTimestamp(millis: Long): String =
    SimpleDateFormat("M月d日 HH:mm", Locale.getDefault()).format(Date(millis))

/** 这一页亮着时隔多久看一眼电脑上有没有新的话。 */
private const val SYNC_WHILE_WATCHING_MS = 5_000L
