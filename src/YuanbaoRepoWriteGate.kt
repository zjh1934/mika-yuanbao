package com.wangzan101.mika.settings

/**
 * 同一 GitHub 分支上所有写操作共用的一把闸。
 *
 * 一次「用户发一句话」会同时触发好几处写仓：请求进 model/inbox、轮次进
 * threads/<tid>/rounds/、开窗口写 window.json 凭证、sync 写存活快照。
 * 它们并发 PUT 到同一个 branch，后写的拿到过期 ref，GitHub 返 409。
 * v0.12.0 把 409 当成「文件已存在」静默跳过，结果轮次根本没落盘，
 * 打工对话列 rounds/ 得到 404，对着一个已经进仓的请求空等。
 *
 * 这里让所有 PUT 串行，409 就只剩「文件真已存在」一种含义；
 * putNewFile 再对 409 做一次 GET 确认，不存在就退避重试。
 */
object YuanbaoRepoWriteGate {
    private val lock = Any()

    fun <T> run(block: () -> T): T = synchronized(lock) { block() }
}
