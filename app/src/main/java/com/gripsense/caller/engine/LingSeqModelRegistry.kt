package com.gripsense.caller.engine

/**
 * 灵序模型（LingSeq）进程内注册表：主进程与 Shizuku UserService 进程各自持有一份实例。
 * 模型文件仅约 51 KB，后台线程加载一次完成；未就绪前触控打分自动回退经典模型/位置先验。
 */
object LingSeqModelRegistry {
    @Volatile
    var model: LingSeqModel? = null

    @Volatile
    var statusSummary: String = "灵序模型尚未加载"
}
