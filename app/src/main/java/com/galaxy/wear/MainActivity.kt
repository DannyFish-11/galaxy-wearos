package com.galaxy.wear

import android.content.Intent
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
import com.galaxy.wear.service.GalaxyWearService
import com.galaxy.wear.ui.screens.PairClaimScreen
import com.galaxy.wear.ui.screens.CallScreen
import com.galaxy.wear.ui.screens.ConversationScreen
import com.galaxy.wear.ui.screens.DevicesScreen
import com.galaxy.wear.ui.screens.SettingsScreen
import com.galaxy.wear.ui.theme.GalaxyWearTheme
import com.ufo.galaxy.shared.protocol.DeviceIdProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive

/**
 * 手表 App 唯一的界面入口:打开就是对话页,其余几页(配对、通话、设备、设置)从那里进、划走就回来。
 *
 * 从「跟它说话」([TALK_NOW]:桌面图标、双击实体键、小卡片)进来时,对话页马上开始听。
 */
class MainActivity : ComponentActivity() {

    /** 被「跟它说话」叫起来、还没开始听。 */
    private val talkNow = mutableStateOf(false)
    /** 要回到对话页(点了通知,或者被叫起来说话时人正停在别的页)。 */
    private val toConversation = mutableStateOf(false)

    private fun wants(intent: Intent) {
        // 从最近任务里翻回来的是当初那个 intent,不是人又叫了一次
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        talkNow.value = intent.component?.className == TALK_NOW
        toConversation.value = talkNow.value || intent.action == ACTION_CONVERSATION
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        wants(intent)
    }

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

        if (savedInstanceState == null) wants(intent)

        // 叫起来说话的时候不拿授权框挡着,下次平常打开再问
        if (!talkNow.value) requestMissingPermissions()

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
                // W4-FIX: Read ambient state to control animations
                val ambient by isAmbient

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black)
                ) {
                    // 刚接上电脑,还没说过第一句
                    var welcome by remember { mutableStateOf(false) }
                    LaunchedEffect(toConversation.value) {
                        if (toConversation.value) {
                            welcome = false
                            navController.popBackStack("conversation", inclusive = false)
                        }
                        toConversation.value = false
                    }
                    SwipeDismissableNavHost(
                        navController = navController,
                        startDestination = "conversation",
                        modifier = Modifier.fillMaxSize()
                    ) {
                        composable("conversation") {
                            ConversationScreen(
                                isAmbient = ambient,
                                welcome = welcome,
                                onWelcomed = { welcome = false },
                                talkNow = talkNow.value,
                                onTalkStarted = { talkNow.value = false },
                                onCall = { navController.navigate("call") },
                                onDevices = { navController.navigate("agents") },
                                onSettings = { navController.navigate("settings") },
                                onPair = { navController.navigate("auth") },
                            )
                        }
                        composable("agents") {
                            DevicesScreen()
                        }
                        // 实时通话:像打电话一样来回聊。说一句、等一句的在对话页。
                        composable("call") {
                            CallScreen(
                                isAmbient = ambient,
                                onBack = { navController.popBackStack() }
                            )
                        }
                        composable("settings") {
                            SettingsScreen(
                                isAmbient = ambient,
                                onBack = { navController.popBackStack() },
                                onLogin = { navController.navigate("auth") },
                                onConversation = { navController.popBackStack("conversation", inclusive = false) },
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
                                away = app.awayFromHome.step,
                                onTurnOnAway = app::turnOnAway,
                                onDone = {
                                    welcome = true
                                    navController.popBackStack("conversation", inclusive = false)
                                },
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

    companion object {
        /** 点通知进来:回到对话页。 */
        const val ACTION_CONVERSATION = "com.galaxy.wear.CONVERSATION"
        /** 清单里「跟它说话」那个桌面入口(activity-alias)。 */
        const val TALK_NOW = "com.galaxy.wear.TalkNow"
    }
}
