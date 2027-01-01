# LivePhotoCloud — 微信实况云控一次性写入（libxposed API 102）

本模块与同仓库的 KernelSU boot-classpath 模块 `ksu-livephoto-oem` 配套使用。它不实现 `com.motion.core.LivePhotoCore`，也不替代系统层实况引擎，只负责在微信主进程启动后，把微信本地的实况照片相关实验/修复器开关一次性写成开启，然后依次弹出多条 Toast，提示可以关闭本模块作用域并重启微信。

- 包名：`com.ty.mm.livephoto.cloud.unlock`
- 应用标签：`LivePhotoCloud`
- 作用域：`com.tencent.mm`
- 入口：`com.ty.mm.livephoto.cloud.unlock.LivePhotoCloudHook`
- libxposed：`minApiVersion=102`、`targetApiVersion=102`、`staticScope=true`
- 许可证：GPL-3.0-or-later（仓库根目录的 `LICENSE`）

## 什么时候需要它

当前已验证微信版本的 `Loq/b.<clinit>` 会按 `Build.MANUFACTURER` 和 API 级别判断厂商是否在白名单内。名单外（或 API 低于门槛）时，它还会读取 `clicfg_live_photo_extra_manufacturer`，默认 false。这个门控是微信代码里的判断，KSU 模块只补系统 boot classpath 不能绕过它。

KSU 模块的安装脚本会在非白名单设备上自动安装本模块，并在安装日志中打印一次性使用步骤。白名单设备不需要本模块。系统里仍必须有 KSU boot-classpath 模块提供真正的 OEM `LivePhotoCore`。

## 工作方式

1. 模块被注入微信主进程后，只 hook 系统框架的 `android.app.Instrumentation.callApplicationOnCreate(Application)`，在微信 `Application.onCreate` 完成后取得 Application 上下文。
2. 等待微信自己的 MMKV 初始化完成后，写入本地云控数据；最多尝试 4 次。
3. 成功后依次弹出三条 Toast，第一条为两行：

```text
实况云控已全部写入成功
本次修改在微信下次更新前始终保持有效
```

后两条：

```text
请取消本模块的微信作用域
然后重启微信
```

4. 失败时依次弹出三条 Toast：

```text
实况云控写入失败
请重启微信重试
失败详情见 LSPosed 日志
```

写入的值保存在微信自己的 MMKV 文件中；关闭本模块作用域并重启微信后依旧有效，直到下一次微信升级或清除微信数据。

模块不 hook 微信的业务类，不修改微信 APK，也不主动杀死或重启微信。

## 写入的项

写入的是当前已验证微信版本中已确认存在的布尔门控。数值、时长、编码、remux 配置和错误上报类配置不写。

### Expt（clicfg）

```text
clicfg_live_photo_switch
clicfg_live_photo_extra_manufacturer
clicfg_chatting_c2c_live_send_v4
clicfg_chatting_c2c_live_preview_v2
clicfg_chatting_c2c_live_album_auto_enable
clicfg_sns_publish_live_photo_v2
clicfg_sns_check_sys_live_photo
clicfg_sns_save_live_photo
clicfg_sns_pre_download_live_photo
clicfg_fav_live_photo_android
clicfg_finder_support_live_photo_enable
clicfg_finder_comment_live_photo_enable
clicfg_finder_comment_live_photo_post_enable
clicfg_finder_post_mj_image_edit_live_photo_switch
clicfg_finder_live_photo_load_image_enable
clicfg_finder_live_photo_pre_render_enable
clicfg_textstatus_gallery_enable_live_photo_android
```

写入 `${uin}_WxExptAppKeyMmkv` 和 `${uin}_WxExptAppIdMmkv`。如果某个 key 还没有映射，就使用本地伪造实验项 `ExptId=99999`；如果已有服务端实验 ID，则保留原 ID 并更新对应实验项里的 `Args`。因此不会破坏已有同名实验，也兼容 WABTest 写入的 `99999` 项。

### Repairer

真实设备上的 Repairer MMKV 已验证使用 `_Int` 后缀（例如 `RepairerConfig_ScreenShotActionSkipScreenshot_Int`），所以写入以下完整 key，值为整数 1：

```text
RepairerConfig_Chatting_C2C_Live_Send_V4_Int
RepairerConfig_Chatting_C2C_Live_Preview_V2_Int
RepairerConfig_Chatting_C2C_Live_Album_Auto_Enable_Int
RepairerConfig_SnsPublishLivePhoto_Int
RepairerConfig_SnsSaveLivePhoto_Int
RepairerConfig_SnsCheckSysLivePhoto_Int
RepairerConfig_SnsLivePhotoPreDownload_Int
RepairerConfig_SnsPreDownloadLivePhoto_Int
RepairerConfig_TextStatus_Gallery_LivePhoto_Enable_Int
```

`RepairerConfig_Chatting_C2C_Live_Hevc_Soft_Encode` 是编码策略而非功能开关，不在此模块的修改范围内。

## 开启飞行模式：一次性写入流程

1. 在 LSPosed/Vector 中启用 `LivePhotoCloud`，作用域只勾选微信 `com.tencent.mm`（主进程）。
2. 开启飞行模式。
3. 进入微信，等待 `实况云控已全部写入成功` 的 Toast。
4. 强制停止微信。
5. 关闭飞行模式。
6. 再次启动微信。

写入成功后，请在 LSPosed/Vector 中取消本模块的微信作用域；建议在步骤 4 之后、步骤 6 之前完成，这样最后的启动不会再次触发写入。云控值会保留到下一次微信升级或清除微信数据前。

如果模块保持在作用域内，每次微信主进程启动都会再次写入并弹出提示。看到成功后建议立即关闭作用域。

## KSU 模块自动安装

`ksu-livephoto-oem/customize.sh` 在安装时按微信的规则检查 `ro.product.manufacturer` 与 `ro.build.version.sdk`。在白名单以外（或 API 低于门槛）时，安装脚本会执行：

```text
pm install -r /data/adb/modules/WeChatLivePhotoUnlock/tools/livephoto-cloud.apk
```

并打印如何启用、使用和关闭本模块。自动安装失败时，安装日志会给出 APK 路径，需要手动安装。

## 构建

项目根目录是同一个 Gradle 工程：

```sh
cd <repo-root>
./gradlew :livephoto-cloud:assembleDebug
# 或使用 release 签名（需要设置 KS_FILE / KS_PASS / KS_ALIAS，与现有 app 相同）
./gradlew :livephoto-cloud:assembleRelease
```

debug 产物：`livephoto-cloud/build/outputs/apk/debug/livephoto-cloud-debug.apk`。

KSU 模块的 `build.sh` 会优先查找本模块的 release APK，其次查找 debug APK；也可以用 `LIVEPHOTO_LSP_APK=/path/to/apk` 指定。release 构建需要设置签名环境变量；未设置时默认查找仓库根目录的 `release.keystore`，无该文件时请先使用 debug 构建测试。

## 限制与风险

- 这是微信进程内的 libxposed 注入。虽然只写入一次本地数据，框架注入本身仍可能被检测；请自行评估账号风险，并只在小号上测试。
- 云控数据保存在微信数据目录。微信升级、清除数据或更换账号后可能需要重新执行一次写入。
- 本地实验值可能覆盖服务端下发的配置；这本来就是本模块的目的。调整完成后建议关闭本模块作用域。
- 不要和其他会改写同一批云控项的微信 Xposed 模块同时保持启用；本模块只负责写配置，不提供实况核心。
- 其中的 `clicfg_finder_*`、`clicfg_sns_*` 等项是否能生效，仍取决于对应微信版本的代码路径；若某个入口仍不可用，需要再查对应的开关。

## 致谢

- [HdShare/WABTest](https://github.com/HdShare/WABTest)：本地伪造实验项的写入思路。
- [lyg1106-cell/wechat-livephoto-unlock-zygisk](https://github.com/lyg1106-cell/wechat-livephoto-unlock-zygisk) 与 [sherrys8/WCS](https://github.com/sherrys8/WCS)：实况相关 `clicfg` 与 Repairer key 的参考。

核心实现使用 libxposed API 102，不依赖 YukiHook，也不包含 Xposed API 82。
