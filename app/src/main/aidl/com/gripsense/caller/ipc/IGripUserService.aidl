package com.gripsense.caller.ipc;

import com.gripsense.caller.ipc.TouchFeatureSnapshot;
import com.gripsense.caller.ipc.ITouchFeatureCallback;

/**
 * 主进程与 Shizuku UserService（UID 2000）之间的通信契约。
 */
interface IGripUserService {
    int getProtocolVersion();

    boolean startTouchMonitor();
    void stopTouchMonitor();
    boolean isTouchMonitorRunning();
    String getTouchMonitorStatus();

    void setScreenMetrics(int widthPx, int heightPx);
    void setKeyboardVisible(boolean visible);
    /** 左右手识别模型选择下发：BLEND / NEW_LR / CLASSIC */
    void setHandModelMode(String modeName);
    void resetTouchMemory(float factor);

    TouchFeatureSnapshot getTouchSnapshot();
    void registerCallback(ITouchFeatureCallback callback);
    void unregisterCallback(ITouchFeatureCallback callback);

    String getForegroundPackage();
    boolean isInputMethodShown();
    boolean isForegroundFullscreen();

    String executeShell(String command);
    boolean silentGrantNotificationListener(String componentFlat);
    boolean silentGrantOverlay();
    boolean silentAddBatteryWhitelist(String packageName);
    boolean sendKeyEvent(int keyCode);

    /** 通过 Shell UID 调用系统 Telecom 服务接口：1=接听，2=挂断 */
    boolean telecomAction(int action);

    /** 原始触控归一化坐标校正变换（由主进程配对标定器计算下发） */
    void setTouchTransform(boolean swapAxes, boolean invertX, boolean invertY, float scaleX, float offsetX, float scaleY, float offsetY);
}
