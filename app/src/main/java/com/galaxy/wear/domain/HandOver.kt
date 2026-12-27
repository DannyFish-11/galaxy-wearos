package com.galaxy.wear.domain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 在 [waitMs] 之内把一句话交出去:等连上([connected]),再发([send])。交出去了返回 true。
 *
 * [send] 抛异常 = 这句话没有交出去,所以可以再试,不会说两遍。要再试是因为换网络那一下(Wi-Fi 和蜂窝之间)
 * 旧连接已经断了、状态还写着「已连接」:这时放弃,人看到的是「连不上电脑」,而新连接几秒后就好了。
 */
suspend fun handOver(waitMs: Long, connected: suspend () -> Unit, send: suspend () -> Unit): Boolean =
    withTimeoutOrNull(waitMs) {
        while (true) {
            connected()
            try {
                send()
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                delay(500)
            }
        }
        true
    } ?: false
