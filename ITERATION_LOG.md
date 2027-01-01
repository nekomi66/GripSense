# GripSense 自主迭代日志（2026-12-28 18:19 – 22:19，4 小时）

用户授权：自主迭代，不断修 bug、优化模型/用户体验/动画体验，查资料、训练较好模型；

## 说明

## 迭代队列（按顺序，每轮完成一项并记录）
- [ ] R2 左右手模型 v2：加速度/曲率/时长等新特征，分组 CV 对比，混合权重调优，更新 HandLrModel
- [ ] R3 动画体验：胶囊换边弹簧物理（dynamicanimation）、入场/退场、分段控件滑动指示、开关触感
- [ ] R4 Bug 猎杀：CallRuntime/Overlay 状态机审计，竞态与泄漏，补回归测试
- [ ] R5 用户体验：首次启动引导、状态总览卡、校准流程打磨、空状态文案
- [ ] R6 模型体验：置信度可视化、模型选择说明页、校准质量评分
- [ ] R7 性能/功耗：传感器采样率分级、后台节流、内存与对象分配审计
- [ ] R8 收尾：全量测试、版本号、更新说明、最终源码包 + 总结报告

## 每轮纪律
- 改动前先跑现有 59 个单元测试确认基线；改动后全量通过才打包。
- 每轮 bump versionCode，源码包命名 GripSense-v<N>-<主题>-source.zip 放 ~/workspace/gripsense-fix/
- 本文件记录每轮做了什么、指标变化、遗留问题；不夸大准确率，不伪造 APK。
- Gradle 在本环境无法构建 APK（daemon 通信被拦截），只交付源码包并如实说明。

## 进度记录
- 18:19 启动。基线 v11（versionCode 18，Apple 风格 UI + 模型三档选择），59 测试通过。
- 18:32 用户追加三个项目（GripSense 迭代后排队）：①握姿健康统计（左右手使用比例/握持时长/换手提醒）；
  ②InitKit 优化 + Apple 风格界面；③华为 P40 Pro 专属灵动岛（基于 AuraEdge），本地做好给用户看、
  确认后再上传其 GitHub 仓库，并让夜莺音乐能上岛。仓库已克隆到 ~/workspace/projects/（initkit/AuraEdge/Nightingale-Music）。
- 18:42 用户取消灵动岛项目，本地 AuraEdge 已还原到克隆时状态，源码包已删除，未上传。
- 18:48 用户授权 GripSense/InitKit 关键节点调用 Kimi（中国站，余额有限、省着用，flash 优先）。
  首轮 Kimi flash 评审模型方案（1652 tokens）要点：操作手≠握持手需应用内采集真实握持标签；
  动态 IMU 相对个人基线替代静态 roll；小样本收缩高斯个人校准；轨迹加几何/顺序特征并镜像统一；
  不平衡用概率校准+双召回选阈值；混合权重按证据可靠性/OOD 自适应；左右手时序后验建模；
  影子模式监控误切换/小时与切换延迟。R2 模型 v2 优先吸收特征与校准两条。
- 18:55 Kimi flash 高推理 bug 猎杀评审（3360 tokens）：P0 来电竞态需 sessionId 校验+单线程串行+唯一 endSession 清理；
  P0 overlay 需单一 gateway 串行化 add/remove 并以 isAttachedToWindow 对账。R4 按此审计。
- 18:57 R4 bug 猎杀（主对话直做）：审计 overlay add/remove（已有 parent 守卫与先移除）、传感器注销、主线程串行化均合格；
  修复速记竞态——连点左右速记时旧延迟回调可覆盖新任务，加 learnGeneration 代次校验。
  67 单元测试全过。bump v12 (versionCode 19)。新增 HEALTH_PAPERS.md 文献支撑。
- 18:58 R5 UX：首次使用引导卡（未校准显示、校准后自动隐藏，一键进向导）；徽标更新 v13。versionCode 20。
- 18:59 R7 性能审计：IMU 83Hz 仅来电/预览按需采样、闲置注销；融合环 50Hz 仅有需求时运行、无需求自停；
  遥测/UI 推送已节流 140ms。结论：功耗设计已合格，本轮不做无意义改动、不 bump 版本。
- 19:00 R6 模型体验：实时卡新增判断置信度可视化（|S| 百分比+证据强/中/弱，弱证据明示保持当前侧、未学习明示弃权）。versionCode 21。
- 19:02 R6 校准质量评分：PosturePrototypeModel.calibrationQuality()（分离度/类内散布，样本不足返回-1），
  首页校准状态显示分数与建议；新增 3 测试，全量 70 通过。versionCode 22。
- 19:04 Kimi 毒舌审计（2450 tokens，总评2.5/10）：最痛三条——UI未编译/APK未出却刷版本号；
  操作手≠握持手语义错误；置信度/质量分是给未验证模型装仪表盘。下一步优先级：可构建CI、影子模式日志、真机回归。
- 19:05 v16 影子模式决策日志：记录自动/手动切换与5秒内纠正，脱敏持久化，度量误切换代理指标；
  新增4测试，全量74通过。versionCode 23。下一步：CI出包+真机回归（等用户建仓库）。
- 19:52 CI 打通：用户建私人仓库 nekomi66/GripSense 并提供 PAT（仅用于该仓库）。
  143 文件全量推送；Actions assembleDebug 成功（Kotlin/UI 全量编译通过，首次真编译验证）；
  artifact 配额满改走 Release 发布，build-18 APK 7.6MB 已交付用户真机测试。
- 20:39 发布前轮：Kimi审查电话主链路(3922 tokens)P0清单；主界面重构v19：
  首页只留引导/实时握姿/校准/模型/权限/Shizuku/设置，实验台+材质+模拟自测收进
  「高级与实验」默认折叠；引导卡改三步(权限->校准->真电话测试)；
  通知监听断开主动requestRebind。真电话全链路仍需用户第二部手机验证。
- 21:01 v20 多页面重构：首页/校准/设置/关于四页切换（参考用户AuraEdge底部导航式设计，
  顶部页签实现）；关于页 Nekomi+个人仓库链接+论文引用+隐私（Kimi文案569 tokens，去AI腔）；
  用户签名包存入仓库加密Secrets（不进代码），CI改assembleRelease正式签名，可覆盖安装。
- 21:08 v21 视觉重构：Kimi设计规格(4857 tokens)落地——动态取色Material You主色跟随壁纸、
  背景文字保持Apple中性层级；卡片去描边；页签改iOS分段控件(32高/选中滑块)；
  首页遥测控制台隐藏降噪；深色分段滑块#636366。
- 21:18 v23 Kimi全权界面重构(3372 tokens)：底部3标签主页/设置/实验，测试工具一级入口平铺，
  主页=引导+实时握姿+校准，设置=模型/权限/Shizuku/交互/关于，实验=实验台/材质/来电模拟；
  动态取色只用于交互强调。遥测恢复显示。
- 23:20 v28 Kimi全权保活修复(8244 tokens)：START_STICKY+30s看门狗重绑监听、后台FGS启动异常兜底
  同进程直发、监听重连补投activeNotifications、CallScreening唤醒FGS、开机/更新广播恢复、
  华为自启动/电池/后台弹出引导按钮、通知渠道IMPORTANCE_LOW。
- 23:41 v29 Kimi Flash全项目审计(4批~19.5万tokens)+胶囊闪退修复：ongoing误判守卫、通知伪移除
  延迟核验、响铃看门狗、OFFHOOK去抖只删当前会话、核验异常解锁、纯图标兜底ongoing守卫、
  Shizuku telecom反射可访问、NLS详情ComponentName、通知权限真检、IMU陈旧帧清零。
  未修P1/P2清单见 kimi_audit_*.txt（双来电核验、退场动画竞态、联系人号码绑定等）。
- 00:02 v30 Kimi Flash三轮排查(max推理,共97441 tokens)胶囊桌面后台闪退：根因v29保护全靠
  phoneState(无权限恒IDLE全失效)+退场动画竞态。改真相源activeNotifications复核
  (removed/inCall/idle/offhook全走scheduleReverify,strict判据才删)、看门狗以会话存在为准、
  窗口generation防旧回调删新窗、ongoing分类统一accept含fallback。
- 00:17 v31 Kimi Flash三轮max(共59952 tokens)后台不判左右：键盘缓存TTL1600ms+探针TTL3200ms
  stop/ERR清缓存、查询超时清inFlight、冷启动900ms后重评初始侧纠正、看门狗重启融合循环。
- 2027-01-01 灵序模型接入 + 双界面风格改造（本次会话）：
  - 接入灵序模型（LingSeq，生产权重 `assets/hand_model/ling_seq/ling_seq_model.bin` 51,900 B，12,484 参数）；
    新增 `LingSeqModel.kt`（纯 Kotlin 零依赖推理 + 镜像对称约束）与 `LingSeqModelRegistry.kt`，
    `BundledModelAssetsLoader` 在 App 主进程和 Shizuku UserService 进程独立加载；
    `TouchFeatureExtractor.submitSegment` 直接以原始 (xNorm, yNorm) 打分，未就绪回退经典模型。
  - 默认模型改为 `LING_SEQ`（HandModelModeRegistry 与 PrefsRepository 默认 + 老用户一次性迁移）；
    界面分段选择器三档：灵序模型 / 混合模式（灵序 0.7 + 经典 0.3）/ 经典模型；个人校准模板优先级保持不变。
  - 界面风格支持一键切换「风格 1」（默认）与「风格 2」：`UiStyle` 主题 Token 属性机制，
    设置页新增「界面设计风格」选择卡，首页右上角新增「切换风格 2 / 切换风格 1」快捷按钮，切换后 recreate 保持当前页。
    界面所有用户可见文案不含任何第三方品牌或系统名称字样；不打包第三方字体、不使用第三方 Logo。
  - 动效：页面切换采用 cubic-bezier(0.22, 1, 0.36, 1) PathInterpolator（260ms / 150ms），
    系统减弱动效开启（`ValueAnimator.areAnimatorsEnabled() == false`）时禁用位移仅做极短透明度变化。
  - 验证：JDK 17 + Android SDK 36 下 `./gradlew testDebugUnitTest assembleDebug --rerun-tasks` BUILD SUCCESSFUL，
    91 项 JVM 单元测试全部通过（含新增 `LingSeqModelTest` 5 项），实际编译生成 `app/build/outputs/apk/debug/app-debug.apk`。
- 2027-01-01 回退默认界面为原风格 + 灵序模型主导权重 + 个人训练数据导出（本次会话）：
  - 用户反馈新界面不如原界面好看：默认主题恢复为原外观（100% 还原原字号字重、14dp 按钮圆角、分组标题、灵动岛、
    18dp 边距、原底部导航与白底滑块分段器），移除首页新增的图标方块与快捷切换大按钮；「界面风格」选择卡保留在设置页顶部，
    默认选中「原风格」，可一键切到「新风格」，界面文案无任何第三方品牌字样。
  - 模型不准排查：发现灵序模型分原先只进 segModelAcc（权重 1.9），被位置合成通道（liveX/clickX/meanX/startX 加权 1.35）稀释。
    现改为灵序模式下「模型证据自适应权重」：纯点击/无轨迹分时保持原位置权重不变（保证点按响应），
    一旦产生灵序轨迹分则平滑压低位置偏置权重让灵序模型主导；并在 computeLiveMicroScore 中增加灵序实时微窗打分（约 110ms 节流），
    使手指滑动途中模型即参与判断。
  - 新增个人训练数据采集与导出：纯 Kotlin 核心 `PersonalTraceRecorder`（按 slot 跟踪、首点绑定标签、抬手/换指/400ms 超时结算、
    过滤小抖动与超长抽稀、停止采集不丢尾部轨迹）与 JSONL/CSV 序列化（经 Python json/csv 交叉验证可解析）；
    AIDL 新增 `exchangeTrainingData`（编号 25）支持从 Shizuku UserService 排空全局轨迹样本；
    主进程 `PersonalTrainingManager` 统一写 App 私有目录 JSONL 持久化、支持改标签/删除/清空、SAF 免权限导出 JSONL 与 CSV。
    实验页新增「个人训练数据」卡片（左手/右手标签分段、开始/停止、状态与计数、最近样本改标签/删除、导出 JSONL/CSV、清空确认弹窗）。
  - 验证：`./gradlew testDebugUnitTest assembleDebug --rerun-tasks` BUILD SUCCESSFUL，95 项 JVM 单元测试全部通过
    （含新增 `PersonalTraceRecorderTest` 4 项与 `LingSeqModelTest` 5 项），APK 重新打包完成。
