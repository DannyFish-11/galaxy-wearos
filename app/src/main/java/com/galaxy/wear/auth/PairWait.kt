package com.galaxy.wear.auth

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * 等人在电脑上点「接入」。
 *
 * 第一次配对要人在电脑上点一下才算数。没点之前网关回 `pending: true`，这边拿**同一份凭据**接着问；
 * 等的时候偶尔断一下不算失败 —— 再问，网关给的是同一个结果。
 */
object PairWait {

    data class Answer(val status: Int, val body: JsonObject?) {
        val waiting: Boolean get() = body?.get("pending")?.jsonPrimitive?.booleanOrNull == true

        /** 没带码来请求时，两边屏幕要核对的那个数字；凭码来的没有。 */
        val number: String? get() = body?.get("number")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    }

    /** 网关那边等人点 5 分钟，这边多留一点收结果。 */
    private const val MAX_ASKS = 330
    private const val MAX_MISSES = 5

    /** 一直问到有结果；等太久了返回最后那次的「还在等」。第一次就问不通的照原样抛出去。 */
    suspend fun untilAnswered(onWaiting: (number: String?) -> Unit, againMs: Long = 1_000, ask: suspend () -> Answer): Answer {
        var last = ask()
        if (!last.waiting) return last
        onWaiting(last.number)
        var misses = 0
        repeat(MAX_ASKS) {
            delay(againMs)
            try {
                last = ask()
                misses = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (++misses > MAX_MISSES) throw e
            }
            if (!last.waiting) return last
        }
        return last
    }
}
