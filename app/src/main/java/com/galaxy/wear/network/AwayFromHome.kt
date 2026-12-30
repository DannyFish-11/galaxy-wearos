package com.galaxy.wear.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 只带手表出门还连不连得上电脑,差哪一步;以及用免费的 Tailscale 账号登录的那一步。
 *
 * 手表上没有浏览器,所以登录网址经现有的连接交给电脑([send]),由电脑打开,人在电脑上点一下确认。
 * 自己有 headscale 的不用登录:钥匙配对时就给了。
 *
 * 不碰 Android(同 [TailnetProtocol] 的规矩),进程、存储、网络都由调用方给。
 */
class AwayFromHome(
    private val scope: CoroutineScope,
    private val node: Node,
    /** 差哪一步:电脑有没有内网地址、这块表登录过没有。登录进行中不看它。 */
    private val now: () -> Step,
    /** 把登录网址交给电脑。 */
    private val send: suspend (url: String) -> Unit,
    /** 经内网够不够得着电脑:登了别的账号就够不着。 */
    private val reaches: suspend (listen: String) -> Boolean,
    private val onSignedIn: () -> Unit,
    private val waitMs: Long = WAIT_MS,
) {
    enum class Step {
        /** 没配对,或者这块表跑不了内网程序。 */
        UNAVAILABLE,

        /** 电脑自己还没进内网。 */
        COMPUTER_FIRST,
        SIGN_IN,

        /** 登录页已经交给电脑,等人点。 */
        WAITING,

        /** 登好了,但在那个账号里找不到电脑。 */
        WRONG_ACCOUNT,
        READY,
    }

    /** 子进程的管家([TailnetDaemon])里登录要用到的几样。 */
    interface Node {
        val state: StateFlow<TailnetDaemon.State>
        fun signIn()
        fun forget()
    }

    private val _step = MutableStateFlow(now())
    val step: StateFlow<Step> = _step.asStateFlow()
    private var job: Job? = null
    val signingIn: Boolean get() = job?.isActive == true

    /** 情况变了(配对、电脑换了地址、登录过期),重新看一遍。 */
    fun refresh() {
        if (!signingIn) _step.value = now()
    }

    fun cancel() {
        job?.cancel()
        job = null
    }

    @Synchronized
    fun signIn() {
        if (signingIn) return
        _step.value = Step.WAITING
        job = scope.launch {
            var outcome: Step? = null
            try {
                node.forget() // 登到一半的、别的服务器的身份都不要
                node.signIn()
                val ready = withTimeoutOrNull(waitMs) {
                    node.state.onEach { if (it is TailnetDaemon.State.Login) send(it.url) }
                        .first { it is TailnetDaemon.State.Ready } as TailnetDaemon.State.Ready
                }
                if (ready != null && reaches(ready.listen)) onSignedIn() else {
                    node.forget()
                    if (ready != null) outcome = Step.WRONG_ACCOUNT
                }
            } finally {
                _step.value = outcome ?: now()
            }
        }
    }

    companion object {
        /** 没人去点就停下,不让手表一直开着无线电等。 */
        const val WAIT_MS = 10L * 60L * 1000L

        /** 电脑自己还没进内网时,替人对智能体说的那句(它会在电脑上打开登录页)。 */
        const val ASK_THE_COMPUTER = "我要让手表出门也能连"

        fun text(step: Step): String? = when (step) {
            Step.UNAVAILABLE -> null
            Step.COMPUTER_FIRST -> "电脑要先登录 Tailscale，点一下让它打开登录页"
            Step.SIGN_IN -> "在电脑上登录 Tailscale，点一下确认"
            Step.WAITING -> "电脑上打开了登录页,点一下确认"
            Step.WRONG_ACCOUNT -> "这个账号里找不到电脑,换成电脑的账号重来"
            Step.READY -> "已开启"
        }
    }
}
