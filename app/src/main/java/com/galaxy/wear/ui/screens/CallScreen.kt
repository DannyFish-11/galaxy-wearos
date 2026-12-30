package com.galaxy.wear.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.collectAsState
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.galaxy.wear.call.CallEndNotice
import com.galaxy.wear.call.CallState
import com.galaxy.wear.call.VoiceCallService
import com.galaxy.wear.ui.components.RoundButton
import com.galaxy.wear.ui.theme.SpaceBlack
import com.galaxy.wear.ui.theme.WhitePrimary
import com.galaxy.wear.ui.theme.WhiteSecondary

/**
 * 通话界面 —— 在对话页点了通话进来就接通,一颗按钮挂断。
 *
 * 交互上刻意不做"按住说话":那正是用户嫌麻烦的那一套。接通之后就一直开着,想说就说,
 * 打断 AI 也直接开口即可(服务端 VAD 判定,见 VoiceCallController.onAiEvent)。
 *
 * 这个界面**不持有通话**。通话住在 [VoiceCallService] 里,因为它要活过熄屏和划走界面
 * —— 表上这两件事随时发生。界面只是观察者:划走再回来看到的是同一通电话。
 */
@Composable
fun CallScreen(isAmbient: Boolean = false, onBack: () -> Unit) {
    val context = LocalContext.current
    val controller by VoiceCallService.controller.collectAsState()
    val ui = controller?.ui?.collectAsState()?.value
    val lastFailure by VoiceCallService.lastFailure.collectAsState()

    var hasPermission by remember {
        mutableStateOf(
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasPermission = granted
        if (granted) VoiceCallService.start(context)
    }

    val call = {
        if (hasPermission) VoiceCallService.start(context) else permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }
    // 人点的就是「通话」:进来直接打,不用再点一次。已经在通话中(划走又回来)就接着看那一通。
    var dialed by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!dialed && controller == null) call()
        dialed = true
    }

    // 通话结束就自动退回上一屏。停在一块写着"已结束"的表盘上没有意义,而且用户下一步
    // 一定是划走。
    // 离开这一屏就把上一通的失败提示收起来，下次打开不该看到陈年旧账。
    DisposableEffect(Unit) { onDispose { VoiceCallService.clearFailure() } }

    // 正常结束（自己挂断、对端挂断）直接退；失败要留在屏幕上让人看见原因。
    LaunchedEffect(ui?.state) {
        if (ui?.state == CallState.ENDED && CallEndNotice.of(ui.endedReason) == null) onBack()
    }

    // 通话在服务里结束时服务会马上停、控制器随之置空，界面读不到 ui 了；
    // 这时用服务留下的 lastFailure。
    val failure = ui?.takeIf { it.state == CallState.ENDED }?.let { CallEndNotice.of(it.endedReason) }
        ?: lastFailure.takeIf { ui == null }

    Box(
        modifier = Modifier.fillMaxSize().background(SpaceBlack),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(horizontal = 16.dp),
        ) {
            Text(
                text = if (failure.isNullOrEmpty()) statusLabel(ui?.state) else "没打通",
                style = MaterialTheme.typography.title3,
                color = WhitePrimary,
                textAlign = TextAlign.Center,
            )

            // AI 回推的文字。它不是本地识别的结果 —— 手表上不跑识别,这是 AI 那边
            // 听到/说到哪儿的实时反馈,也是"除了说话之外还能看见点什么"的那一半。
            val transcript = ui?.transcript.orEmpty()
            if (transcript.isNotEmpty() && !isAmbient) {
                Text(
                    text = transcript,
                    style = MaterialTheme.typography.body2,
                    color = WhiteSecondary,
                    textAlign = TextAlign.Center,
                    maxLines = 3,
                )
            }

            // 通话里交给智能体的事做到哪了:「在做:… / 做完了:…」。结果 AI 也会在电话里说。
            val agentTask = ui?.agentTask.orEmpty()
            if (agentTask.isNotEmpty() && !isAmbient) {
                Text(
                    text = agentTask,
                    style = MaterialTheme.typography.caption2,
                    color = WhiteSecondary,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                )
            }

            if (!failure.isNullOrEmpty()) {
                // 失败原因必须显示出来。「通话失败」四个字是最难排查的一类提示:
                // 没给麦克风权限、网关没连上、后端没配 key,处置完全不同。
                Text(
                    text = failure,
                    style = MaterialTheme.typography.body2,
                    color = WhiteSecondary,
                    textAlign = TextAlign.Center,
                    maxLines = 3,
                )
            }

            if (!isAmbient) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    when (ui?.state) {
                        CallState.DIALING, CallState.IN_CALL -> {
                            RoundButton(Icons.Default.CallEnd, "挂断", 52.dp, main = true) { VoiceCallService.hangup(context) }
                            RoundButton(if (ui.muted) Icons.Default.MicOff else Icons.Default.Mic, if (ui.muted) "取消静音" else "静音", 52.dp) {
                                controller?.setMuted(ui.muted.not())
                            }
                        }
                        else -> RoundButton(Icons.Default.Call, "通话", 56.dp, main = true, onClick = call)
                    }
                }
            }
        }
    }
}

private fun statusLabel(state: CallState?): String = when (state) {
    CallState.DIALING -> "呼叫中…"
    CallState.IN_CALL -> "通话中"
    CallState.ENDED -> "已结束"
    else -> "通话"
}
