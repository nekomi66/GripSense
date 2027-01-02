# GripSense · 智感握姿

[![License: AGPL v3](https://img.shields.io/badge/License-AGPL--3.0--or--later-blue.svg)](LICENSE)
[![Privacy: local-first](https://img.shields.io/badge/Privacy-local--first-2ea44f.svg)](PRIVACY.md)

**来电胶囊，跟着握姿走。**

GripSense 是一款本地优先的 Android 左右手握姿识别应用：通过触摸轨迹、IMU 姿态与个人校准模板，判断你正用哪只手握持手机，把来电胶囊放到顺手的一侧；中途换手，胶囊跟随切换。

**直接下载最新版 APK（Cloudflare 加速）：** https://gripsense.7319520.xyz/dl

> [!IMPORTANT]
> **隐私承诺**
>
> - 不注册、不登录、不投放广告、不接入统计 / 崩溃追踪 SDK；
> - 通话、通知、联系人与握姿数据只在手机本地处理，不上传；
> - 校准模板、开关设置与握姿决策记录只保存在本机，`allowBackup=false`；
> - 只有检查更新、下载更新和拉取公告时才会访问网络，且不携带个人数据；
> - 完整说明见 **[隐私政策 PRIVACY.md](PRIVACY.md)**，安全问题见 **[SECURITY.md](SECURITY.md)**。

## 功能

- **左右手识别**：灵序模型 LingSeq-TGNet（自训，50.7 KiB，未见用户盲测单段准确率 91.91%，多段聚合 97.74%）+ 经典模型 + 个人校准模板三路融合，证据不足时弃权而不是乱猜
- **模型三档可选**：混合（推荐）/ 新模型 / 经典模型，设置里随时切换、立即生效
- **个人校准**：自然握持采集、异常样本剔除、双手可分性校验、验证通过才保存；普通校准录完左手后手动点击「下一步」再录右手；另支持高级 4 场景 8 轮校准与左右手 1 秒握姿速记
- **换手跟随**：来电期间中途换手，胶囊自动切换到新的一侧
- **全新四页界面**：首页 / 校准 / 实验 / 设置，底部导航带图标，深色模式与系统栏自适应；长内容改为弹窗，不再把整页撑长
- **来电胶囊**：原生毛玻璃 / 经典磨砂 / 液态玻璃三档材质，多种形态与皮肤、自定义主题色与透明度，接听、挂断、免提、静音状态实时高亮与外滑静音
- **应用内更新与自动检查**：位于首页「更新与公告」卡片，支持自动检查更新（前台默认每 30 分钟，最低 30 分钟可自由修改；后台持续运行时每 10 小时最多检查一次），下载 APK 校验 SHA-256 后交给系统安装器
- **配置存档与恢复**：支持将全部参数设置与个人校准模板导出为本地 JSON 存档、分享备份或一键恢复
- **不再弹出胶囊的应用名单**：支持从手机已安装应用中搜索勾选任意应用加入避让名单（应用列表仅在本机读取，绝不上传），可一键单独移除
- **云端公告**：启动时拉取仓库 `main` 分支的 `announcements.json`，未读公告自动弹出，首页可随时查看
- **Cloudflare 反代加速**：更新元数据、公告与 APK 下载优先走 Cloudflare Worker，失败自动切回 GitHub 直连
- **实验功能（默认关闭）**：微信语音/视频来电联动、分身微信识别、微信/VoIP 无障碍辅助接听均默认关闭，按需在设置中手动开启
- **电话操作自检**：实验页可检查电话权限、通知接听/拒接按钮、TelecomManager 与 Shizuku 兜底
- **开源**：以 GNU AGPL v3.0-or-later 许可开源，可自行审计与自建构建

## 下载与安装

- 最新安装包：**[GitHub Releases](../../releases/latest)**
- 已安装本应用后，可在「首页 → 更新与公告 → 检查更新」升级（也支持自动检查更新）；也可手动安装新 APK。
- 若提示「应用未安装 / 签名不一致」，说明旧版本来自不同的签名（例如旧调试版）。先备份需要的内容，再卸载旧版后安装；卸载会清除本地校准与设置。

## 电话接听与拒接

来电时，侧边胶囊会在你顺手的一侧弹出。真实来电的操作链路：

- **接听**：系统通知「接听」动作 → `TelecomManager.acceptRingingCall()` → Shizuku 兜底
- **拒接 / 挂断**：`TelecomManager.endCall()` → 系统通知「拒接」动作 → Shizuku 兜底

执行后会用真实通话状态、原通知是否变化与音频模式交叉核验；全部通道都未确认生效时不会假装成功，胶囊会保留并提示原因。

在「实验」页可以运行 **电话功能自检**，查看电话权限、通知按钮、TelecomManager 与 Shizuku 是否就绪；「发真实测试来电横幅」可验证侧边胶囊的按钮链路。微信等 VoIP 来电与分身来电属于实验功能（默认关闭）；若通知本身没有原生接听/拒接接口，需在设置中手动开启实验功能与可选的无障碍辅助接听服务，或直接打开应用操作。

## 隐私与权限

详细清单、数据流转与权限用途见 **[PRIVACY.md](PRIVACY.md)**。简要版：

- **只在本机处理**：校准模板、配置存档、握姿决策记录、通知显示内容、联系人姓名补全、来电筛选号码；
- **不上传**：通讯录、通话记录、号码、通知正文、握姿数据、设备标识、输入法内容、已安装应用列表；
- **没有**：账号体系、广告、统计 SDK、崩溃追踪、云端同步；
- **网络只用于**：更新元数据、公告与更新包下载；
- **可选权限**：电话号码、通讯录、通知监听、勿扰访问、Shizuku、无障碍辅助（实验功能，默认不开启，即使 Shizuku 一键补齐也不会自动开启）、安装未知应用等都可独立拒绝。

应用没有 `RECORD_AUDIO` 权限，不录制通话或环境声音。

## 构建

用 Android Studio 打开本工程构建，或推送到 GitHub 后由 Actions 自动构建 APK（见 `.github/workflows/build.yml`）。

- compileSdk 36 / minSdk 26 / targetSdk 34
- Kotlin 2.1.21，AGP 8.13.2，Gradle 8.13

## 更新与公告（GitHub + Cloudflare）

App 不保存 GitHub Token，也不需要把 Token 放进源码；仓库需要设为 **公开**，匿名请求才能读取 Releases 与 raw 文件。

### 发布新版本

每次推送到 `main`，`.github/workflows/build.yml` 会：

1. 用 CI Secrets 中的正式签名密钥构建 release APK；
2. 读取 `app/build.gradle.kts` 的 `versionName` / `versionCode`，用 `versionName` 的主版本号生成 tag（如 `2.19.1-gripsense-v27` → `v2.19.1`）；
3. 生成 `update.json`（versionCode / versionName / tag / APK 名 / SHA-256 / 大小 / 更新说明）并和 APK 一起挂到该 Release；
4. 把该 Release 标记为 Latest，App 通过 `releases/latest/download/update.json` 读取它。

发版前请递增 `versionCode` 与 `versionName`。**已发布的 tag 不会移动**：如果同一个 tag 已指向别的提交，CI 会跳过发布并提示 bump 版本。

### 发布公告

编辑根目录的 `announcements.json` 即可，无需发版：

```json
{
  "announcements": [
    {
      "id": "唯一 ID（必填，已读按它去重）",
      "title": "标题",
      "content": "正文，支持换行",
      "level": "info | important | warning | success",
      "link": "https://...（可选，仅 http/https）",
      "linkLabel": "查看详情（可选）",
      "publishedAt": "2026-12-28",
      "expiresAt": "2027-06-30（可选，过期后不再展示）",
      "pinned": true
    }
  ]
}
```

App 支持首页自动检查更新（前台默认每 30 分钟，最低 30 分钟可自由调整；后台持续运行时每 10 小时最多自动检查一次）；公告每次启动会拉取一次，未读的会弹窗，已读 ID 保存在本机。Cloudflare 不可达时全过程会自动降级到 GitHub 直连，不会卡死更新/公告。

### Cloudflare 反代加速

仓库内的 `cloudflare/worker.js` 是一个只读的固定上游代理（不是开放代理，不需要 GitHub Token），部署在：

- 主地址：`https://gripsense.7319520.xyz`
- workers.dev 备用：`https://gripsense-proxy.1258995808.workers.dev`

接口：

| 路径 | 用途 | 缓存 |
| --- | --- | --- |
| `/dl` | 每次解析当前 Latest Release 的 APK，直接流式下载（Cloudflare 边缘缓存加速） | APK 缓存 1 小时 |
| `/latest.json` | 代理 `github.com/.../releases/latest/download/update.json` | 60 秒 |
| `/announcements.json` | 代理 `raw.githubusercontent.com/.../main/announcements.json` | 300 秒 |
| `/download/<tag>/<asset>` | 代理 Release 资产；APK 缓存 1 小时，`update.json` 缓存 60 秒 | 按资产类型 |
| `/health` | 健康检查 | 不缓存 |

App 的请求顺序都是 **Cloudflare 主站 → workers.dev → GitHub 直连**：

- 更新元数据：`/latest.json` → GitHub `releases/latest/download/update.json`；
- 公告：`/announcements.json` → GitHub raw；
- APK：Cloudflare `/download/<tag>/<asset>`，下载失败会自动切换 GitHub 直连重试。

Worker 在 Cloudflare 免费计划即可运行；重新部署时可使用 `cloudflare/wrangler.toml`（`npx wrangler deploy`）。自定义域名需要在 Zones → `7319520.xyz` → Workers Routes 里保留 `gripsense.7319520.xyz/*` 路由，以及 `AAAA gripsense.7319520.xyz -> 100::`（Proxied）记录。

## 安全

- APK 下载后进行 SHA-256 校验，安装始终经系统安装器并由你确认；
- 更新来源限定为本仓库 GitHub Releases / 固定 Cloudflare 域名；
- 签名密钥只存在于 GitHub Actions Secrets，不进入仓库；
- `main` 分支与版本 tag 开启保护，禁止强制推送和删除；
- 漏洞报告流程见 **[SECURITY.md](SECURITY.md)**。

## 开源许可

Copyright © 2026 Nekomi

本项目以 **GNU Affero General Public License v3.0-or-later（AGPL-3.0-or-later）** 许可发布，完整条款见 **[LICENSE](LICENSE)**。

## 说明

- 升级后请重新校准左右手（旧模板可能失效）。
- 触摸轨迹模型识别的是操作手；无触摸时靠 IMU 姿态与个人模板判断握持手，准确性以实机为准。
- 论文与数据来源见 `PAPERS_50plus.md`；修复与迭代记录见 `FIX_NOTES_v9.md`、`ITERATION_LOG.md`。

## 许可与数据来源
- 本项目源代码与随附的左右手模型权重（ling_seq_model.bin 等）均基于 **AGPL-3.0** 许可证开源。
- 模型训练数据来源于公开数据集 PeerJ CS-487：Fernández et al. (2021), *Implicit detection of user handedness in touchscreen devices through interaction analysis*, DOI: 10.7717/peerj-cs.487，数据原始许可为 **CC BY 4.0**。
- 训练前对原始数据进行了点序排序、坐标尺度换算、非重叠子轨迹切分与镜像增强加工。
