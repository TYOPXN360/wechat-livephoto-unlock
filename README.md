# WeChat LivePhoto Unlock — KernelSU BootClasspath 方案

本分支在原有仓库上增加了与 KernelSU 配合的实况照片路线：

- **`ksu-livephoto-oem/`**：KernelSU 模块，模块 ID 为 `WeChatLivePhotoUnlock`。把 Redmi/Xiaomi OEM 的 `LivePhotoCore` 和 `livephoto-lite.jar` 放入系统 boot classpath，不修改微信 APK、`sharedLibraryFiles` 或 MediaProvider。
- **`livephoto-cloud/`**：libxposed API 102 小模块，包名 `com.ty.livephotocloudunlock`。在微信主进程启动时写入 17 个实况 `clicfg` 开关和 9 个 Repairer `_Int` 开关，并弹出成功 Toast；随后可以关闭作用域。
- 仓库中原有的 `app/` 完整 LSPosed 解锁模块仍保留，但它属于另一条独立路线。不要把 `livephoto-cloud` 与该模块同时启用。

详细说明和完整开关列表见：

- [KernelSU 模块 README](ksu-livephoto-oem/README.md)
- [LivePhotoCloud README](livephoto-cloud/README.md)

## 安装与使用

1. 在 KernelSU Manager 中刷入 `ksu-livephoto-oem` 构建产物并重启设备。
2. 安装脚本按微信 8.0.82 的 `Build.MANUFACTURER` 与 API level 判断厂商白名单。名单外或 API 低于门槛时，会自动安装随包的 `livephoto-cloud` APK，并在安装日志中打印一次性步骤。
3. 非白名单设备需要支持 libxposed API 102 的 LSPosed/Vector：启用 `LivePhotoCloud`，作用域只勾选微信（`com.tencent.mm`）。
4. 启动微信，等待 `实况云控已全部写入成功` 的 Toast 出现；然后在管理器中取消该模块的微信作用域，并重启微信。云控开关会保留到下一次微信升级前。
5. 白名单设备（如 Xiaomi API 34+）不需要、也不会自动安装 `livephoto-cloud`。具体门槛见 KernelSU README。
6. 如果自动安装失败，APK 位于 `/data/adb/modules/WeChatLivePhotoUnlock/tools/livephoto-cloud.apk`，可以在安装日志确认后手动安装。

注意：KernelSU 模块的 boot classpath 修改本身需要重启才能生效；安装脚本只负责安装 `livephoto-cloud`，不会替你在 LSPosed/Vector 中启用它。

## 构建

```sh
# 一次性云控小模块；release 签名需要 KS_FILE / KS_PASS / KS_ALIAS，否则可先构建 debug
./gradlew :livephoto-cloud:assembleDebug
./gradlew :livephoto-cloud:assembleRelease

# KernelSU zip；会自动查找 livephoto-cloud 的 release/debug APK，也可以用 LIVEPHOTO_LSP_APK 指定
( cd ksu-livephoto-oem && ANDROID_HOME=/path/to/android-sdk ./build.sh )
```

构建需要 JDK 21 与 Android SDK（compileSdk 36 / buildTools 36.0.0）。KernelSU 构建脚本还会校验配套 APK 的 libxposed 元数据。

## 限制与风险

- 需要 KernelSU 以及能在 app 启动前挂载 `system/framework/` 的 metamodule，Android 12+。late-load 模式不支持；KernelSU 的微信 App Profile 需关闭“卸载模块”。
- 非白名单厂商需要额外实验项 `clicfg_live_photo_extra_manufacturer`，必须在首次使用时通过 LSPosed/Vector 启用一次 `livephoto-cloud`；这也是本方案唯一需要的微信内 Xposed 注入，写入后应马上关闭。
- 微信版本升级后，厂商白名单和本地云控都可能变化；安装脚本中的厂商/API 门槛基于 8.0.82，云控值也可能需要重新写入。
- 该路线依赖 OEM 引擎。Redmi stock 的 `livephoto-lite.jar` 是小米的闭源组件；OEM 系统本来就有实现，类原生系统才需要本模块。
- KernelSU、root、LSPosed/Vector 环境本身可能被检测；这不等于零封号风险。请使用小号测试；本分支不保证任何账号或数据安全。

## 许可证

- `ksu-livephoto-oem/`：Apache-2.0，见 [ksu-livephoto-oem/LICENSE](ksu-livephoto-oem/LICENSE)。
- `livephoto-cloud/`：GPL-3.0-or-later，见仓库根 [LICENSE](LICENSE)。
- 小米 OEM 引擎及其他第三方组件：见 [ksu-livephoto-oem/THIRD_PARTY_NOTICES.md](ksu-livephoto-oem/THIRD_PARTY_NOTICES.md)；它们不适用上述许可证。
- 仓库中原有的 `app/` 等其他内容沿用仓库根许可证。
