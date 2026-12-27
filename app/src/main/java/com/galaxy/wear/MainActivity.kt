package com.galaxy.wear

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleObserver
import androidx.navigation.NavHostController
import androidx.wear.ambient.AmbientLifecycleObserver
import androidx.wear.compose.material.*
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import com.galaxy.wear.auth.PairClaimClient
import com.galaxy.wear.domain.HomeStatus
import com.galaxy.wear.service.GalaxyWearService
import com.galaxy.wear.ui.screens.PairClaimScreen
import com.galaxy.wear.ui.screens.CallScreen
import com.galaxy.wear.ui.screens.ConversationScreen
import com.galaxy.wear.ui.screens.DevicesScreen
import com.galaxy.wear.ui.screens.HomeScreen
import com.galaxy.wear.ui.screens.SettingsScreen
import com.galaxy.wear.ui.screens.VoiceScreen
import com.galaxy.wear.ui.theme.GalaxyWearTheme
import com.ufo.galaxy.shared.protocol.DeviceIdProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive

/**
 * Main Wear OS Activity — Galaxy Watch Entry Point
 *
 * W3-FIX: Added lifecycle-aware coroutine scope to prevent Activity leaks.
 * W4-FIX: Added AmbientLifecycleObserver for Always-on display support.
 *
 * Navigation:
 *   home → agents → voice → settings
 * All screens follow Wear OS circular design guidelines.
 */
class MainActivity : ComponentActivity() {

    // W3-FIX: Activity-bound coroutine scope, cancelled in onDestroy()
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // W4-FIX: Ambient mode state — controls low-power UI
    val isAmbient = mutableStateOf(false)

    // W3-FIX: LifecycleObserver to auto-cancel UI coroutines on destroy
    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) {
            activityScope.cancel()
        }
    }

    // ROUND-2-FIX: Android 13+ requires a runtime request for POST_NOTIFICATIONS;
    // declaring it in the manifest alone is not enough. Without the grant, the
    // HITL decision notifications (and the foreground-service status
    // notification) are silently suppressed by the system.
    //
    // 改成 RequestMultiplePermissions:可打扰性传感新增了 BODY_SENSORS,而
    // 单权限 launcher 连着 launch 两次时,第二次会在第一个对话框还挂着的时候
    // 被系统丢掉 —— 那样 BODY_SENSORS 永远问不出来。一次问完不存在这个竞态。
    private val permissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        results.forEach { (permission, granted) ->
            if (granted) return@forEach
            when (permission) {
                android.Manifest.permission.POST_NOTIFICATIONS ->
                    android.util.Log.w("MainActivity", "POST_NOTIFICATIONS denied — decision/status notifications will be hidden")
                android.Manifest.permission.BODY_SENSORS ->
                    // 如实标注:拒绝不会让功能瘫掉,只是心率那一路退出加权、
                    // 可打扰性判断的 confidence 变低。
                    android.util.Log.w("MainActivity", "BODY_SENSORS denied — 可打扰性判断将只用运动/亮屏证据,置信度降低;智能体测不了心率")
                android.Manifest.permission.ACTIVITY_RECOGNITION ->
                    android.util.Log.w("MainActivity", "ACTIVITY_RECOGNITION denied — 智能体读不了步数")
                else ->
                    android.util.Log.w("MainActivity", "权限被拒: $permission")
            }
        }
        // 给了 / 没给心率、计步,手表能替智能体做的动作跟着变
        (application as GalaxyWearApplication).refreshMemberActions()
    }

    /** 首次启动时一次性把缺的运行时权限问全。 */
    private fun requestMissingPermissions() {
        val wanted = buildList {
            if (android.os.Build.VERSION.SDK_INT >= 33) add(android.Manifest.permission.POST_NOTIFICATIONS)
            add(android.Manifest.permission.BODY_SENSORS)
            // 智能体问「我今天走了多少步」
            add(android.Manifest.permission.ACTIVITY_RECOGNITION)
        }
        val missing = wanted.filter {
            checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    }

    override fun onResume() {
        super.onResume()
        // 打开 App 就是要用:没连着现在就去连
        (application as GalaxyWearApplication).reconnectNow(waiting = true)
        // 用户可能刚在系统设置里改了心率 / 计步权限
        (application as GalaxyWearApplication).refreshMemberActions()
        // 心率权限是服务起来之后才给的:从界面再起一次,把 health 类型补上(App 在后台时也测得到心率)
        GalaxyWearService.upgradeIfNeeded(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // ROUND-2-FIX + 可打扰性传感:首次启动一次性请求通知与心率权限。
        requestMissingPermissions()

        // 拉起常驻服务。应用在前台时启动前台服务是被允许的；等到后台再启动会被 Android 12+ 拒绝。
        // 此前只有开机 / 覆盖安装才会拉它，装完不重启就一直没有 —— 进程没有保活，抬腕之外的时间
        // 连接随进程被回收而断。
        GalaxyWearService.start(this, fromVisibleUi = true)

        // W3-FIX: Register lifecycle observer for leak prevention
        lifecycle.addObserver(lifecycleObserver)

        // W4-FIX: Register AmbientLifecycleObserver for Always-on display
        // Using Wear OS androidx.wear:wear AmbientLifecycleObserver (type-safe, no reflection)
        val ambientObserver = AmbientLifecycleObserver(
            this,
            object : AmbientLifecycleObserver.AmbientLifecycleCallback {
                override fun onEnterAmbient(ambientDetails: AmbientLifecycleObserver.AmbientDetails) {
                    isAmbient.value = true
                }
                override fun onExitAmbient() {
                    isAmbient.value = false
                }
                override fun onUpdateAmbient() {
                    // Low-power periodic update (every 60s in ambient)
                }
            }
        )
        lifecycle.addObserver(ambientObserver)

        setContent {
            GalaxyWearTheme {
                val navController = rememberSwipeDismissableNavController()
                val app = application as GalaxyWearApplication
                // 单实例 PairClaimClient，供 "auth" 路由的短码接入使用。
                val pairClaimClient = remember { PairClaimClient(app) }
                // FIX: close the manager's Ktor HttpClient when the Activity
                // composition is destroyed — previously it leaked for the
                // process lifetime once the auth screen was opened.
                DisposableEffect(pairClaimClient) {
                    onDispose { pairClaimClient.dispose() }
                }
                val connection by app.connectionState.collectAsState()
                val needsRepair by app.needsRepair.collectAsState()
                val islandItems by app.islandItems.collectAsState()
                val paired by app.paired.collectAsState()
                val homeStatus = HomeStatus.of(connection, needsRepair, pending = islandItems.size, paired = paired)
                // W4-FIX: Read ambient state to control animations
                val ambient by isAmbient

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black)
                ) {
                    SwipeDismissableNavHost(
                        navController = navController,
                        startDestination = "home",
                        modifier = Modifier.fillMaxSize()
                    ) {
                        composable("home") {
                            HomeScreen(
                                status = homeStatus,
                                isAmbient = ambient,
                                onDevices = { navController.navigate("agents") },
                                onVoice = { navController.navigate("voice") },
                                onCall = { navController.navigate("call") },
                                onConversation = { navController.navigate("conversation") },
                                onSettings = { navController.navigate("settings") },
                                onRepair = { navController.navigate("auth") },
                                islandItems = islandItems,
                            )
                        }
                        composable("agents") {
                            DevicesScreen(
                                isAmbient = ambient,
                                onBack = { navController.popBackStack() }
                            )
                        }
                        composable("voice") {
                            VoiceScreen(
                                isAmbient = ambient,
                                // 说完就到会话页等回答,在那里接着说
                                onAsked = { navController.navigate("conversation") { popUpTo("home") } },
                                onBack = { navController.popBackStack() }
                            )
                        }
                        // 实时通话。与 "voice"(按住说话,一问一答)是两条路:那条适合
                        // 说一句就完事,这条适合像打电话一样来回聊。
                        composable("call") {
                            CallScreen(
                                isAmbient = ambient,
                                onBack = { navController.popBackStack() }
                            )
                        }
                        // 会话记录。手表此前是一次性的:说一句答一句,答完就没了 ——
                        // 这一屏是唯一能回答"它刚才说什么来着"的地方。
                        composable("conversation") {
                            ConversationScreen(isAmbient = ambient)
                        }
                        composable("settings") {
                            SettingsScreen(
                                isAmbient = ambient,
                                onBack = { navController.popBackStack() },
                                onLogin = { navController.navigate("auth") }
                            )
                        }
                        // 设备接入界面。三仓统一到 /api/v1/pair/claim 之后，这里不再是
                        // OAuth device flow —— 同一个 Wi-Fi 里点「连接」、两边核对数字；不在一个网络里输短码。
                        composable("auth") {
                            val serverUrl = app.encryptedPrefs.getString("server_url", "") ?: ""
                            PairClaimScreen(
                                pairClaimClient = pairClaimClient,
                                serverUrl = serverUrl,
                                findComputer = app::findComputer,
                                // 必须是连 WS 时自报的那个 id —— 令牌签给它，
                                // 设备入口再拿令牌 subject 与它对一次。不一致就是
                                // "已配对却连不上"。
                                deviceId = DeviceIdProvider.getOrCreateDeviceId(app),
                                deviceName = android.os.Build.MODEL,
                                onPaired = { pairedWith ->
                                    // 令牌已由 PairClaimClient 落进 galaxy_auth；
                                    // 经 loginWithToken 桥到 connect 路径读取的那份配置并连上。
                                    pairClaimClient.storedToken()?.let {
                                        app.loginWithToken(pairedWith, it)
                                    }
                                },
                                onDone = {
                                    navController.navigate("home") {
                                        popUpTo("home") { inclusive = true }
                                    }
                                },
                                onCancelled = { navController.popBackStack() }
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        // W3-FIX: Cancel all UI coroutines to prevent Activity leaks
        if (activityScope.isActive) {
            activityScope.cancel()
        }
        lifecycle.removeObserver(lifecycleObserver)
        super.onDestroy()
    }
}
