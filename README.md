# WeChat LivePhoto Unlock

本仓库包含三套可独立选择的方案：

- **完整 LSPosed 解锁模块**（`app/`）：直接 hook 并补全微信实况照片链路，不依赖 KernelSU。
- **KernelSU boot-classpath 模块**（`ksu-livephoto-oem/`，模块 ID `WeChatLivePhotoUnlock`）：把 Redmi OEM 的 `LivePhotoCore` 与 `livephoto-lite.jar` 放入系统 boot classpath。
- **一次性云控写入模块**（`livephoto-cloud/`，包名 `com.ty.livephotocloudunlock`）：libxposed API 102 小模块，在微信主进程启动时一次性把实况相关开关写成开启，弹出成功 Toast 后即可关闭作用域。

`ksu-livephoto-oem` 与 `livephoto-cloud` 配合使用；原 `app/` 是另一条独立的完整 LSPosed 方案。**不要把 `livephoto-cloud` 与旧的完整 `app/` hook 模块同时启用。**

## KernelSU + 一次性云控方案

- `ksu-livephoto-oem/` 提供 OEM `com.motion.core.LivePhotoCore` 与 `com.xiaomi.camera.livephotosdk.*` 所需的系统 boot classpath，不修改微信 APK、`sharedLibraryFiles` 或 MediaProvider。
- `livephoto-cloud/` 只用系统框架的 `Instrumentation.callApplicationOnCreate` 取得微信 Application，然后通过微信自己的 MMKV 写入 17 个 `clicfg` 实况开关和 9 个 Repairer `_Int` 开关，并弹出 Toast。它不使用 YukiHook，也不使用旧 Xposed API 82；目标 API 与最低 API 均为 libxposed API 102。
- 微信 8.0.82 按 `Build.MANUFACTURER` 与 API level 判断厂商白名单；名单外或 API 低于门槛时需要额外实验项 `clicfg_live_photo_extra_manufacturer`。因此 KernelSU 安装脚本会在非白名单设备上自动安装随包的 `livephoto-cloud` APK，并打印一次性使用步骤。

**使用步骤：**

1. 在 KernelSU Manager 中刷入 `ksu-livephoto-oem` 构建产物并重启设备。
2. 非白名单设备按安装日志提示，在 LSPosed/Vector 中启用 `LivePhotoCloud`，作用域只勾选微信（`com.tencent.mm`）。
3. 启动微信，等待出现 `实况云控已全部写入成功` 的 Toast；随后在管理器中取消该模块的微信作用域，并重启微信。云控开关会保留到下一次微信升级前。
4. 白名单设备不需要 `livephoto-cloud`，安装脚本也不会自动安装它。
5. 自动安装失败时，APK 位于安装后的模块目录：`/data/adb/modules/WeChatLivePhotoUnlock/tools/livephoto-cloud.apk`。

**构建：**

```sh
# 小模块（release 签名需要 KS_FILE / KS_PASS / KS_ALIAS；也可用 assembleDebug）
./gradlew :livephoto-cloud:assembleDebug
./gradlew :livephoto-cloud:assembleRelease

# KernelSU zip（自动查找 livephoto-cloud 的 release/debug APK，也可以设置 LIVEPHOTO_LSP_APK）
( cd ksu-livephoto-oem && ANDROID_HOME=/path/to/android-sdk ./build.sh )
```

详细说明：

- [KernelSU 模块](ksu-livephoto-oem/README.md)
- [LivePhotoCloud 一次性云控模块](livephoto-cloud/README.md)

**风险提示：** KernelSU/root 本身、以及短时间启用 libxposed 模块仍可能被检测。`livephoto-cloud` 写入完成后应关闭作用域，不要长期保留 hook；请先用小号测试。

---

## 原有完整 LSPosed 解锁模块（`app/`）

面向微信 **8.0.81+** 及非白名单安卓机型（如 Pixel 等）完整解锁微信实况照片（Live Photo）：相册 LIVE 识别、聊天与朋友圈收发、动态播放与保存导出。以下保留原有 `app/` 模块的说明。

### ✨ 更新内容（v2.12.0 – v2.16.1）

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

### ✅ 已验证功能矩阵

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

### 📦 安装使用

1. 安装本仓库 Release 中的 APK（或自行构建）
2. 打开 **LSPosed 管理器** → 启用 **LivePhotoUnlock**
3. 作用域**仅勾选微信（`com.tencent.mm`）**
4. 强行停止微信并重新打开即可生效
5. 微信后续升级大版本前，建议先在 LSPosed 中临时关闭本模块

---

### 🛠 本地构建

```bash
# 环境要求：JDK 21、Android SDK（compileSdk 36 / buildTools 36.0.0）
# 1. 配置 local.properties：sdk.dir=/path/to/android-sdk
# 2. 准备签名 keystore（可通过环境变量 KS_FILE / KS_PASS / KS_ALIAS 指定）

./gradlew :app:testDebugUnitTest :app:assembleRelease
```

产物位于：`app/build/outputs/apk/release/app-release.apk`

---

### ⚠️ 风险免责声明

- 本项目仅供个人技术学习与研究，基于 LSPosed 修改微信本地配置与内存行为实现功能解锁。
- **任何针对微信的 Xposed / LSPosed 注入均存在触发微信风控（账号异常、功能受限甚至封号）的风险，无法保证绝对安全。**
- 模块不伪造系统属性、不改动网络上报内容；但 LSPosed/Xposed 环境本身可能被检测标记。
- 强烈建议**先在小号上测试**（发朋友圈可先选“仅自己可见”），请自行做好 Root / LSPosed 环境隐藏，并精简微信作用域内勾选的模块数量。
- 使用本项目产生的一切后果由使用者自行承担。

---

### 🙏 致谢

- 感谢所有为本项目提交改进的贡献者。

## 许可证

- `app/` 与 `livephoto-cloud/`：GPL-3.0-or-later，见根目录 [LICENSE](LICENSE)。
- `ksu-livephoto-oem/`：Apache-2.0，见 [ksu-livephoto-oem/LICENSE](ksu-livephoto-oem/LICENSE)。其中的小米 OEM 引擎为闭源第三方，见 [THIRD_PARTY_NOTICES.md](ksu-livephoto-oem/THIRD_PARTY_NOTICES.md)。
- KernelSU zip 中附带的 LivePhotoCloud APK 仍按 GPL-3.0-or-later 分发。
