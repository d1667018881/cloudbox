package com.cloudbox.app.core.data.remote

import android.os.SystemClock
import okhttp3.Interceptor
import okhttp3.Response
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 全局请求节流（V61）。
 *
 * ## 为什么需要
 *
 * 风控是这套接口最大的不确定因素。现有防线是"调用点各自加延时"：
 * 直链批量解析 1~3s、收藏检查条目间延时、重试退避 —— 都是**按场景**加，
 * 以后新增一个调用点忘了加就漏了。
 *
 * 这里放在 HTTP 层做最后一道兜底：任意两次真实请求之间至少间隔 [MIN_INTERVAL_MS]，
 * 与调用点是谁无关，重试也算。并发请求会**排队**而不是同时放行
 * （先取号再 sleep，保证全局速率上限，不是各自 sleep 后一起发）。
 *
 * ## 为什么是 120ms
 *
 * 蓝奏云网页端自身的操作间隔在几百毫秒量级；同类实现普遍取 100~300ms。
 * 120ms ≈ 8 请求/秒，对本 App 的正常使用（翻页、列目录、单条操作）几乎无感，
 * 只有"一次性几十个请求"的场景才会被拉开——那正是最需要限速的场景。
 *
 * ## 位置
 *
 * 挂在拦截器链**最内层**（域名重写之后）：这样 Cookie、Referer、UA 都已就位，
 * 且重试拦截器在外层时，每次重试都会重新取号，不会"一次请求占一个号却打了三次"。
 */
@Singleton
class ThrottleInterceptor @Inject constructor() : Interceptor {

    private val lock = Any()

    /** 下一个可用时间点（[SystemClock.elapsedRealtime] 口径，单调不受改表影响） */
    private var nextSlotAt = 0L

    override fun intercept(chain: Interceptor.Chain): Response {
        val waitMs = synchronized(lock) {
            val now = SystemClock.elapsedRealtime()
            val slot = if (now > nextSlotAt) now else nextSlotAt
            nextSlotAt = slot + MIN_INTERVAL_MS
            slot - now
        }
        if (waitMs > 0) {
            try {
                Thread.sleep(waitMs)
            } catch (e: InterruptedException) {
                // 恢复中断标记，让上层（OkHttp 取消或协程取消）能感知到
                Thread.currentThread().interrupt()
            }
        }
        return chain.proceed(chain.request())
    }

    companion object {
        /** 两次请求的最小间隔（毫秒） */
        private const val MIN_INTERVAL_MS = 120L
    }
}
