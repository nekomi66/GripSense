package com.gripsense.caller.engine

/**
 * 左右手识别模型选择（设置页「识别模型与传感」）。
 *
 * - [LING_SEQ] 灵序模型（默认/推荐）：真正基于点序列与时序几何的轻量神经网络集成
 *   （2 个时序卷积混合网络 + 2 个几何 MLP，共 12,484 参数，推理内置精确镜像对称约束）。
 *   锁定 27 名未见用户单段准确率 91.91%（AUC 0.9848），全量 134 人分组交叉验证用户级 97.74%。
 * - [BLEND] 混合：灵序模型 0.70 + 经典内置数据集模型 0.30 共同投票（灵序未就绪时回退经典/位置分）。
 * - [CLASSIC] 经典模型：只用之前的内置数据集模型（kNN + 位置基逻辑回归 + 二维概率表）。
 * - [NEW_LR] 旧版静态逻辑回归：保留仅为兼容历史配置解析；界面已不再提供该档，fromName 会将其升级为 LING_SEQ。
 *
 * 个人校准模板在三种界面模式下优先级都不变，模型只是触控通道的通用先验。
 */
enum class HandModelMode {
    LING_SEQ,
    BLEND,
    CLASSIC,
    NEW_LR;

    companion object {
        /**
         * 解析持久化或 AIDL 下发的模型名。未知值、空值以及已被淘汰的旧 NEW_LR 一律映射到默认的 LING_SEQ，
         * 保证旧配置升级后自动用上灵序模型而不是回到旧的逻辑回归。
         */
        fun fromName(name: String?): HandModelMode = when (name) {
            "BLEND" -> BLEND
            "CLASSIC" -> CLASSIC
            "LING_SEQ" -> LING_SEQ
            else -> LING_SEQ
        }
    }
}

/**
 * 当前模型选择的进程内注册表。主进程与 Shizuku UserService 进程各有一份，
 * 主进程改设置后经 AIDL setHandModelMode 下发同步（见 ShizukuManager）。
 */
object HandModelModeRegistry {
    @Volatile
    var mode: HandModelMode = HandModelMode.LING_SEQ
}
