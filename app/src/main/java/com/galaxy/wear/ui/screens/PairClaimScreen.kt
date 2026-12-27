package com.galaxy.wear.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.ButtonDefaults
import androidx.wear.compose.material.CircularProgressIndicator
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.galaxy.wear.auth.PairClaimClient
import com.galaxy.wear.auth.PairingMessages
import com.galaxy.wear.network.HoldWifi
import com.ufo.galaxy.network.GatewayDiscovery
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * PairClaimScreen — 手表侧的接入界面。
 *
 * 用户要做的事
 * ============
 * 同一个 Wi-Fi 里：打开这一页就找到电脑，点「连接」，两边数字对得上就在电脑上点「接入」。不用输任何东西。
 * 不在同一个网络、或者没找到：输电脑上给的 6 位短码。
 *
 * 为什么敢让人在手表上输 6 个字符
 * ==============================
 * 短码的字符集刻意去掉了 0/O/1/I/L 这些易混字符（见 V2 侧
 * `core/agent_card._CODE_ALPHABET`），就是为了能被口述、能在小屏上输。
 * 这里再配一个 5×6 的字符网格，不依赖系统键盘 —— 圆屏上的系统键盘会盖掉大半个
 * 屏幕，输到一半看不见已输入的内容。
 *
 * @param serverUrl 设置里存着的网关地址；没找到电脑、要输短码时用它。
 * @param onPaired 接上就调用，立刻开始连。参数是接上的那个地址 —— 之后就连它，不是设置里原来那个。
 * @param onDone 这一页可以关了。
 */
@Composable
fun PairClaimScreen(
    pairClaimClient: PairClaimClient,
    serverUrl: String,
    findComputer: suspend () -> GatewayDiscovery.Found?,
    deviceId: String,
    deviceName: String? = null,
    onPaired: (serverUrl: String) -> Unit,
    onDone: () -> Unit,
    onCancelled: () -> Unit,
) {
    val scope = rememberCoroutineScope()

    var code by remember { mutableStateOf("") }
    var withCode by remember { mutableStateOf(false) }
    var found by remember { mutableStateOf<GatewayDiscovery.Found?>(null) }
    var busy by remember { mutableStateOf(false) }
    // 网关收下了，正等人在电脑上点「接入」；number 是要核对的数字（凭码来的没有）
    var waitingForClick by remember { mutableStateOf(false) }
    var number by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    // 配对成功、但出门直连没开成时的说明：不直接跳走，让人看到原因
    var notice by remember { mutableStateOf<String?>(null) }

    val address = found?.wsUrl ?: serverUrl

    HoldWifi()

    // 找到为止：人可能打开这一页之后才去开电脑、才连上 Wi-Fi；找到的那台连不上（换了地址）就重新找
    LaunchedEffect(found == null) {
        while (found == null) {
            found = findComputer()
            if (found == null) delay(LOOK_AGAIN_MS)
        }
    }

    fun claim(withThisCode: String?) {
        busy = true
        error = null
        scope.launch {
            val r = pairClaimClient.claim(
                serverUrl = address,
                deviceId = deviceId,
                deviceName = deviceName,
                code = withThisCode,
                nearby = withThisCode == null,
                onWaiting = { waitingForClick = true; number = it },
            )
            waitingForClick = false
            number = null
            busy = false
            if (r.ok) {
                val why = PairingMessages.tailnetNotice(r.tailnetUnavailableReason)
                onPaired(address)  // 不等人点「知道了」：手腕一放下就没人点了
                if (why == null) onDone() else notice = why
            } else {
                // 失败原因分档：可重输 / 要等 / 网络问题 —— 下一步
                // 该做的事完全不同，糊成一句"失败"等于没说。
                error = PairingMessages.claimErrorText(r.error)
                if (r.error == "need_code") withCode = true
                if (r.error == "network_error") found = null
                code = ""
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colors.background)) {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            if (busy) {
                val shown = number
                if (shown == null) {
                    CircularProgressIndicator(modifier = Modifier.size(32.dp))
                } else {
                    Text(shown, style = MaterialTheme.typography.display1, fontFamily = FontFamily.Monospace)
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    if (waitingForClick) PairingMessages.waitingText(shown) else "正在接入…",
                    style = MaterialTheme.typography.body2,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                return@Column
            }

            val tailnetNotice = notice
            if (tailnetNotice != null) {
                Text("已接入", style = MaterialTheme.typography.title3, textAlign = TextAlign.Center)
                Spacer(Modifier.height(6.dp))
                Text(
                    tailnetNotice,
                    style = MaterialTheme.typography.caption2,
                    color = MaterialTheme.colors.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = onDone,
                    modifier = Modifier.size(width = 72.dp, height = 32.dp),
                ) { Text("知道了", style = MaterialTheme.typography.caption2) }
                return@Column
            }

            if (!withCode) {
                val computer = found
                if (computer == null) CircularProgressIndicator(modifier = Modifier.size(28.dp))
                Spacer(Modifier.height(6.dp))
                Text(
                    if (computer == null) "正在找同一个 Wi-Fi 里的电脑" else computer.name ?: computer.host,
                    style = if (computer == null) MaterialTheme.typography.body2 else MaterialTheme.typography.title3,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                error?.let {
                    Spacer(Modifier.height(4.dp))
                    Text(it, style = MaterialTheme.typography.caption2, color = MaterialTheme.colors.error, textAlign = TextAlign.Center)
                }
                Spacer(Modifier.height(10.dp))
                if (computer != null) {
                    Button(onClick = { claim(null) }, modifier = Modifier.size(width = 96.dp, height = 40.dp)) {
                        Text("连接", style = MaterialTheme.typography.button)
                    }
                    Spacer(Modifier.height(6.dp))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(
                        onClick = { withCode = true; error = null },
                        colors = ButtonDefaults.secondaryButtonColors(),
                        modifier = Modifier.size(width = 72.dp, height = 32.dp),
                    ) { Text("用短码", style = MaterialTheme.typography.caption2) }
                    Button(
                        onClick = onCancelled,
                        colors = ButtonDefaults.secondaryButtonColors(),
                        modifier = Modifier.size(width = 56.dp, height = 32.dp),
                    ) { Text("退", style = MaterialTheme.typography.caption2) }
                }
                return@Column
            }

            Text(
                "输入桌面上的短码",
                style = MaterialTheme.typography.caption1,
                color = MaterialTheme.colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(6.dp))

            // 已输入的码：等宽 + 空位占位，让人一眼看出还差几个
            Text(
                text = (code + "······").take(6).toList().joinToString(" "),
                style = MaterialTheme.typography.title2,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))

            error?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.caption2,
                    color = MaterialTheme.colors.error,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(6.dp))
            }

            // 字符网格。只列短码字符集里真实存在的字符 —— 列出 0/O/1/I/L 只会
            // 让人输进一个必然被判无效的码，而每次无效都会消耗服务端的节流额度。
            CodeGrid(
                enabled = code.length < 6,
                onChar = { c ->
                    if (code.length < 6) {
                        code += c
                        error = null
                    }
                },
            )

            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(
                    onClick = { if (code.isNotEmpty()) code = code.dropLast(1) },
                    enabled = code.isNotEmpty(),
                    colors = ButtonDefaults.secondaryButtonColors(),
                    modifier = Modifier.size(width = 56.dp, height = 32.dp),
                ) { Text("删", style = MaterialTheme.typography.caption2) }

                Button(
                    // 不满 6 位就别让点：点了必然被服务端判无效，而每一次无效都会
                    // 记进那边按来源的节流，白白消耗重试额度。
                    enabled = code.length == 6,
                    onClick = { claim(code) },
                    modifier = Modifier.size(width = 72.dp, height = 32.dp),
                ) { Text("接入", style = MaterialTheme.typography.caption2) }

                Button(
                    onClick = onCancelled,
                    colors = ButtonDefaults.secondaryButtonColors(),
                    modifier = Modifier.size(width = 56.dp, height = 32.dp),
                ) { Text("退", style = MaterialTheme.typography.caption2) }
            }
        }
    }
}

private const val LOOK_AGAIN_MS = 1_500L

/**
 * 短码字符网格。
 *
 * 字符集与 V2 侧 `core/agent_card._CODE_ALPHABET` **必须一致**：那边发什么，
 * 这边就得能输什么。写成两份的话，某个字符在那边能签出来、在这边输不进去，
 * 表现成"这个码怎么都输不完整"。
 */
@Composable
private fun CodeGrid(enabled: Boolean, onChar: (Char) -> Unit) {
    val rows = CODE_ALPHABET.chunked(6)
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                row.forEach { ch ->
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(
                                if (enabled) MaterialTheme.colors.surface
                                else MaterialTheme.colors.surface.copy(alpha = 0.4f)
                            )
                            .clickable(enabled = enabled) { onChar(ch) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            ch.toString(),
                            fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace,
                            color = if (enabled) MaterialTheme.colors.onSurface else Color.Gray,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 与 V2 侧 `core/agent_card._CODE_ALPHABET` 逐字符一致。
 * 去掉了 0/O/1/I/L —— 它们在小屏上认不准，口述时也分不开。
 */
internal const val CODE_ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ"
