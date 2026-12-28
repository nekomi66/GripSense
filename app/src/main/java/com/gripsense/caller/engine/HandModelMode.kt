package com.gripsense.caller.engine

/**
 * 左右手识别模型选择（设置页「左右手识别模型」）。
 *
 * - [BLEND] 混合（默认/推荐）：经典内置数据集模型 0.65 + 新训练 HandLrModel 0.35。
 * - [NEW_LR] 新模型：只用 2026-12-28 用 PeerJ CS-487 全量重训的 HandLrModel
 *   （按用户分组 CV 单轨迹 89.7%、用户聚合 96.2%、左召回更均衡）。
 * - [CLASSIC] 经典模型：只用之前的内置数据集模型（kNN + 位置基逻辑回归 + 二维概率表）；
 *   内置模型尚未加载完成时临时回退 HandLrModel，避免触控通道无证据。
 *
 * 个人校准模板在三种模式下优先级都不变，模型只是触控通道的通用先验。
 */
enum class HandModelMode {
    BLEND,
    NEW_LR,
    CLASSIC;

    companion object {
        fun fromName(name: String?): HandModelMode =
            entries.firstOrNull { it.name == name } ?: BLEND
    }
}

/**
 * 当前模型选择的进程内注册表。主进程与 Shizuku UserService 进程各有一份，
 * 主进程改设置后经 AIDL setHandModelMode 下发同步（见 ShizukuManager）。
 */
object HandModelModeRegistry {
    @Volatile
    var mode: HandModelMode = HandModelMode.BLEND
}
