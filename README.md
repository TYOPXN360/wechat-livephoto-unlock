# LivePhotoUnlock — 微信实况照片解锁（libxposed API 102）

面向微信 **8.0.81+** 及非白名单安卓机型（如 Pixel 等）完整解锁微信实况照片（Live Photo）：相册 LIVE 识别、聊天与朋友圈收发、动态播放与保存导出。

---

## 🔧 v2.17.0 更新

- 模块包名/applicationId 改为 `com.ty.wechatlivephotounlock`。
- `compileSdk` / `targetSdk` 升级到 Android 17（API 37），build-tools 升级到 37.0.0。
- 新增 MediaProvider 分支（实验性）：只对微信调用方补齐 Oplus 私有 `o_*` 列；微信 hook 分支保留。
- libxposed API 102 改为随仓库附带，构建不再依赖 Maven 解析。

---

## ✨ 更新内容（v2.12.0 – v2.16.1）

1. **彻底修复微信 8.0.81 启动卡死 ANR / 闪退**
   - 微信 8.0.81 升级至定制版 MMKV 2.x，旧版在启动阶段主动重调 `MMKV.initialize(ctx)` 会清空微信自定义日志回调并将 `nativeWriteLogFunc` 置空，触发后台线程持锁崩溃并导致全进程 MMKV 死锁。
   - 本版移除主动重调 `MMKV.initialize`，改为等待微信自身初始化就绪后以多进程模式安全打开；同时移除对 `MMKV.mmkvWithID` 全部重载的高频热路径 Hook。
2. **大幅解决打开相册加载慢（告别转圈）**
   - **内存 LRU 缓存**：按 `路径 + 文件大小 + 修改时间` 缓存检测结果（**不往微信数据目录写任何额外文件**），二次打开/滑动零磁盘 I/O。
   - **非实况格式秒跳**：直接跳过 `.png / .gif / .webp / .bmp / .svg` 截图和动图。
   - **头部 XMP 偏移直查**：先读头部 128KB 解析 Pixel / Android Motion Photo v2（`Item:Length`）与 v1（`MicroVideoOffset`），直接 seek 校验 `ftyp`。
   - **普通 JPEG 尾标秒排**：无实况 XMP 且文件尾为 JPEG EOI（`FF D9`）的普通照片直接返回 false，不再对每张普通图读取 12MB 尾部。
   - **修复 HEIC 误判 & 并发扫描**：排除文件头偏移 0 的普通 HEIC `ftyp`；大批量相册检测自动并发；视频提取/缩略图/导出全链路 64KB 流式拷贝，支持 100MB+ 超大实况图不 OOM。
3. **修复 8.0.81 聊天查看门控失效与误 Hook**
   - 8.0.81 消息类由 `e9` 变为 `i9`，旧版探测失败后回退误 Hook 了动画类 `lo5.f.a()V`（`AnimOutAction`）。
   - 新版泛化 `com.tencent.mm.storage.*` 并严格按 `(a()Z + b(storage.*)Z)` 双签名校验，精准命中 `aw5.i`；启动优先走反射结构校验快路径，冷启动探测耗时从 ~2 秒降至毫秒级，版本漂移时兜底单趟 `DexProbe.probeAll`。
4. **修复朋友圈实况发表失败（“未能发表，轻触以再次尝试”）**
   - 适配 8.0.81 朋友圈草稿目录无 `.jpg` 后缀的封面文件（`pre_temp_sns_live_photo<md5>`），按 JPEG 魔数识别并自动缩放生成合规体积缩略图（≤ 960px），增加 `MediaMetadataRetriever` 视频抽帧兜底，确保 CDN `field_thumbpath` 必然有效。
5. **低痕迹与兼容性**
   - 纯 LSPosed 方案（libxposed Modern API 102），不联网、不往微信数据目录写入缓存文件、精简日志输出。
   - 保留 Android 17 `SnsPublishLivePhotoItem` 跨进程 Parcelable 脱敏修复与 Tinker 真补丁自退位机制。

6. **Pixel / Android 17 视频全适配（v2.13.0 – v2.16.0）**
   - **彻底修复 Pixel 相机视频在微信内点开播放发白**：聊天视频播放器（`ThumbPlayerViewContainer`）统一使用 `ThumbPlayerSurfaceView` 走系统 HWC 渲染，解决普通 SDR（BT.709 Full Range）视频走 TextureView 泛白问题，同时 HDR 视频保持原色彩正常高亮；自动排除实况图播放器（`nc1`），保留其 TextureView 无缝过渡不闪烁。
   - **修复 Android 17 上发送视频失败（红色感叹号、卡 1% / 99%）**：绕过软编 HEVC 离屏纹理模式下 dummy Surface 的 `eglSwapBuffers` 阻塞。
7. **缩略图「实况」角标全覆盖（v2.14.0 – v2.16.0）**
   - 朋友圈时间线单图与多图宫格、好友/群聊图片气泡、聊天「图片与视频」历史宫格（`MsgHistoryGalleryUI`）缩略图直接显示「实况」角标，无需点开大图；共享 1024 条内存 LRU 缓存，滑动复用自动重置不残留。
8. **实况图点开自动播放一次（v2.15.0 – v2.16.0）**
   - 支持朋友圈、好友/群聊以及聊天记录画廊，点开或左右滑动切换至实况图时自动播放一次（不循环、无闪烁），滑走或回收时自动取消未触发任务。

---

## ✅ 已验证功能矩阵

测试环境：Google Pixel 9 Pro XL（Android 17 `CP4A.261205.008.B2` + 微信 `8.0.81 v3240`）

| 功能 | 状态 |
|---|---|
| 微信 8.0.81 稳定冷启动（无 ANR / 无崩溃） | ✅ |
| 相册 LIVE 角标秒开识别 | ✅ |
| 聊天选择实况并发送（直通秒发） | ✅ |
| 聊天接收查看与保存实况 | ✅ |
| 朋友圈发表实况与查看播放 | ✅ |
| 朋友圈 / 聊天 / 历史图片宫格缩略图实况角标 | ✅ |
| 朋友圈 / 聊天实况图点开自动播放一次（不循环、零闪烁） | ✅ |
| Pixel 相机普通 SDR & HDR 视频微信内播放不发白 | ✅ |
| Android 17 聊天正常发送视频（无红感叹号） | ✅ |

---

## 📦 安装使用

本模块包名为 `com.ty.wechatlivephotounlock`。如已安装旧包名 `me.livephoto.assist`，请先卸载，避免 LSPosed 中出现两个同名模块。

### 微信 hook 模式（默认）

1. 安装本仓库 Release 中的 APK（或自行构建）
2. 打开 **LSPosed 管理器** → 启用 **LivePhotoUnlock**
3. 作用域**仅勾选微信（`com.tencent.mm`）**
4. 强行停止微信并重新打开即可生效
5. 微信后续升级大版本前，建议先在 LSPosed 中临时关闭本模块

### MediaProvider 模式（实验性）

1. 在 LSPosed 中启用 **LivePhotoUnlock**
2. 作用域只勾选承载 MediaProvider 的包，**不要勾选微信**：
   - `com.google.android.providers.media.module`
   - `com.android.providers.media.module`
   - `com.android.providers.media`
3. 该模式只对 `com.tencent.mm` 调用方返回 Oplus 私有 `o_*` 列，其他 App 的查询原样放行
4. 它只解决 MediaProvider 缺列这一层；**不解决** OxygenOS 全球版微信进程内的 `isDeviceSupport` / `initCore` 门闩，该层需要另行处理

> 微信 hook 模式与 MediaProvider 模式按需选择作用域即可，不要同时勾选两类作用域。

---

## 🛠 本地构建

```bash
# 环境要求：JDK 21、Android SDK（compileSdk 37 / buildTools 37.0.0）
# 1. 配置 local.properties：sdk.dir=/path/to/android-sdk
# 2. 准备签名 keystore（可通过环境变量 KS_FILE / KS_PASS / KS_ALIAS 指定）
# libxposed API 102 已随仓库附带在 app/libs/libxposed-api-102.0.0.jar，无需额外下载

./gradlew :app:testDebugUnitTest :app:assembleRelease
```

产物位于：`app/build/outputs/apk/release/app-release.apk`

---

## ⚠️ 风险免责声明

- 本项目仅供个人技术学习与研究，基于 LSPosed 修改微信本地配置与内存行为实现功能解锁。
- **任何针对微信的 Xposed / LSPosed 注入均存在触发微信风控（账号异常、功能受限甚至封号）的风险，无法保证绝对安全。**
- 模块不伪造系统属性、不改动网络上报内容；但 LSPosed/Xposed 环境本身可能被检测标记。
- 强烈建议**先在小号上测试**（发朋友圈可先选“仅自己可见”），请自行做好 Root / LSPosed 环境隐藏，并精简微信作用域内勾选的模块数量。
- 使用本项目产生的一切后果由使用者自行承担。

---

## 🙏 致谢

- 感谢所有为本项目提交改进的贡献者。

## 许可证

本项目采用 [GNU General Public License v3.0 or later](LICENSE) 许可证（SPDX: GPL-3.0-or-later）。
