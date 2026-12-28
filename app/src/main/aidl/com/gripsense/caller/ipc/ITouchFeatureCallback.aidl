package com.gripsense.caller.ipc;

import com.gripsense.caller.ipc.TouchFeatureSnapshot;

/**
 * UserService 向主进程推送压缩特征的回调（oneway 异步，绝不阻塞触控解析线程）。
 */
oneway interface ITouchFeatureCallback {
    void onTouchSnapshotChanged(in TouchFeatureSnapshot snapshot);
}
