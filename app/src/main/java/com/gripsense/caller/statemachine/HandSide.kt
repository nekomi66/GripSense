package com.gripsense.caller.statemachine

/**
 * 左右握持侧（纯 Kotlin 枚举，不依赖 Android 框架，供纯算法内核直接引用）。
 */
enum class HandSide {
    LEFT,
    RIGHT;

    val isLeft: Boolean get() = this == HandSide.LEFT

    fun opposite(): HandSide = if (this == HandSide.LEFT) HandSide.RIGHT else HandSide.LEFT

    fun label(): String = if (isLeft) "左侧" else "右侧"
}
