package com.galaxy.wear.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mic
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.wear.compose.material.*
import com.galaxy.wear.GalaxyWearApplication
import com.galaxy.wear.conversation.ConversationDisplay
import com.galaxy.wear.conversation.ConversationMessage
import com.galaxy.wear.data.AIPConnectionState
import com.galaxy.wear.network.HoldWifi
import com.galaxy.wear.ui.rememberAsking
import com.galaxy.wear.ui.theme.NebulaDim
import com.galaxy.wear.ui.theme.SpaceBlack
import com.galaxy.wear.ui.theme.SurfaceGlass
import com.galaxy.wear.ui.theme.WhitePrimary
import com.galaxy.wear.ui.theme.WhiteSecondary
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ConversationScreen —— 手表上那"一套上下文"。
 *
 * 和电脑、手机上的是**同一条对话**:在哪儿说的都在这条时间轴上,从这儿也能接着说。打开这一屏时向电脑要
 * 最近几句,亮着的时候隔几秒看一眼有没有新的;电脑没开时显示上次取回来的。
 *
 * 问出去的话在这里等回答:等的时候写着「在想…」,没发出去就说没发出去、再点一下重发。
 *
 * ## 为什么最新的在下面
 * 和所有聊天一样,新消息往下长、进来直接停在底部。倒序(最新在上)在手表上能省一次
 * 滚动,但代价是读一段对话得从下往上看 —— 那和人读对话的方向是反的。
 *
 * ## 排版规则不在这里
 * 哪条显示时间、哪条算"接着上一句说的",都在 [ConversationDisplay] 里算好。
 * 那类规则出错的样子很隐蔽(每条都显示时间 → 屏幕被时间戳塞满;一条都不显示 →
 * 分不清隔了一天还是隔了一秒),放在 Composable 里就只能靠肉眼在表上看。
 */
@Composable
fun ConversationScreen(
    isAmbient: Boolean = false,
) {
    val context = LocalContext.current
    val app = context.applicationContext as GalaxyWearApplication
    val scope = rememberCoroutineScope()
    val listState = rememberScalingLazyListState()

    // 消息是被动到达的(它主动说话、命令回执)。界面开着的时候来一条,得当场出现 ——
    // 只在进入界面那一刻读一次的话,这一屏是死的:消息收到了、存下了、通知也弹了,
    // 唯独列表不动,看起来和"没收到"一模一样。
    val messages by app.conversationRecorder.messages.collectAsState()
    val waiting by app.conversationRecorder.waiting.collectAsState()
    val outgoing by app.outgoing.collectAsState()
    val connection by app.connectionState.collectAsState()
    val asking = rememberAsking(onText = app::ask)
    val connected = connection == AIPConnectionState.AUTHENTICATED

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

    val rows = remember(messages) { ConversationDisplay.rowsFor(messages) }

    // 新消息进来就滚到底 —— 否则界面开着时来的那条长在屏幕外面,还是看不见。
    // 末尾下标问列表自己要,不手数:谁加一个 item 忘了改它,滚到底就永远差一格。
    // 只看最后一条变没变:从电脑上补回几句旧的,不该把正在往回翻的人拽到底。
    val newest = rows.lastOrNull()?.message
    LaunchedEffect(newest?.text, newest?.timestampMs, waiting, outgoing) {
        val last = listState.layoutInfo.totalItemsCount - 1
        if (last < 0 || (rows.isEmpty() && outgoing == null)) return@LaunchedEffect
        // 没发出去的停在那句话上:停到底的话,「没发出去」和原因都被顶出屏幕了。它后面只有「在想…」和按钮。
        val back = if (outgoing?.failed != true) 0 else if (waiting) 2 else 1
        listState.animateScrollToItem((last - back).coerceAtLeast(0))
    }

    Scaffold(
        vignette = { Vignette(vignettePosition = VignettePosition.TopAndBottom) },
        positionIndicator = { PositionIndicator(scalingLazyListState = listState) },
    ) {
        ScalingLazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(SpaceBlack)
                .onRotaryScrollEvent { event ->
                    scope.launch { listState.scrollBy(event.verticalScrollPixels) }
                    true
                },
            horizontalAlignment = Alignment.CenterHorizontally,
            state = listState,
        ) {
            item {
                Text(
                    text = "会话",
                    style = MaterialTheme.typography.title3,
                    color = WhitePrimary,
                    modifier = Modifier.padding(top = 8.dp, bottom = 6.dp),
                )
            }

            if (rows.isNotEmpty()) {
                item { ClearHistory(app.conversationRecorder::clearHistory) }
            }

            if (rows.isEmpty() && outgoing == null) {
                item {
                    // 空态要说清"接下来会发生什么",而不是只说一句"暂无记录" ——
                    // 后者读起来像功能坏了。
                    Text(
                        text = "还没有对话。\n在这儿说的、在电脑和手机上说的，\n都会在这里。",
                        style = MaterialTheme.typography.caption2,
                        color = WhiteSecondary.copy(alpha = 0.6f),
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 20.dp),
                    )
                }
            }

            rows.forEach { row ->
                if (row.showTimestamp) {
                    item(key = "ts_${row.message.id}") {
                        Text(
                            text = formatTimestamp(row.message.timestampMs),
                            style = MaterialTheme.typography.caption3,
                            color = WhiteSecondary.copy(alpha = 0.45f),
                            modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
                        )
                    }
                }
                item(key = row.message.id) {
                    MessageRow(row = row, isAmbient = isAmbient)
                }
            }

            outgoing?.let { out ->
                item(key = "outgoing") {
                    OutgoingRow(
                        out,
                        why = when {
                            !app.paired.value -> "没发出去：还没连电脑"
                            app.needsRepair.value -> "没发出去：需要重新配对"
                            else -> "没发出去：连不上电脑"
                        },
                        onAgain = { app.ask(out.text) },
                        onDrop = app::dropOutgoing,
                    )
                }
            }
            if (waiting) {
                item(key = "waiting") {
                    Text("在想…", style = MaterialTheme.typography.caption2, color = WhiteSecondary, modifier = Modifier.padding(6.dp))
                }
            }

            item(key = "say") {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 8.dp, bottom = 8.dp),
                ) {
                    Button(asking.speak, Modifier.size(ButtonDefaults.DefaultButtonSize)) {
                        Icon(Icons.Default.Mic, contentDescription = "说话")
                    }
                    Button(asking.type, Modifier.size(ButtonDefaults.DefaultButtonSize), colors = ButtonDefaults.secondaryButtonColors()) {
                        Icon(Icons.Default.Keyboard, contentDescription = "打字")
                    }
                }
            }
        }
    }
}

/** 正在往外发、或者没发出去的那句。 */
@Composable
private fun OutgoingRow(out: GalaxyWearApplication.Outgoing, why: String, onAgain: () -> Unit, onDrop: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(out.text, style = MaterialTheme.typography.body2, color = WhiteSecondary, textAlign = TextAlign.Center)
        Text(if (out.failed) why else "正在发…", style = MaterialTheme.typography.caption3, color = WhiteSecondary)
        if (out.failed) {
            CompactChip(onClick = onAgain, label = { Text("再发一次", style = MaterialTheme.typography.caption2) })
            CompactChip(
                onClick = onDrop,
                label = { Text("算了", style = MaterialTheme.typography.caption2) },
                colors = ChipDefaults.secondaryChipColors(),
            )
        }
    }
}

/**
 * 会话记录是明文存在手表上的（他说过的话、智能体问过他的事）。丢表、转手、送修时，用户得有地方把它清掉。
 * 两步确认：点一下变成「再点一次清除」，离开这一屏就复位 —— 误触不该抹掉一整段对话。只清手表上的，电脑上那份不动。
 */
@Composable
private fun ClearHistory(onClear: () -> Unit) {
    var sure by remember { mutableStateOf(false) }
    CompactChip(
        onClick = {
            if (sure) onClear()
            sure = !sure
        },
        label = { Text(if (sure) "再点一次清除" else "清除手表上的记录", style = MaterialTheme.typography.caption3) },
        colors = ChipDefaults.secondaryChipColors(),
    )
}

@Composable
private fun MessageRow(row: ConversationDisplay.Row, isAmbient: Boolean) {
    val message = row.message
    val isUser = message.role == ConversationMessage.Role.USER
    val isSystem = message.role == ConversationMessage.Role.SYSTEM

    // 熄屏(ambient)下不画底色:常亮态要尽量少点亮像素,而且 OLED 上大片低亮度色块
    // 正是最费电、也最容易烧屏的画法。
    val background = when {
        isAmbient -> SpaceBlack
        isUser -> NebulaDim.copy(alpha = 0.35f)
        else -> SurfaceGlass
    }

    // 用 Column + background,不用 Card:Card 的点击态会让每一行看起来可以点开,
    // 而这里的行点开之后没有任何东西 —— 一个假的可点提示比没有更糟。
    Column(
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 2.dp)
            .background(background, RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        // 连着说的第二句起就不再重复身份标记 —— 手表屏幕就这么大,
        // 每句都顶一行"我 / 星系"是把内容挤出去。
        if (!row.continuesPrevious) {
            Text(
                text = roleLabel(message.role),
                style = MaterialTheme.typography.caption3,
                fontWeight = FontWeight.Medium,
                color = if (isUser) WhitePrimary.copy(alpha = 0.7f)
                else WhiteSecondary.copy(alpha = 0.8f),
            )
        }
        Text(
            text = message.text,
            style = MaterialTheme.typography.body2,
            color = if (isSystem) WhiteSecondary.copy(alpha = 0.7f) else WhitePrimary,
        )
    }
}

private fun roleLabel(role: ConversationMessage.Role): String = when (role) {
    ConversationMessage.Role.USER -> "我"
    ConversationMessage.Role.ASSISTANT -> "星系"
    ConversationMessage.Role.SYSTEM -> "系统"
}

private fun formatTimestamp(millis: Long): String =
    SimpleDateFormat("M月d日 HH:mm", Locale.getDefault()).format(Date(millis))

/** 会话页亮着时隔多久看一眼电脑上有没有新的话。 */
private const val SYNC_WHILE_WATCHING_MS = 5_000L
