package com.gripsense.caller.ipc;

import com.gripsense.caller.ipc.TouchFeatureSnapshot;
import com.gripsense.caller.ipc.ITouchFeatureCallback;

/**
 * 主进程与 Shizuku UserService（UID 2000）之间的通信契约。
 */
interface IGripUserService {
    int getProtocolVersion() = 1;

    boolean startTouchMonitor() = 2;
    void stopTouchMonitor() = 3;
    boolean isTouchMonitorRunning() = 4;
    String getTouchMonitorStatus() = 5;

    void setScreenMetrics(int widthPx, int heightPx) = 6;
    void setKeyboardVisible(boolean visible) = 7;
    /** 左右手识别模型选择下发：LING_SEQ / BLEND / CLASSIC */
    void setHandModelMode(String modeName) = 8;
    void resetTouchMemory(float factor) = 9;

    TouchFeatureSnapshot getTouchSnapshot() = 10;
    void registerCallback(ITouchFeatureCallback callback) = 11;
    void unregisterCallback(ITouchFeatureCallback callback) = 12;

    String getForegroundPackage() = 13;
    boolean isInputMethodShown() = 14;
    boolean isForegroundFullscreen() = 15;

    String executeShell(String command) = 16;
    boolean silentGrantNotificationListener(String componentFlat) = 17;
    boolean silentGrantOverlay() = 18;
    boolean silentAddBatteryWhitelist(String packageName) = 19;
    boolean sendKeyEvent(int keyCode) = 20;

    /** 通过 Shell UID 调用系统 Telecom 服务接口：1=接听，2=挂断 */
    boolean telecomAction(int action) = 21;

    /** 原始触控归一化坐标校正变换（由主进程配对标定器计算下发） */
    void setTouchTransform(boolean swapAxes, boolean invertX, boolean invertY, float scaleX, float offsetX, float scaleY, float offsetY) = 22;

    /** 通过 Shell UID 控制免提扬声器与麦克风静音 */
    boolean setSpeakerphoneOn(boolean on) = 23;
    boolean setMicrophoneMute(boolean muted) = 24;

    /** 个人训练数据采集配置下发与样本排空：传入 JSON 配置，返回本轮新结算的样本 JSON 列表 */
    List<String> exchangeTrainingData(String configJson) = 25;

    /** Shizuku 标准 UserService 销毁事务码 */
    void destroy() = 16777114;
}
