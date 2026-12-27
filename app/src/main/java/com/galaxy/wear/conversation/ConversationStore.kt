package com.galaxy.wear.conversation

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 手表上的**会话上下文**。
 *
 * 在此之前手表一条会话记录都没有
 * ================================
 * 整个手表工程里没有任何一处存过对话:46 个源文件里,`message` / `conversation` /
 * `history` 这些词一次都没出现过。表现出来就是 —— 你对着手表说一句,它回一句,
 * 抬手再看时什么都没有,连刚才问过什么都翻不出来。
 *
 * 而这不是因为数据拿不到。两个方向**本来就在线上跑**:
 *
 *  · 发:[com.galaxy.wear.data.AIPClient.sendVoiceQuery] 把转写文本送上去;
 *  · 收:服务端以 `command_result` 回来,正文在 `payload.data.text`。
 *
 * 只是收回来那条**没有任何代码读它** —— 问出去的答案到了手表就被丢掉。
 * 所以"上下文"缺的不是协议,是一个存的地方。
 *
 * ## 为什么有上限,以及为什么是丢最旧的
 * 手表存储小,而对话是只增不减的。不设上限,迟早把用户的存储吃光;
 * 满了丢最新的等于"越用越看不到刚说的话",只能丢最旧的。
 *
 * ## 为什么去重
 * 断线重连后服务端可能补发,同一条会到两次。靠 [ConversationMessage.id] 去重 ——
 * 靠"内容+时间"判重会误杀真实重复(用户确实可能连说两句一样的话)。
 *
 * 纯 Kotlin,存储抽成 [Store]:存取是纯逻辑,不该为了验证它去起一个 Android 运行时。
 */
class ConversationStore(
    private val store: Store,
    /** 最多保留多少条。超出后从最旧的开始丢。 */
    private val maxMessages: Int = DEFAULT_MAX_MESSAGES,
) {

    /** 持久化后端。实现只需保证 [write] 返回时已经落下去。 */
    interface Store {
        fun read(): List<ConversationMessage>
        fun write(messages: List<ConversationMessage>)

        /** 人清除记录的那一刻。电脑上那份还在,早于它的话不再取回来。 */
        var clearedAtMs: Long
            get() = 0L
            set(_) = Unit
    }

    private val lock = Any()

    /** 内存镜像。构造时从 [store] load 一次,之后以它为准。 */
    private val messages: MutableList<ConversationMessage> =
        store.read().sortedBy { it.timestampMs }.toMutableList()

    private val seenIds: MutableSet<String> =
        messages.mapTo(mutableSetOf()) { it.id }

    private val _snapshot = MutableStateFlow(messages.toList())

    /**
     * 可观察的全量快照,按发生时间升序 —— 和 [all] 同一份内容。
     *
     * 会话界面需要它:消息是被动到达的(agent 主动说话、命令回执),界面开着的时候
     * 来了一条,得当场出现在列表里。没有它就只能在进入界面那一刻读一次,之后这一屏
     * 是死的 —— 用户会以为"手表没收到",实际上收到了、只是没画出来。
     *
     * 每次 [append]/[clear] 都会发一份新的不可变列表,所以 Compose 的
     * collectAsState 能正确识别为新值(而不是同一个可变对象被改了、比较相等、不重组)。
     */
    val snapshot: StateFlow<List<ConversationMessage>> = _snapshot.asStateFlow()

    /**
     * 记一条。返回是否真的记进去了(false = 这条 id 已经有了)。
     *
     * 去重与裁剪都在这里做,调用方不需要知道上限是多少。
     */
    fun append(message: ConversationMessage): Boolean = synchronized(lock) {
        if (message.id.isBlank()) return false
        if (!seenIds.add(message.id)) return false

        messages.add(message)
        // 乱序到达(补传)时按发生时间归位 —— 界面按时间读,不能靠到达顺序。
        settle()
        true
    }

    /** 全部消息,按发生时间升序。 */
    fun all(): List<ConversationMessage> = synchronized(lock) { messages.toList() }

    /** 某一段会话的消息。[conversationId] 为空串时返回全部。 */
    fun conversation(conversationId: String): List<ConversationMessage> = synchronized(lock) {
        if (conversationId.isBlank()) messages.toList()
        else messages.filter { it.conversationId == conversationId }
    }

    /** 最近 [count] 条,按发生时间升序(即最后 count 条,顺序不倒置)。 */
    fun recent(count: Int): List<ConversationMessage> = synchronized(lock) {
        if (count <= 0) emptyList() else messages.takeLast(count)
    }

    /**
     * 把电脑上那条对话的最近几句并进来:电脑、手机上说过的,这里也看得到。
     *
     * 手表自己记过的那句(刚说完、刚收到时先记下的)和电脑上的是同一句,换成电脑那条,不留两份:同一个人、
     * 同样的话、隔得不久,一条对一条。智能体只发给手表的通知不在那条对话里,照样留着。
     *
     * @return 手表自己记的哪一条 → 换成了电脑的哪一条
     */
    fun merge(lines: List<ConversationMessage>): Map<String, String> = synchronized(lock) {
        val claimed = mutableMapOf<String, String>()
        val before = messages.toList()
        for (line in lines.sortedBy { it.timestampMs }) {
            if (line.timestampMs <= store.clearedAtMs) continue
            val known = messages.indexOfFirst { it.id == line.id }
            if (known >= 0) {
                messages[known] = line.copy(text = fuller(messages[known].text, line.text))
                continue
            }
            val own = messages.indexOfFirst { !it.fromCenter && sameLine(it, line) }
            if (own >= 0) {
                claimed[messages[own].id] = line.id
                seenIds.remove(messages[own].id)
                messages[own] = line.copy(text = fuller(messages[own].text, line.text))
            } else {
                messages.add(line)
            }
            seenIds.add(line.id)
        }
        if (messages != before) settle()
        claimed
    }

    /** 电脑上那条对话里已经有这句了吗(取最近几句时先到了)。 */
    fun hasFromCenter(message: ConversationMessage): Boolean = synchronized(lock) {
        messages.any { it.fromCenter && sameLine(it, message) }
    }

    /** 拿掉一条(没发出去的那句)。 */
    fun remove(id: String) = synchronized(lock) {
        if (seenIds.remove(id)) {
            messages.removeAll { it.id == id }
            settle()
        }
    }

    private fun settle() {
        messages.sortBy { it.timestampMs }
        while (messages.size > maxMessages) seenIds.remove(messages.removeAt(0).id)
        val current = messages.toList()
        store.write(current)
        _snapshot.value = current
    }

    private fun sameLine(own: ConversationMessage, line: ConversationMessage) = own.role == line.role &&
        own.text.trim().take(SAME_CHARS) == line.text.trim().take(SAME_CHARS) &&
        kotlin.math.abs(own.timestampMs - line.timestampMs) < SAME_WITHIN_MS

    /** 电脑给的长句是截短的(结尾是 …);手表已经有整句就留整句。 */
    private fun fuller(had: String, got: String) =
        if (got.endsWith("…") && had.length > got.length && had.startsWith(got.dropLast(1))) had else got

    /** 忘掉这台电脑时用:手表上那份跟着走,以后再配对照样取得回来。 */
    fun wipe() = synchronized(lock) {
        clear()
        store.clearedAtMs = 0L
    }

    /** 清空。用户主动清除历史时用。 */
    fun clear() = synchronized(lock) {
        store.clearedAtMs = maxOf(System.currentTimeMillis(), messages.lastOrNull()?.timestampMs ?: 0L)
        messages.clear()
        seenIds.clear()
        store.write(emptyList())
        _snapshot.value = emptyList()
    }

    companion object {
        /**
         * 默认上限。
         *
         * 200 条不是随手取的:手表屏幕一次显示 3~4 条,200 条够往回翻很久;
         * 而按每条平均 100 字算,总量在几十 KB 量级,对手表存储无压力。
         */
        const val DEFAULT_MAX_MESSAGES = 200

        /** 认「同一句」只比开头这么多字:电脑给的长句是截短的。 */
        private const val SAME_CHARS = 500

        /** 两边的钟有偏差,一整轮也可能做上半天才记下。 */
        private const val SAME_WITHIN_MS = 60 * 60 * 1000L
    }
}
