# GripSense · 智感握姿

Android 左右手握姿感知应用：通过触摸轨迹、IMU 姿态与个人校准模板，判断你正用哪只手握持手机，并把来电胶囊放到顺手的一侧；中途换手，胶囊跟随切换。

## 特性

- **左右手识别**：触摸轨迹模型（PeerJ CS-487 数据训练，分组交叉验证单轨迹 89.7%、用户聚合 96.2%）+ 内置数据集模型 + 个人校准模板三路融合，证据不足时弃权而不是乱猜
- **模型三档可选**：混合（推荐）/ 新模型 / 经典模型，设置里随时切换、立即生效
- **个人校准**：自然握持采集、异常样本剔除、双手可分性校验、验证通过才保存
- **换手跟随**：来电期间中途换手，胶囊自动切换到新的一侧
- **全新四页界面**：首页 / 校准 / 实验 / 设置，底部导航带图标，深色模式与系统栏自适应；长内容改为弹窗，不再把整页撑长
- **Shizuku**：通过 Shizuku 获取原始触摸流
- **应用内更新**：从本仓库 GitHub Releases 读取最新 `update.json`，下载 APK、校验 SHA-256，再交给系统安装器
- **云端公告**：启动时拉取仓库 `main` 分支的 `announcements.json`，未读公告自动弹出，设置里可随时查看
- **Cloudflare 反代加速**：更新元数据、公告与 APK 下载优先走 Cloudflare Worker，失败自动切回 GitHub 直连
- **电话操作自检**：实验页可检查电话权限、通知接听/拒接按钮、TelecomManager 与 Shizuku 兜底

## 构建

用 Android Studio 打开本工程构建，或推送到 GitHub 后由 Actions 自动构建 APK（见 `.github/workflows/build.yml`，产物在 Actions 运行记录的 Artifacts 中下载）。

- compileSdk 36 / minSdk 26 / targetSdk 34
- Kotlin 2.1.21，AGP 8.13.2，Gradle 8.13

## 更新与公告（GitHub + Cloudflare）

App 不保存 GitHub Token，也不需要把 Token 放进源码；仓库需要设为 **公开**，匿名请求才能读取 Releases 与 raw 文件。

### 发布新版本

每次推送到 `main`，`.github/workflows/build.yml` 会：

1. 用 CI Secrets 中的正式签名密钥构建 release APK；
2. 读取 `app/build.gradle.kts` 的 `versionName` / `versionCode`，用 `versionName` 的主版本号生成 tag（如 `2.19.0-gripsense-v27` → `v2.19.0`）；
3. 生成 `update.json`（versionCode / versionName / tag / APK 名 / SHA-256 / 大小 / 更新说明）并和 APK 一起挂到该 Release；
4. 把该 Release 标记为 Latest，App 通过 `releases/latest/download/update.json` 读取它。

发版前只需改 `versionCode`（递增）与 `versionName`。若 `update.json` 的 `versionCode` 不大于当前版本则不会提示更新。

### Cloudflare 反代加速

仓库内的 `cloudflare/worker.js` 是一个只读的固定上游代理（不是开放代理，不需要 GitHub Token），部署在：

- 主地址：`https://gripsense.7319520.xyz`
- workers.dev 备用：`https://gripsense-proxy.1258995808.workers.dev`

接口：

| 路径 | 用途 | 缓存 |
| --- | --- | --- |
| `/latest.json` | 代理 `github.com/.../releases/latest/download/update.json` | 60 秒 |
| `/announcements.json` | 代理 `raw.githubusercontent.com/.../main/announcements.json` | 300 秒 |
| `/download/<tag>/<asset>` | 代理 Release 资产；APK 缓存 1 小时，`update.json` 缓存 60 秒 | 按资产类型 |
| `/health` | 健康检查 | 不缓存 |

App 的请求顺序都是 **Cloudflare 主站 → workers.dev → GitHub 直连**：

- 更新元数据：`/latest.json` → GitHub `releases/latest/download/update.json`；
- 公告：`/announcements.json` → GitHub raw；
- APK：Cloudflare `/download/<tag>/<asset>`，下载失败会自动切换 GitHub 直连重试。

Worker 在 Cloudflare 免费计划即可运行；重新部署时可使用 `cloudflare/wrangler.toml`（`npx wrangler deploy`）。自定义域名需要在 Zones → `7319520.xyz` → Workers Routes 里保留 `gripsense.7319520.xyz/*` 路由，以及 `AAAA gripsense.7319520.xyz -> 100::`（Proxied）记录。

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

App 默认每 6 小时最多自动检查一次更新；公告每次启动会拉取一次，未读的会弹窗，已读 ID 保存在本机。Cloudflare 不可达时全过程会自动降级到 GitHub 直连，不会卡死更新/公告。

## 说明

- 升级后请重新校准左右手（旧模板已失效）。
- 触摸轨迹模型识别的是操作手；无触摸时靠 IMU 姿态与个人模板判断握持手，准确性以实机为准。
- 接听 / 拒接的真实来电链路优先使用系统通知自带的「接听 / 拒接」动作，再降级到 `TelecomManager` 与 Shizuku；微信等 VoIP 应用若通知没有接听/拒接按钮，只能打开应用手动操作。实验页提供「电话功能自检」查看当前可用通道。
- 论文与数据来源见 `PAPERS_50plus.md`；修复与迭代记录见 `FIX_NOTES_v9.md`、`ITERATION_LOG.md`。
