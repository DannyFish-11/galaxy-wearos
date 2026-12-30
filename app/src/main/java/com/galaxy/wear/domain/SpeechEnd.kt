package com.galaxy.wear.domain

/**
 * 录音时判断一句话说完没有。每隔一小会儿喂一次音量,开口之后静下来够久就算说完。
 *
 * 门槛跟着环境走:取到目前为止最安静的那一下当底噪,街上和屋里用同一套数。
 *
 * 纯 Kotlin,不碰 Android。
 */
class SpeechEnd {
    enum class Verdict { LISTENING, DONE, NOTHING }

    private var floor = Int.MAX_VALUE
    private var spokeAt: Long? = null

    /** [level]:这一小段里最大的振幅(0–32767)。[atMs]:从开始录到现在多久。 */
    fun feed(level: Int, atMs: Long): Verdict {
        if (level > 0) floor = minOf(floor, level) // 刚打开麦克风的头一下常是 0,不能当底噪
        if (floor != Int.MAX_VALUE && level > maxOf(MIN_SPEECH, floor * 3)) spokeAt = atMs
        val last = spokeAt
        return when {
            last == null -> if (atMs >= NOTHING_MS) Verdict.NOTHING else Verdict.LISTENING
            atMs - last >= QUIET_MS || atMs >= LONGEST_MS -> Verdict.DONE
            else -> Verdict.LISTENING
        }
    }

    companion object {
        private const val MIN_SPEECH = 900
        /** 说话中间会停顿想词,短了会把一句话截成两半。 */
        const val QUIET_MS = 1_600L
        const val NOTHING_MS = 7_000L
        const val LONGEST_MS = 60_000L
    }
}
