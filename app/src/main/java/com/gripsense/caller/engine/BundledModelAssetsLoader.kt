package com.gripsense.caller.engine

import android.content.Context
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 从 APK 内置 assets 后台异步加载数据集与模型库（主进程与 Shizuku UserService 各自进程各自加载一次）。
 */
object BundledModelAssetsLoader {

    private val started = AtomicBoolean(false)

    /** 大文件在仓库中以 .partNN 分片保存（单文件大小限制），运行时顺序拼接。 */
    private fun openAssetOrParts(
        assets: android.content.res.AssetManager,
        path: String
    ): java.io.InputStream {
        try {
            return assets.open(path)
        } catch (_: Throwable) {
            val parts = ArrayList<java.io.InputStream>()
            var i = 0
            while (true) {
                try {
                    parts.add(assets.open("$path.part%02d".format(i)))
                    i++
                } catch (_: Throwable) {
                    break
                }
            }
            if (parts.isEmpty()) throw java.io.FileNotFoundException(path)
            return java.io.SequenceInputStream(java.util.Collections.enumeration(parts))
        }
    }

    fun ensureLoaded(context: Context) {
        if (BundledHandModelRegistry.model != null) return
        if (!started.compareAndSet(false, true)) return

        val appContext = context.applicationContext ?: context
        val t = Thread({
            try {
                val assets = appContext.assets
                // 仓库以文本形式保存模型（hand_model.b64），本地构建也可直接放 .bin；优先 .bin
                val binStream = try {
                    assets.open("hand_model/model/hand_model.bin")
                } catch (_: Throwable) {
                    val b64 = assets.open("hand_model/model/hand_model.b64").use { it.bufferedReader().readText() }
                    java.io.ByteArrayInputStream(android.util.Base64.decode(b64, android.util.Base64.DEFAULT))
                }
                val model = binStream.use { bin ->
                    assets.open("hand_model/model/model_card.properties").use { card ->
                        openAssetOrParts(assets, "hand_model/dataset/clean_subtraces_train.csv").use { sub ->
                            assets.open("hand_model/dataset/clean_clicks_train.csv").use { clk ->
                                BundledHandModel.load(bin, card, sub, clk)
                            }
                        }
                    }
                }
                BundledHandModelRegistry.model = model
                BundledHandModelRegistry.imuThresholds = model.imuThresholds
                BundledHandModelRegistry.statusSummary = buildString {
                    append("内置数据集模型已就绪：子轨迹样本库 ").append(model.subtraceSampleCount).append(" 行、点击 KDE 样本 ")
                    append(model.clickSampleCount).append(" 次（PeerJ CC-BY 4.0）；IMU 阈值来自 ")
                    append(model.cardProperties["imu.windowsCount"] ?: "3万+").append(" 个真实 IMU 窗口")
                }
                android.util.Log.i("GripSense", BundledHandModelRegistry.statusSummary)
            } catch (t: Throwable) {
                started.set(false)
                BundledHandModelRegistry.statusSummary = "内置数据集模型加载失败（已回退在线学习）：${t.javaClass.simpleName}"
                android.util.Log.e("GripSense", "Bundled model load failed", t)
            }
        }, "grip-bundled-model-loader")
        t.isDaemon = true
        t.start()
    }
}
