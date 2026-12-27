package com.galaxy.wear.ui.screens

import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import androidx.wear.compose.material.*
import androidx.wear.input.RemoteInputIntentHelper
import com.galaxy.wear.network.HoldWifi
import com.galaxy.wear.GalaxyWearApplication
import com.galaxy.wear.auth.PairLeave
import com.galaxy.wear.auth.PairingMessages
import com.galaxy.wear.data.AIPConnectionState
import com.galaxy.wear.network.AwayFromHome
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel

/**
 * SettingsScreen — Server config & connection status
 *
 * - Server URL input
 * - Token (obscured)
 * - Connect / Disconnect
 * - Connection state indicator
 *
 * W4-FIX: Added isAmbient parameter for low-power UI.
 * W5-FIX: Added onRotaryScrollEvent for crown-based scrolling.
 * W10-FIX: URL/Token persisted via EncryptedSharedPreferences.
 */
@Composable
fun SettingsScreen(
    isAmbient: Boolean = false,
    onBack: () -> Unit,
    // STAGE-2b: 进入设备流(RFC 8628)登录界面。默认空实现,保持既有调用点兼容。
    onLogin: () -> Unit = {}
) {
    val context = LocalContext.current
    val app = context.applicationContext as GalaxyWearApplication
    val scope = rememberCoroutineScope()

    val connectionState by app.connectionState.collectAsState()

    // SECURITY-FIX: Use EncryptedSharedPreferences to protect auth_token and server_url.
    // Replaces plaintext SharedPreferences with AES256-GCM encrypted storage.
    val prefs = remember {
        try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                "galaxy_config",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            // Fallback to plaintext only on devices that don't support encrypted prefs
            android.util.Log.w("SettingsScreen", "EncryptedSharedPreferences init failed, using plaintext fallback: ${e.message}")
            context.getSharedPreferences("galaxy_config", Context.MODE_PRIVATE)
        }
    }

    HoldWifi()
    var serverUrl by remember {
        mutableStateOf(prefs.getString("server_url", "") ?: "")
    }
    var token by remember {
        mutableStateOf(prefs.getString("auth_token", "") ?: "")
    }
    var isConnecting by remember { mutableStateOf(false) }
    // CRITICAL-FIX: Track discovery job to debounce rapid clicks — prevents
    // launching multiple parallel discoverGateway coroutines.
    var discoverJob by remember { mutableStateOf<Job?>(null) }

    // W10-FIX: Save settings when changed
    fun saveSettings() {
        prefs.edit()
            .putString("server_url", serverUrl)
            .putString("auth_token", token)
            .apply()
    }

    // 手表手动输入:用 Wear RemoteInput 弹系统输入(语音/手写/键盘),把结果回填。
    // 此前"服务器"/"令牌"两个 chip 的 onClick 是空的 → 手表填不了任意自建 V2 地址/令牌,
    // 只能靠预设(localhost/100.64.0.1),连不到真实 IP。补上真正的手动输入,补齐"能连"的一环。
    val urlLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        // 真 bug 修复:取消/划掉系统输入界面时 result.data 为 null,而
        // RemoteInput.getResultsFromIntent 内部直接 intent.getClipData() → NPE 崩溃。
        // 先判空再解析(Compose 层无法 JVM 单测,依赖 android.app.RemoteInput)。
        val entered = result.data?.let { RemoteInput.getResultsFromIntent(it) }
            ?.getCharSequence("wear_server_url")?.toString()?.trim()
        if (!entered.isNullOrEmpty()) {
            serverUrl = entered
            saveSettings()
        }
    }
    val tokenLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        // 真 bug 修复:同上,null Intent 防 NPE。
        val entered = result.data?.let { RemoteInput.getResultsFromIntent(it) }
            ?.getCharSequence("wear_auth_token")?.toString()?.trim()
        if (!entered.isNullOrEmpty()) {
            token = entered
            saveSettings()
        }
    }
    fun launchTextInput(
        launcher: androidx.activity.result.ActivityResultLauncher<Intent>,
        key: String,
        label: String
    ) {
        val remoteInput = RemoteInput.Builder(key).setLabel(label).build()
        val intent = RemoteInputIntentHelper.createActionRemoteInputIntent()
        RemoteInputIntentHelper.putRemoteInputsExtra(intent, listOf(remoteInput))
        launcher.launch(intent)
    }

    // Reset isConnecting when connection state changes from CONNECTING
    LaunchedEffect(connectionState) {
        if (connectionState != AIPConnectionState.CONNECTING) {
            isConnecting = false
        }
    }

    // W5-FIX: Shared list state for PositionIndicator and rotary scrolling
    val listState = rememberScalingLazyListState()

    Scaffold(
        vignette = { Vignette(vignettePosition = VignettePosition.TopAndBottom) },
        positionIndicator = { PositionIndicator(scalingLazyListState = listState) }
    ) {
        ScalingLazyColumn(
            // W5-FIX: Handle rotary (crown) scroll events
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .onRotaryScrollEvent { event ->
                    scope.launch {
                        listState.scrollBy(event.verticalScrollPixels)
                    }
                    true
                },
            horizontalAlignment = Alignment.CenterHorizontally,
            state = listState,
        ) {
            item {
                Text(
                    text = "设置",
                    style = MaterialTheme.typography.title1,
                    color = MaterialTheme.colors.onBackground,
                    modifier = Modifier.padding(top = 8.dp, bottom = 8.dp)
                )
            }

            // 凭据存储降级告警。
            //
            // EncryptedSharedPreferences 初始化失败时会退回明文 SharedPreferences,
            // auth_token 就是裸存的。此前这件事只有 logcat 里一行 Log.e —— 用户
            // 完全无从知道自己的令牌没有被加密。既然选择了"降级而不是崩溃"
            // (少数机型不支持 AndroidKeyStore),那降级本身就必须是可见的。
            if (app.isCredentialStorageDegraded()) {
                item {
                    Text(
                        text = "⚠ 凭据未加密存储",
                        style = MaterialTheme.typography.caption1,
                        color = Color(0xFFFFB4A9),
                        modifier = Modifier.padding(horizontal = 12.dp)
                    )
                }
                item {
                    Text(
                        text = "本机不支持加密存储，登录令牌以明文保存。" +
                            "请勿在共用或已 root 的设备上登录。",
                        style = MaterialTheme.typography.caption3,
                        color = Color(0xFF9A9A9A),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp)
                    )
                }
            }

            // Connection status indicator
            item {
                val (statusColor, statusText) = when (connectionState) {
                    AIPConnectionState.AUTHENTICATED -> Color(0xFFE0E0E0) to "已连接"
                    AIPConnectionState.CONNECTED -> Color(0xFF808080) to "连接中"
                    AIPConnectionState.CONNECTING -> Color(0xFF666666) to "正在连接"
                    AIPConnectionState.ERROR -> Color(0xFFCF6679) to "错误"
                    AIPConnectionState.DISCONNECTED -> Color(0xFF444444) to "未连接"
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(bottom = 12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .background(statusColor, androidx.compose.foundation.shape.CircleShape)
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.caption2,
                        color = statusColor
                    )
                }
            }

            // Server URL input (simulated with chip for watch)
            item {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "服务器",
                        style = MaterialTheme.typography.caption3,
                        color = Color(0xFF666666),
                        modifier = Modifier.padding(bottom = 4.dp)
                    )
                    // On a real watch, use a dedicated input screen
                    // Here we show a chip that would open an input dialog
                    Chip(
                        onClick = {
                            launchTextInput(urlLauncher, "wear_server_url", "服务器 ws(s)://IP:9000")
                        },
                        label = {
                            Text(
                                text = serverUrl.ifEmpty { "点击设置服务器地址" },
                                style = MaterialTheme.typography.caption1,
                                maxLines = 1
                            )
                        },
                        colors = ChipDefaults.secondaryChipColors(),
                        modifier = Modifier.fillMaxWidth(0.9f)
                    )
                }
            }

            item { Spacer(modifier = Modifier.height(8.dp)) }

            // Token input
            item {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "令牌",
                        style = MaterialTheme.typography.caption3,
                        color = Color(0xFF666666),
                        modifier = Modifier.padding(bottom = 4.dp)
                    )
                    Chip(
                        onClick = {
                            launchTextInput(tokenLauncher, "wear_auth_token", "令牌 Token")
                        },
                        label = {
                            Text(
                                text = if (token.isEmpty()) "点击设置 Token" else "••••••••",
                                style = MaterialTheme.typography.caption1
                            )
                        },
                        colors = ChipDefaults.secondaryChipColors(),
                        modifier = Modifier.fillMaxWidth(0.9f)
                    )
                }
            }

            item { Spacer(modifier = Modifier.height(12.dp)) }

            // Connect / Disconnect buttons
            item {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (connectionState == AIPConnectionState.DISCONNECTED ||
                        connectionState == AIPConnectionState.ERROR
                    ) {
                        Button(
                            onClick = {
                                if (serverUrl.isNotEmpty() && token.isNotEmpty()) {
                                    isConnecting = true
                                    // W10-FIX: Save before connecting
                                    saveSettings()
                                    app.connect(serverUrl, token)
                                    // Note: isConnecting is cleared by connectionState observer
                                }
                            },
                            enabled = serverUrl.isNotEmpty() && token.isNotEmpty() && !isConnecting,
                            modifier = Modifier.size(ButtonDefaults.LargeButtonSize)
                        ) {
                            Text("连接", style = MaterialTheme.typography.button)
                        }
                    } else {
                        Button(
                            onClick = {
                                scope.launch {
                                    app.disconnect()
                                }
                            },
                            colors = ButtonDefaults.primaryButtonColors(
                                backgroundColor = Color(0xFF444444)
                            ),
                            modifier = Modifier.size(ButtonDefaults.LargeButtonSize)
                        ) {
                            Text("断开", style = MaterialTheme.typography.button)
                        }
                    }
                }
            }

            // Auto-discovery + Quick preset URLs
            item {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "网络 (${app.getNetworkStatus()})",
                    style = MaterialTheme.typography.caption3,
                    color = Color(0xFF555555),
                    modifier = Modifier.padding(bottom = 4.dp)
                )
            }

            // ONE-TAP DISCOVERY: mDNS LAN → Tailscale
            item {
                var isDiscovering by remember { mutableStateOf(false) }
                CompactChip(
                    onClick = {
                        // CRITICAL-FIX: Cancel previous discovery job before starting a new one
                        discoverJob?.cancel()
                        isDiscovering = true
                        discoverJob = scope.launch {
                            try {
                                val found = app.discoverGateway()
                                if (found != null) {
                                    serverUrl = found
                                    // W10-FIX: Auto-save discovered URL
                                    saveSettings()
                                } else {
                                    // CRITICAL-FIX: Notify user when auto-discovery fails.
                                    // Previously returned null silently leaving user confused.
                                    Toast.makeText(context, PairingMessages.gatewayNotFoundText(), Toast.LENGTH_LONG).show()
                                }
                            } catch (e: Exception) {
                                // FIX: Prevent isDiscovering from staying true forever
                                Toast.makeText(context, "发现失败: ${e.message}", Toast.LENGTH_SHORT).show()
                            } finally {
                                isDiscovering = false
                            }
                        }
                    },
                    label = {
                        Text(
                            if (isDiscovering) "扫描中..." else "自动发现网关",
                            style = MaterialTheme.typography.caption3
                        )
                    },
                    colors = ChipDefaults.primaryChipColors()
                )
            }

            // 这里原先有「本地」「Tailscale」两个预设按钮，一点就把地址写成
            // `wss://localhost:9000` / `wss://100.64.0.1:9000` 并存盘 —— 两个都是陷阱：
            // 手表上的 localhost 是它自己；100.64.0.1 要手表有 VPN 才拨得通（Wear OS 装不了），
            // 且网关默认说明文 ws，`wss://` 也握不上。地址靠「自动发现」或配对拿到，
            // 或者手填，不再给一键写入错地址的捷径。

            // 配对入口：同一个 Wi-Fi 里那一页自己找电脑；不在一个网络里才要先在上面填地址，再输配对码。
            item {
                Spacer(modifier = Modifier.height(8.dp))
                Chip(
                    onClick = onLogin,
                    label = {
                        Text("连接电脑", style = MaterialTheme.typography.caption1)
                    },
                    secondaryLabel = {
                        Text("同一个 Wi-Fi 里自动找到", style = MaterialTheme.typography.caption3)
                    },
                    colors = ChipDefaults.primaryChipColors(),
                    modifier = Modifier.fillMaxWidth(0.9f)
                )
            }

            // 只带手表出门也连得上：登录页在电脑上打开，手表这边点一下就行
            item {
                val step by app.awayFromHome.step.collectAsState()
                AwayFromHome.text(step)?.let { text ->
                    Spacer(modifier = Modifier.height(8.dp))
                    Chip(
                        onClick = {
                            when {
                                step != AwayFromHome.Step.SIGN_IN && step != AwayFromHome.Step.WRONG_ACCOUNT -> Unit
                                connectionState != AIPConnectionState.AUTHENTICATED ->
                                    Toast.makeText(context, "先在家连上电脑", Toast.LENGTH_SHORT).show()
                                else -> app.awayFromHome.signIn()
                            }
                        },
                        label = { Text("出门也能连", style = MaterialTheme.typography.caption1) },
                        secondaryLabel = { Text(text, style = MaterialTheme.typography.caption3) },
                        colors = ChipDefaults.secondaryChipColors(),
                        modifier = Modifier.fillMaxWidth(0.9f)
                    )
                }
            }

            // 解除配对：退出也是这块表自己的事。点一次变成「再点一次确认」，第二次才做。
            if (app.isPaired()) {
                item {
                    var confirming by remember { mutableStateOf(false) }
                    var leaving by remember { mutableStateOf(false) }
                    Spacer(modifier = Modifier.height(8.dp))
                    CompactChip(
                        onClick = {
                            if (leaving) return@CompactChip
                            if (!confirming) {
                                confirming = true
                                return@CompactChip
                            }
                            leaving = true
                            scope.launch {
                                try {
                                    val outcome = app.unpair()
                                    token = prefs.getString("auth_token", "") ?: ""
                                    Toast.makeText(context, PairLeave.text(outcome), Toast.LENGTH_LONG).show()
                                } finally {
                                    leaving = false
                                    confirming = false
                                }
                            }
                        },
                        label = {
                            Text(
                                when {
                                    leaving -> "解除中..."
                                    confirming -> "再点一次确认解除"
                                    else -> "解除配对"
                                },
                                style = MaterialTheme.typography.caption3
                            )
                        },
                        colors = ChipDefaults.secondaryChipColors()
                    )
                }
            }

            item {
                Spacer(modifier = Modifier.height(12.dp))
                CompactChip(
                    onClick = onBack,
                    label = { Text("返回", style = MaterialTheme.typography.caption2) },
                    colors = ChipDefaults.secondaryChipColors()
                )
            }
        }
    }
}
