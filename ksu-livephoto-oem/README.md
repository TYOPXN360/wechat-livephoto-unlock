# WeChat LivePhoto OEM (KernelSU)

将 Redmi/Xiaomi 的 Live Photo 引擎放到系统 boot classpath 上，让微信直接加载
OEM 实现，而不是 APK 里的桩类。

对于不在微信 8.0.82 厂商白名单内的设备，安装脚本会在刷入模块时自动安装
配套的 LivePhotoCloud libxposed 模块（源码位于 `../livephoto-cloud/`，包名
`com.ty.livephotocloudunlock`）。这个配套模块只负责一次性写入云控实验项；
写入后关闭它的作用域并重启微信即可。本模块自身仍不向微信进程注入 hook。

## 工作原理

- `livephoto-oem.jar` 只含 `com.motion.core.LivePhotoCore`（与微信桩类同名）。
- `livephoto-lite.jar` 是 Redmi stock 的 `com.motion.core.LivePhotoCoreImp` 与
  `com.xiaomi.camera.livephotosdk.*`，构建时追加的 `classes2.dex` 提供 MiSight stub。
- `post-fs-data.sh` 只做预检，不修改 classpath：检查导出文件格式、模块文件和
  KernelSU 启动模式。如果上一次启动在激活后没有走到 boot completed，则直接判定失败。
- `post-mount.sh` 在 KernelSU 的阻塞 post-fs-data 阶段执行，此时 metamodule 已挂载
  完模块。它先校验模块内的两个 jar 与 `/system/framework/` 下实际挂载文件逐字节一致，
  再只向 `/data/system/environ/classpath` 的 `BOOTCLASSPATH` 追加
  `/system/framework/livephoto-oem.jar`。`DEX2OATBOOTCLASSPATH` 必须保持为
  `BOOTCLASSPATH` 的前缀（ART 启动时强制检查），所以不能同时修改它。
- `initrc/livephoto-oem.rc` 在 `ksud post-fs-data`（含 post-mount）结束后再次
  `load_exports`，随后启动的 zygote 会携带新的 classpath。
- `boot-completed.sh` 检查新启动的 init 环境/系统进程环境里是否真的带上了
  boot jar；成功后清除启动标记，失败则触发自动禁用。
- 不修改 bootclasspath fragment，不修改 MediaProvider，也不改动微信的
  `sharedLibraryFiles`。本模块自身不向微信进程加载 Xposed/LSPosed 模块；
  但对于非白名单厂商，安装脚本会额外安装配套的 LivePhotoCloud LSPosed
  模块来一次性写入额外实验项（需启用一次后关闭作用域，见下文）。

## 加载失败兜底

任一阶段失败都会：

1. 在模块根目录创建空的 `disable` 文件；
2. 把 `module.prop` 的 `description` 改为 `加载失败，已自动禁用`；
3. 将原因追加到 `load-failure.log`；
4. 如果在注入前检测到失败，本次启动不注入 classpath；在 `boot-completed`
   阶段才发现失败时，系统已完成本次启动，禁用只影响下一次启动。

失败点包括：

- `post-fs-data.sh` 预检失败（不支持的 Android/classpath 格式、缺文件、late-load）；
- 上一次启动在激活后没有到达 `sys.boot_completed`（启动循环保护）；
- `post-mount.sh` 发现挂载出来的 jar 缺失、为空或与模块源文件不一致；
- classpath 构建/回写失败，或 `DEX2OATBOOTCLASSPATH` 不再是 `BOOTCLASSPATH` 前缀；
- `boot-completed.sh` 发现 init/系统进程的 `BOOTCLASSPATH` 中没有本模块的 jar。

下一次启动时 KernelSU 会因为 `disable` 跳过该模块。修好问题后重新安装模块 zip
即可重新启用（或手动删除 `disable` 并恢复 `module.prop` 描述）。已激活后未能
完成启动的标记文件是 `.livephoto-boot-pending`，它会在成功启动后被删除；因此
如果模块导致 bootloop，第二次启动会在注入前自动禁用它。

这个兜底只覆盖系统启动阶段的加载失败，不覆盖微信服务端关闭实况功能、微信
对某个入口的实验开关、KernelSU 的微信 App Profile 卸载模块、HEIC 照片或
MediaStore 未索引 XMP 等运行时门控。

其中，非白名单厂商所需的额外厂商实验项由配套 LivePhotoCloud 模块处理；
这不会改变上面的兜底范围。

## 环境要求

- KernelSU，且 metamodule 能在 app 启动前挂载 `system/framework/`；
  NoMount、Magic Mount、OverlayFS、tmpfs/ext4 均可。
- 需要 KernelSU 的 `post-mount.sh`、`boot-completed.sh` 和 `initrc` 注入；
  late-load 模式、以及编译/刷入时禁用了 custom rc 的 KernelSU 不支持。
- Android 12+（`/data/system/environ/classpath` 由 `derive_classpath` 生成）。
- 非白名单厂商需要支持 libxposed API 102 的 LSPosed/Vector 管理器来启用
  配套 LivePhotoCloud；本 KernelSU 模块自身不依赖 Xposed。
- 建议先在 ZeroOne AOSP 17 上验证；其他 ROM 的 `classpath` 导出格式若不同，
  安装后会被预检识别并自动禁用。

## 构建

需要 JDK 17+、Android SDK `android.jar` 与 `d8`：

```sh
ANDROID_HOME=/path/to/android-sdk ./build.sh
# 或
ANDROID_JAR=/path/to/android.jar D8=/path/to/d8 ./build.sh
```

`vendor/livephoto-lite.jar` 是构建输入；如需替换版本，可设置
`LIVEPHOTO_LITE_JAR=/path/to/livephoto-lite.jar`。产物位于
`dist/wechat-livephoto-oem-<version>.zip`。

构建 KSU zip 之前需要先构建配套 LivePhotoCloud APK（需要 Android SDK 36、JDK 21）：

```sh
( cd .. && ./gradlew :livephoto-cloud:assembleDebug )
# 或设置 KS_FILE / KS_PASS / KS_ALIAS 后使用 assembleRelease
```

`build.sh` 会自动查找 `livephoto-cloud/build/outputs/apk/release/*.apk`，
找不到时再查找 `debug/*.apk`；也可以手动指定：

```sh
LIVEPHOTO_LSP_APK=/path/to/livephoto-cloud.apk ANDROID_HOME=/path/to/sdk ./build.sh
```

`build.sh` 会校验 APK 的 libxposed 元数据并把它放进模块的 `tools/` 目录。

## 安装与验证

1. 在 KernelSU 的微信 App Profile 中关闭“卸载模块”选项，否则微信进程看不到
   `/system/framework/livephoto-lite.jar`。
2. 通过 KernelSU Manager 安装 zip 并重启。手动拷贝模块目录时，需确保 initrc 已
   重新生成（例如执行 `ksud initrc refresh`），否则下一次启动会被自动禁用。

> 注意：本分支的 KernelSU 模块 ID 已从旧的 `com.ty.wechatlivephotounlock`
> 改为 `WeChatLivePhotoUnlock`。如果手机上还安装着旧 ID 的模块，请先在
> KernelSU Manager 中卸载旧模块再刷入新 zip，避免两个模块同时修改 classpath。

安装时 `customize.sh` 会打印厂商检测结果。若不满足微信 8.0.82 的厂商/API
门槛，它会自动执行 `pm install -r` 安装随包的
`tools/livephoto-cloud.apk`（包名 `com.ty.livephotocloudunlock`），并打印
一次性使用步骤。自动安装失败时，日志会给出 APK 路径供手动安装。
3. 验证 classpath 导出文件已经更新：

```sh
su -c 'getprop ro.build.version.sdk'
su -c 'grep -o "/system/framework/livephoto-oem.jar" /data/system/environ/classpath'
```

   也可以在微信进程启动后直接看环境变量：

```sh
su -c 'p=$(pidof com.tencent.mm); tr "\0" "\n" < /proc/$p/environ | grep ^BOOTCLASSPATH='
```

4. 打开微信相册，确认实况照片出现。如果微信日志显示
   `checkPhoneIsSupportToInit >> livePhoto switch is close`，则微信自身的
   配置开关未开启，classpath 无法绕过该门控。

若模块被自动禁用，KernelSU 中的描述会变为 `加载失败，已自动禁用`，可在模块目录
的 `load-failure.log` 查看具体原因。

## 非白名单厂商的配套 LSPosed 模块

微信 8.0.82 的 `Loq/b` 在初始化核心前会检查 `Build.MANUFACTURER` 和 API
级别；不满足时再读取 `clicfg_live_photo_extra_manufacturer`（默认 false）。
KSU 模块只补系统 boot classpath，无法修改这段代码，所以非白名单厂商还需要
把这个额外实验项写为 true。

安装阶段 `customize.sh` 会按同样的厂商/API 门槛判断（见下方“兼容性与限制”），
不满足时自动安装随包附带的 `tools/livephoto-cloud.apk`（包名
`com.ty.livephotocloudunlock`），并在安装日志中打印以下一次性步骤：

1. 在 LSPosed/Vector 管理器中启用 LivePhotoCloud。
2. 作用域只勾选微信（`com.tencent.mm`）。
3. 启动微信，等待出现 Toast：`实况云控已全部写入成功`。
4. 回到管理器取消 LivePhotoCloud 的微信作用域。
5. 强行停止并重新打开微信。云控开关会保留到下次微信升级或清除微信数据前。

这个模块也写入聊天、朋友圈、收藏和视频号的其它实况布尔开关，不会改时长、
编码等数值配置。它使用 libxposed API 102，不使用 YukiHook，源码与完整开关
列表见 `../livephoto-cloud/README.md`。写入后请关闭其微信作用域，不要在微信
里长期保留该 hook。

如果自动安装失败，安装日志会打印 APK 路径；APK 也保留在模块目录
`/data/adb/modules/WeChatLivePhotoUnlock/tools/livephoto-cloud.apk`，可以手动安装。

本 KSU 模块的 classpath 修改仍需重启设备后生效。

## 兼容性与限制

- 微信 8.0.82 的 `Loq/b` 在初始化核心前会检查 `clicfg_live_photo_switch`
  （读取时本地默认值为 true，服务端可下发 0 关闭），并按 `Build.MANUFACTURER` /
  API level 过滤厂商。当前已知的放行条件包括 Xiaomi (API 34+)、
  OPPO/realme/OnePlus/魅族/努比亚 (API 35+)、vivo/HONOR (API 34+)、
  samsung (API 36+)、motorola (API 37+)。其他厂商需要额外实验项
  `clicfg_live_photo_extra_manufacturer`（默认 false）。它检查的是
  `Build.MANUFACTURER`，不是 `Build.BRAND`，也不检查具体机型；本模块不伪造成
  系统属性，也不 hook 微信来绕过这些限制。
- 朋友圈、收藏、视频号等入口还存在独立于核心初始化的服务端实验项（例如
  `clicfg_sns_check_sys_live_photo`、`clicfg_sns_publish_live_photo_v2`、
  `clicfg_sns_save_live_photo`、`clicfg_fav_live_photo_android`、
  `clicfg_finder_*live_photo*`）。核心 classpath 解锁不会改变这些入口开关。
- 如果 ROM 的 boot classpath 已经有 `com.motion.core.LivePhotoCore`，追加在末尾
  的本模块类会被前面的 OEM 类遮蔽；本模块主要面向缺少该实现的类原生/GSI ROM。
- Redmi 引擎会读取 MediaStore 的 `_id`、`mime_type`、`xmp`，并显式排除
  `mime_type` 包含 `heic` 的图片。它要求照片已被 MediaStore 收录且 xmp 中有动态
  照片元数据。AOSP 17 的 MediaProvider 已有 `xmp` 列并在扫描时写入；更老的
  Android 或替换过 MediaProvider 的 ROM 需要单独验证。
- `livephoto-lite.jar` 来自 Redmi stock Android 17。不同 Android 版本或其他 OEM
  的媒体格式兼容性需要单独验证；本模块不修改 MediaProvider。
- 本方案避免的是 KernelSU 模块自身在微信进程内的 hook；非白名单厂商仍需
  启用一次配套的 LivePhotoCloud LSPosed 模块来写入实验项，写入后必须取消
  其作用域并重启微信。框架注入和 root 本身仍可能有检测风险。

说明：本模块为分支专属的 OEM 适配，许可证见 `LICENSE` 与
`THIRD_PARTY_NOTICES.md`。根目录其他模块仍保持原许可证。
配套 `livephoto-cloud` 使用 GPL-3.0-or-later，源码与许可证见该目录 README
与仓库根 `LICENSE`。
