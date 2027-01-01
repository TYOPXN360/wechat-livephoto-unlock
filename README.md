# WeChat LivePhoto Unlock — KernelSU BootClasspath 方案

本分支是一套与 main 分支平行的独立实现，源码只包含 KernelSU 模块 `ksu-livephoto-oem/` 和一次性云控模块 `livephoto-cloud/`，不包含 main 的 `app/` LSPosed 解锁代码。

它面向愿意使用 KernelSU、并希望减少微信进程内长期 Xposed hook 的用户：KernelSU 模块提供 OEM 实况核心，`livephoto-cloud` 只在需要时一次性写入微信本地云控开关。

## 与 main 分支的区别

| 用户 / 分支 | 实现路线 | 是否需要 KernelSU | 是否需要 LSPosed | 风控等级 |
| --- | --- | --- | --- | --- |
| main 分支 | 完整 LSPosed 解锁模块，在微信进程内 hook 并补全实况链路 | 不需要 | 需要，通常长期启用 | 较高（LSPosed 模块长期启用，hook 面较大） |
| 本分支：白名单用户 | KernelSU boot classpath 接入 OEM 引擎；不安装 helper | 需要（KernelSU + metamodule，Android 12+） | 不需要 | 较低（仅就微信内 hook 暴露而言） |
| 本分支：非白名单用户 | KernelSU boot classpath + 一次性 LivePhotoCloud 云控写入 | 需要（KernelSU + metamodule，Android 12+） | 只在写入云控时短暂启用 helper，之后关闭作用域并重启微信 | helper 作用域内较高；关闭并重启后较低（仅就微信内 hook 暴露而言） |

main 分支的说明见 [main README](https://github.com/TYOPXN360/wechat-livephoto-unlock/blob/main/README.md)。

其它区别：

- **实况核心来源**：main 分支使用模块自身的 LSPosed 实现/hook；本分支使用 Redmi stock 的 OEM `LivePhotoCore` 与 `livephoto-lite.jar`。
- **额外功能**：main 分支包含自动播放、缩略图角标、Pixel 视频兼容修复等增强；本分支不包含这些附加 hook。
- **适配方式**：main 分支需跟进微信内部类做版本适配；本分支取决于 OEM 引擎、厂商/API level 白名单与本地云控，微信升级后需复核。

### 微信的厂商白名单

微信会检查 `Build.MANUFACTURER` 与 API level；白名单厂商和门槛如下：

- Xiaomi、vivo、HONOR：API 34+
- OPPO、realme、OnePlus、meizu（魅族）、nubia（努比亚）：API 35+
- samsung：API 36+
- motorola：API 37+

其他厂商（如 Google Pixel）或 API 低于门槛的设备按“非白名单用户”处理，需要额外实验项 `clicfg_live_photo_extra_manufacturer`；`ksu-livephoto-oem` 的安装脚本也按这张表判断是否自动安装 `livephoto-cloud`。这里比较的是厂商字符串，不是品牌名或具体机型：如果 Redmi 设备的 `Build.MANUFACTURER` 报告为 `Xiaomi`，就会命中。名单来自当前已验证微信版本的 `Loq/b`，后续微信版本可能变化。


> 注：风控等级只按微信进程内是否加载本方案相关的 LSPosed/Xposed 模块做相对比较，不是封号概率或实测统计。KernelSU/root、boot classpath 调整和本地实验数据仍有被检测或风控的可能，本方案不能保证零风险。

**本方案的微信风控说明文案：**

> 本方案不在微信里长期保留 Xposed/LSPosed 模块。KernelSU boot-classpath 模块只提供 OEM 实况核心；白名单品牌不需要 LSPosed 辅助模块，非白名单品牌也只在写入本地云控时短暂启用 LivePhotoCloud，看到成功提示后应立即取消作用域并重启微信。相对 main 的完整 LSPosed 模块（需要长期启用），本方案缩短了微信内的 hook 暴露时间；但 KernelSU/root、boot classpath 调整与本地实验数据仍有被检测或风控的可能，无法保证零封号风险，请用小号测试并做好环境隐藏。

## 优势
- 对微信跨版本兼容性好,无需担心微信更新会失效的问题
- 微信风控程度较低,白名单品牌不需要在微信进程中持续hook注入；非白名单品牌写入云控后也可以关闭 helper 作用域，不长期保留 Xposed hook。
- 直接使用 OEM 的原厂实况引擎，不需要自己重写识别与播放核心；bug少。也不修改微信 APK、`sharedLibraryFiles` 或 MediaProvider。
- 云控值保存在微信自己的本地数据中，helper 关闭后仍然生效，直到下一次微信升级或清除微信数据。
- KernelSU 模块带有 classpath 加载失败自动禁用兜底，降低启动阶段配置不兼容导致反复卡开机的风险。

## 劣势

- 必须使用 KernelSU (不支持Apatch和Magisk)和 metamodule，Android 12+；late-load 模式与普通 Magisk 不兼容，安装和排错门槛高于 main 的纯 LSPosed 方案。
- 依赖 Redmi stock 的闭源 OEM `livephoto-lite.jar`；不同 Android 版本、其他 ROM、HEIC 照片或替换过 MediaProvider 的环境需要单独验证。OEM 系统本来就有实现，本方案主要面向类原生/GSI。
- 非白名单厂商仍需要在 LSPosed/Vector 中启用一次 `livephoto-cloud`；helper 本身也是 libxposed 模块，只是写入完成后可立即关闭。
- 微信升级、清除数据或切换账号后，本地云控可能失效或变化，需要重新写入；厂商白名单和云控项均以当前已验证的微信版本为参考。
- 本分支不包含 main 的自动播放、缩略图角标、Pixel 视频兼容修复等附加增强功能。

## 简单原理

1. 微信 APK 自带的 `com.motion.core.LivePhotoCore` 是桩类；OEM ROM 会在系统 boot classpath 中提供同名实现，父加载器会优先命中。这个分支通过 KernelSU 在启动早期把 Redmi 的 OEM 实现放到系统 boot classpath，因此微信会加载系统实现，而不是 APK 里的桩类。
2. 微信还会按 `Build.MANUFACTURER` 与 API level 判断厂商白名单，并结合本地云控开关决定是否初始化核心。名单外设备需要额外实验项 `clicfg_live_photo_extra_manufacturer` 等开关；`livephoto-cloud` 在微信启动时一次性写入这些本地实验/Repairer 开关，写入后即可关闭其作用域。
3. 因此本分支不靠长期 method hook 来补全实况功能，而是“KernelSU 提供 OEM 引擎，微信自身代码负责运行，helper 只负责补齐本地云控门控”。

详细原理（jar 挂载、BOOTCLASSPATH 顺序、initrc、启动兜底等）见 [KernelSU 模块 README](ksu-livephoto-oem/README.md)；详细机制（触发点、MMKV 结构、写入的完整开关列表等）见 [LivePhotoCloud README](livephoto-cloud/README.md)。

## 安装与使用

1. 在 KernelSU Manager 中刷入 `ksu-livephoto-oem` 构建产物并重启设备。
2. 安装脚本按微信的厂商/API 白名单判断。名单外或 API 低于门槛时，会自动安装随包的 `livephoto-cloud` APK，并在安装日志中打印首次使用步骤。白名单设备不需要、也不会自动安装它；具体门槛见 KernelSU README。
3. 如果自动安装失败，APK 位于 `/data/adb/modules/WeChatLivePhotoUnlock/tools/livephoto-cloud.apk`，可以在安装日志确认后手动安装。

### 开启飞行模式：非白名单用户首次写入

1. 在 LSPosed/Vector 中启用 `LivePhotoCloud`，作用域只勾选微信（`com.tencent.mm`）。
2. 开启飞行模式。
3. 进入微信，等待出现 `实况云控已全部写入成功` 的 Toast。
4. 强制停止微信。
5. 关闭飞行模式。
6. 再次启动微信。

写入成功后，请在 LSPosed/Vector 中取消 `LivePhotoCloud` 的微信作用域；建议在步骤 4 之后、步骤 6 之前完成，这样最后的启动不会再次触发写入。如果步骤 6 时它仍在作用域内，会再写入一次并弹出成功 Toast，随后取消作用域并重启微信即可。云控值会保留到下一次微信升级或清除微信数据前。

白名单用户不需要本节流程；KernelSU 模块的 boot classpath 修改本身需要重启才能生效。安装脚本只负责安装 `livephoto-cloud`，不会替你在 LSPosed/Vector 中启用它。

## 构建

```sh
# 一次性云控小模块；release 签名需要 KS_FILE / KS_PASS / KS_ALIAS，否则可先构建 debug
./gradlew :livephoto-cloud:assembleDebug
./gradlew :livephoto-cloud:assembleRelease

# KernelSU zip；会自动查找 livephoto-cloud 的 release/debug APK，也可以用 LIVEPHOTO_LSP_APK 指定
( cd ksu-livephoto-oem && ANDROID_HOME=/path/to/android-sdk ./build.sh )
```

构建需要 JDK 21 与 Android SDK（compileSdk 36 / buildTools 36.0.0）。KernelSU 构建脚本还会校验配套 APK 的 libxposed 元数据。

## 许可证

- `ksu-livephoto-oem/`：Apache-2.0，见 [ksu-livephoto-oem/LICENSE](ksu-livephoto-oem/LICENSE)。
- `livephoto-cloud/`：GPL-3.0-or-later，见仓库根 [LICENSE](LICENSE)。
- 小米 OEM 引擎及其他第三方组件：见 [ksu-livephoto-oem/THIRD_PARTY_NOTICES.md](ksu-livephoto-oem/THIRD_PARTY_NOTICES.md)；它们不适用上述许可证。
