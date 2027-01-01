# Changelog

## v2.17.0 (2027-01-01)

**包名 / 目标 API 更新 + MediaProvider 侧 Oplus 列兼容分支。**

- **包名更新**：`namespace` 与 `applicationId` 改为 `com.ty.wechatlivephotounlock`；旧包名 `me.livephoto.assist` 不再使用。
- **目标 API 升级**：`compileSdk` / `targetSdk` 升级到 Android 17（API 37），build-tools 37.0.0。
- **新增 MediaProvider 分支**：只对微信（`com.tencent.mm`）调用方补齐 Oplus 私有列 `o_is_live_photo` / `o_video_width` / `o_video_height` / `o_video_size` / `o_video_duration` / `o_cover_time_stamps`；其他调用方与其他查询原样放行。微信进程内的 hook 分支保留。
- **离线构建**：libxposed API 102 以 `app/libs/libxposed-api-102.0.0.jar` 随仓库附带，构建不再依赖 Maven 网络解析。

---

## v2.16.1 (2027-01-01)

**适配微信新版聊天相册（`LocalMediaPickerUI`）+ 朋友圈相册预览零闪烁 + 导出实况图支持 Google 相册原生播放。**

- **修复新版聊天相册看不到实况图 / 无角标**：hook `RepairerConfigC2CLiveImageSend` 与 `RepairerConfigC2CLiveAlbumAutoEnableConfig` 默认值，并在 `LocalMediaPickerUI.onCreate` 兜底放行 `local_media_picker_live_photo_mode = ENABLED_AUTO`，避免云控覆盖导致聊天相册跳过实况扫描。
- **新增新版聊天相册预览自动播放一次**：适配 `LocalMediaPreviewUI`（`v14.y`），点开或左右切页自动播放一次（不循环），滑走或销毁自动取消待播任务。
- **修复朋友圈发动态相册预览实况图闪烁**：`PixelVideoHelper` 的 `SurfaceView` 切换逻辑从黑名单改为严格白名单，仅对普通视频播放器（聊天视频、历史视频、收藏视频）生效，彻底排除 `ImagePreviewUI` / `LocalMediaPreviewUI` 及全部实况图播放器。
- **修复保存的实况图在 Google 相册不会动**：`LivePhotoMedia.streamConcat` 导出拼接时自动往 JPEG 头部注入标准 **Google Motion Photo 1.0 XMP** 元数据（保留 Exif、剥离过期 MotionPhoto XMP、精确写入追加 MP4 的 `Item:Length`），保存后在 Google 相册及各系统相册均可直接识别播放。

---

## v2.16.0 (2026-12-31)

**聊天实况播放零闪烁 + 历史图片宫格实况角标 + 流畅度优化。**

- **修复聊天点开实况图闪烁**：`PixelVideoHelper` 排除实况图播放器（`nc1` / `com.tencent.mm.player` / `cs3`），保留其 `TextureView` 无缝过渡，避免 `SurfaceView` 挖洞黑闪；普通视频与 HDR 视频继续走 `SurfaceView`（不发白）。
- **新增聊天「图片与视频」历史宫格实况角标**：适配 `MsgHistoryGalleryUI`（`o61.mb` + `yq5.f2` + `pq5.j0`），宫格缩略图叠加「实况」胶囊角标，复用自动隐藏不残留。
- **流畅度优化**：聊天窗口与历史宫格共享 1024 条 `msgId` 内存 LRU 缓存避免反复正则解析 XML；自动播放增加 220ms 过渡延迟并在滑走（`l()`）/ 回收（`recycle()`）时自动取消未触发任务。

---

## v2.15.0 (2026-12-30)

**实况照片点开自动播放一次（不循环）。**

- 新增 `LivePhotoAutoPlay`：支持朋友圈（`FlexibleLivePhotoView`）、好友/群聊（`aw5.m0`）及聊天记录画廊（`sq5.e2`），点开或左右滑动切换时自动播放一次并停止。

---

## v2.14.2 (2026-12-30)

**彻底修复 Pixel 普通 SDR 视频在微信聊天内播放发白。**

- 在 `ThumbPlayerViewContainer` 中默认切换至 `ThumbPlayerSurfaceView` 走系统 HWC 渲染，解决 Pixel 相机 `BT.709 Full Range` 视频走 `TextureView` 发白泛灰问题，HDR 视频继续保持正常原色彩高亮；清理多余运行日志。

---

## v2.14.0 – v2.14.1 (2026-12-30)

**朋友圈与好友/群聊缩略图直接显示「实况」角标。**

- 新增 `TimelineLiveBadge`：朋友圈时间线单图（`vo.e`）、多图逐张（`vo.g`）、多图批量（`vo.h`）直接显示微信自带实况角标；好友/群聊图片气泡（`ChattingImgMvvmView.setItemTag`）解析消息 XML（兼容子元素与属性格式），左上角叠加轻量级「实况」胶囊角标。

---

## v2.13.0 (2026-12-30)

**Pixel / Android 17 视频适配（针对微信 8.0.81）。**

- **修复 Pixel 相机视频在微信内播放发白**：忽略 ThumbPlayer 锐化参数并为 Surface 解码器请求 SDR 色彩转换，不影响微信自带 HDR 渲染。
- **修复 Android 17 发送视频失败（红色感叹号 / 卡 1%、99%）**：软编（HEVC）时微信创建的无消费 dummy Surface 会令 `eglSwapBuffers` 阻塞，导致 30 秒超时；现对该 dummy Surface 的 `swapBuffers` 直接放行。
- 实况的包装类 `b()` 校验（时长 / 比例 ratio error）继续放行。
- 新增 GitHub Actions：推送 `v*` 标签自动构建并发布 APK。
- 移除所有诊断日志，保持低风险。

---

## v2.12.1 (2026-12-30)

**修复微信 8.0.81 朋友圈实况发表失败（“未能发表，轻触以再次尝试”）。**

- 朋友圈草稿目录（`MultiPicFileHelper`）中的封面图 `pre_temp_sns_live_photo<md5>` 不带 `.jpg` 后缀，原 `ensureThumbFile` 漏扫导致缩略图未生成、CDN `field_thumbpath` 缺失。
- 改为按 JPEG 魔数（`FF D8`）扫描草稿目录并自动缩放到 ≤ 960px 输出纯 JPEG 缩略图，同时增加 `MediaMetadataRetriever` 抽首帧兜底，确保缩略图必然生成且体积合规。

---

## v2.12.0 (2026-12-30)

**适配微信 8.0.81（v3240）、修复启动卡死 ANR、全面优化相册打开速度。**

- **修复 8.0.81 启动死锁 ANR**：移除主动重调 `MMKV.initialize(ctx)`，等待微信完成初始化后再以多进程模式打开；移除对 `MMKV.mmkvWithID` 全部重载的高频 Hook。
- **修复 8.0.81 聊天查看门控与误 Hook**：`DexProbe` 泛化 `com.tencent.mm.storage.*` 并关联 `RepairerConfigC2CLiveImagePreview` 所在 dex，精准定位 `aw5.i`，消除误 Hook `lo5.f.a()V`（`AnimOutAction`）；反射快路径 + 单趟 `probeAll` 将冷启动探测从 ~2 秒降到毫秒级。
- **解决打开相册加载慢**：新增 `LivePhotoMedia`（内存 LRU 缓存、跳过 PNG/GIF/WebP、头部 XMP 偏移直查、普通 JPEG `FF D9` 尾标秒排、修复 HEIC 误判、批量并发扫描与 64KB 流式提取/导出）。
- 补齐 `RepairerConfig_SnsLivePhotoPreDownload`，`getCoreMetaData()` 返回合法元数据 JSON，精简日志且不在微信目录落盘缓存。

---

## v2.11.1 (2026-09-13)

**修正 `b(msg)` 语义反转 + `q1.B` 静态开关直置 + `iu.l1` 责任判定日志。**

### 根因
- `lo5.f/mq5.f.b(msg)` 返回 `true` = 已过期不可播，v2.11.0 误读为"不可播"反向放行（`false->true`），把未过期消息也改了一遍（无害但刷屏且逻辑错）。v2.11.1 改为仅 `true->false`（过期误判纠正），正常 `false` 不动。
- `q1.B` 静态总开关：画廊构造时 `B = gate.a()` 赋值一次，若构造时序早于 hook 即恒 false；模块启动时直接置 `true`，不等构造赋值。
- `iu.l1.b(xml)` trace：K() 最后一步验消息 XML 附件；若门控全通仍无按钮，日志打出 `iu.l1.b(xml)->false` 即消息体本身无实况数据（历史消息落库时即缺失，需对方重发新消息验证）。

### 验证
- 3141 无线机：`b(msgId) true->false` + `iu.l1.b(xml)->false` 链完整，门控侧闭环；按钮是否出现取决于消息体（新消息验证中）。

---

## v2.11.0 (2026-09-13)

**修复 3141 聊天查看无实况按钮（Pixel + 8077/3141，收发消息都不显示按钮，但发送/相册/朋友圈正常）。**

### 根因
- 3141 真查看门控是 `lo5.f`（`a()` 总开关 + `b(msg)` 单条消息伴生文件检查），此前的 `nm5.f` 只是对话框回调类（`a()` 只读个 boolean 字段），hook 它完全无效；`preview c()` 在 3141 返回 `String`（3180 返回 `Object`），旧过滤卡死返回类型也漏挂。两处全空 = 聊天查看全灭。
- `b(msg)` 逻辑：HashMap 缓存 → 伴生文件存在性检查（中/高清资源缺失即判不可播）。调用方 `q1.K()`（画廊按钮判定）：`!B → false`；`b(msg)==true → false`；最后验消息 XML 附件（`iu.l1.b()`）。
- 3180 同构门控为 `mq5.f`（类名漂移，结构稳定）。

### 修复
1. **`DexProbe.findViewGate`**：按「`a()Z` + `b(e9)Z` 同类」结构探测门控（3141=`lo5.f` / 3180=`mq5.f`），不再依赖类名；`nm5.f` 误伤 hook 已删。
2. **`a() -> true`；`b(msg)` 仅在原返回 false 时放行 true**（伴生文件缺失兜底，不过度放行过期清理）。
3. **`preview c()` 不再卡返回类型**，3141/3180 通吃。

### 验证
- JVM 单测 9/9（含新增 view-gate 3180/3160 `mq5.f` 断言）。
- 3141 有线机冷启动：`preview gate: lo5.f.a() -> true` + `lo5.f.b(msg) miss->true` 双挂，`isLivePhoto 78→41`、chat remux 秒发如常。

---

## v2.10.1 (2026-09-13)

**修复 3141 预览根因 hook 漏挂 + 堆栈可读。**

1. **预览 `c()` 查找不再卡返回类型**：3141 的 `c()` 返回 `Integer` 而非 `Object`，旧过滤 `returnType == Any` 在 3141 上 `c() not found` 漏挂（靠 `nm5.f.a()->true` 兜底顶着）。改为无参名 `c` 即唯一，3141/3180 通吃。
2. **R8 保留行号**：`proguard-rules.pro` 加 `-keepattributes SourceFile,LineNumberTable`，排错堆栈不再是 `r8-map-id` 天书。

---

## v2.10.0 (2026-09-13)

**适配微信 8.0.78 build 3180 + 兼容 8.0.77 split 包（3141）。**

### 核心突破与修复
1. **共享设备断言 `ss.v.c() -> true`（3180 朋友圈发表/相机导出卡死根因）**：
   - 3180 新增 `ss.v.c()`（即 `return wp.b.e`）作为统一设备断言，`mq5.f.a()` / `bk4.e`（朋友圈发表门控）/ `jw3` / `og3` 等 4+ 处由直读 `wp.b.e` 改为调 `ss.v.c()`
   - 旧模块只保 `e` 不保中转 → 3180 上朋友圈无法发送实况、微信相机拍视频卡在"正在导出"
   - 修法：hook 一处 `ss.v.c()` 全通；旧版无此方法自动跳过（`runCatching`），无回退风险
2. **8.0.77 split 包（3141）零改动兼容**：
   - 该包 remux worker 为 `tv4.b0.dj/cj → hg0.e`、包装类为 `vq.b`（均不在旧名单），但 `DexProbe` 结构探测直接命中，无需改代码
   - 流式探测验证通过（不落盘解压），`nm5.f.a()` 门控名单内、`preview c()` 存在、`ss.v` 不存在自动跳过
3. **3180 真机验证（8.0.78/3180）**：
   - 冷启动 13 组钩子全注册（`wp.b` / `LivePhotoCore` / 预览 `c()->1` + `mq5.f.a()->true` + `ss.v.c()->true` / remux `ox4.b0.dj/cj` 双直通 / parcelable 脱敏 / MMKV 收敛 `all config writes verified ✓`）
   - 实抓一条朋友圈实况走直通：`getVideoMetaData → 632867B` → `sns remux copy ok` → 封面补全

---

## v2.9.0 (2026-09-04)

**多版本自适应升级为结构探测 + 适配微信 8.0.78 + 修复无补丁环境查看门控。**

### 核心突破与修复
1. **方法签名结构探测 (`DexProbe`)**：
   - 微信每次升级混淆类名全部改变，此前「类名候选名单」式自适应在 8.0.78 上再次失效
   - 内置轻量 dex 方法表解析器（只读 string/type/proto/method 四张表），按结构特征定位：
     - remux worker = 同类同时声明「三 String 挂起方法」+「RecordConfigProvider 挂起方法」（8.0.77 `yt4.b0` / Play `np4.b0` / 8.0.78 `ox4.b0`）
     - remux 结果类 = worker 同 dex 内 `(ZI)` 构造器类（`re0.e` / `ad0.e` / `nf0.e`）
     - 实况包装类 = 持有 `LivePhotoCore` 类型字段的类（类名名单仍作快路径）
   - JVM 单测用 8.0.77 / Play 8.0.72 / 8.0.78 三个真实 APK 做回归
2. **适配微信 8.0.78（原生无补丁环境）**：
   - 查看门控更换为 `mq5.f.a()` = `sj(RepairerConfigC2CLiveImagePreview, true) == 1 && wp.b.e`
   - 该 config 默认值带**设备指纹白名单**（非白名单机型写 MMKV 恒被默认值 0 覆盖）→ 此前「发送正常但点开照片没有实况按钮」
   - 修复：hook 稳定未混淆类 `RepairerConfigC2CLiveImagePreview.c() -> 1`（根因）+ 门控 `mq5.f.a() / nm5.f.a() -> true`（兜底）
3. **三版真机验证**：
   - Pixel 9 Pro XL（Android 17，8.0.78 无补丁）：全部钩子注册，查看实况按钮恢复
   - Redmi（Android 16，Play 8.0.72）：`dex-probe remux: np4.b0.mh/vh -> ad0.e`，无回退
   - 8.0.77 有补丁环境照常工作

---

## v2.8.0 (2026-09-02)

**适配 Google Play 版微信 8.0.72，多版本混淆类名自适应。**

### 核心突破与修复
1. **多版本包装类自适应 (`findLivePhotoWrapper`)**：
   - Play 版 8.0.72 的实况包装类为 `fq.b`（国内 8.0.77 为 `wp.b`），硬编码类名导致 Play 版模块完全不生效
   - 按「字段 `b` 类型 == `com.motion.core.LivePhotoCore`」特征自动在候选类（`wp.b` / `qp.b` / `fq.b`）中定位包装类，不再依赖固定类名
2. **Remux 直通多版本适配 (`np4.b0`)**：
   - Play 版聊天/朋友圈转码入口为 `np4.b0.mh` / `np4.b0.vh`（国内 8.0.77 为 `yt4.b0.Vi` / `Ui`），结果类为 `ad0.e(ZI)`（国内为 `re0.e`）
   - 此前 Play 版上 remux 旁路注册失败（`ClassNotFoundException: yt4.b0`），发送实况会复发软编卡死；现按候选类自动挂载，Play 版全链路与国内版行为一致
3. **Play 版验证**：
   - Play 8.0.72(3085) 全部 9 组钩子注册成功，`fq.b` 强制成功、核心实例注入、remux 直通均正常工作

---

## v2.7.0 (2026-08-29)

**支持朋友圈实况转码直通与 Android 17 跨进程 Intent 脱敏。**

### 核心突破与修复
1. **朋友圈实况转码直通 (`yt4/b0.Ui`)**：
   - 逆向发现朋友圈实况发表使用的是 `SnsPublishLivePhotoRemuxChain`（走 `yt4.b0.Ui` 接口）
   - 新增针对 `Ui` 的直通复制与封面补全，解决朋友圈发表卡死几分钟超时的问题
2. **封面缩略图自动生成补全 (`ensureThumbFile`)**：
   - 上传管理器（UploadManager）严格校验 `remuxThumbPath` 缩略图文件是否存在
   - 新增从源图提取 JPEG 或同目录同名补全封面逻辑，保证上传校验 100% 通过
3. **Android 17 跨进程 Intent 脱敏 (`BadParcelableException`)**：
   - Android 17 的 `system_server` 对 `startActivity` 传递的私有 Parcelable 做深层解包校验
   - 拦截包含 `SnsPublishLivePhotoItem` 的 Extra 自动封装为标准 `byte[]`，接收端无损还原，避免系统层拦截丢弃跳转

---

## v2.6.0 (2026-08-27)

**打通发送全链路与聊天实况查看，彻底解决发送卡死、超时降级与查看黑屏问题。**

### 核心突破与修复
1. **转码（Remux）直通**：
   - 逆向发现发送时微信后台协程会对视频执行 Remux 压缩，Pixel 等非白名单机型因缺乏硬件编码支持而走入软编死循环或挂起数分钟超时
   - 直通 `yt4.b0.Vi`，瞬间将提取的原始标准 MP4 交付给 VFS 会话目录，发送由“数分钟卡死”缩短为“4 毫秒秒发”
2. **视频宽高比校验（Ratio Error）放行**：
   - 逆向定位到微信底层会比对图片宽高比与视频宽高比（`Math.abs(coverRatio - videoRatio) > 0.1` 则报错丢弃）
   - Pixel 相机拍摄的原图为 4:3，内嵌视频默认 16:9，导致必中 ratio error 校验失败
   - 在 `wp/b.b()` 出口处执行状态放行，无视宽高比差异强行通过
3. **补全视频尺寸信息**：
   - 从视频的 `tkhd` atom 精准提取宽度与高度填入 `videoWidth`/`videoHeight`，满足新版补丁的严格结构校验
4. **聊天查看门控强制接管**：
   - 补丁版替换了 `nm5.f` 门控类，强制 `nm5.f.a() -> true`，彻底恢复聊天界面实况按钮与播放能力
5. **补全 9 项实况专属 Repairer 本地配置**：
   - 写入 HEVC 硬件编码通道、相册自动开启、朋友圈保存/发表/预下载等全部配置项
6. **代码深度清理**：
   - 剔除无用冗余逻辑与多余日志打印，启动初始化耗时降至 0.04 秒

---

## v2.5.0 (2026-08-27)

**修复微信下发 Tinker 热补丁后模块失效的问题。**

逆向发现：Tinker 补丁延迟挂载，在 `onPackageReady` 时用 `param.classLoader` 解析到的
类是原版；而补丁安装后微信运行时实际使用的是**补丁版类**（含 MMKV 本身也被补丁替换）。
此前所有 hook 都挂在原版类上，热补丁一到全部失效。

### 修复
- **hook 注册时机重构**：全部 hook 移至 `Instrumentation.callApplicationOnCreate`
  之后注册，用最终 classloader（`app.classLoader`）解析类——补丁版 wp.b、
  LivePhotoCore、MMKV 全部正确接管
- **MMKV 兜底初始化**：补丁版 MMKV 会报 "You should Call MMKV.initialize() first"，
  写入前先调幂等的 `MMKV.initialize(context)`，并加重入保护防止与 initialize 钩子互相递归（StackOverflowError）
- **MMKV 实例缓存**：hook 所有 `mmkvWithID` 重载，截获微信已打开的实例优先复用
- **配置写入收敛加固**：0/8/20s 定时重试 + Activity.onResume 兜底 + 5 秒最小间隔防刷

### 清理
- 移除无用的 hostLoader 字段；更新文件头注释为当前架构描述
# Changelog

## v2.0.0 (2026-08-26)

**质变版本：从"只能查看"到"全功能"。不再依赖腾讯下发补丁。**

逆向新结论（修正 v1 的错误假设）：
- 所有官方 APK / Tinker 补丁中的 `LivePhotoCore` 均为桩类（`initCore→-1000`、`isLivePhoto→空表`）
- 判定语义为 `e = (initCore() == 0)`，桩类永远失败——纯 APK 在任何机型上都没有完整实况能力
- 厂商白名单只是"允许初始化"的资格，不提供实现；能用的设备必然运行着真核心

新增：
- **模拟真核心**：hook 桩类全部方法并提供可工作实现
  - `initCore → 0`、`isSupport → true`
  - `isLivePhoto`：MediaStore 路径解析 + 文件尾部 MP4 特征扫描，真实识别动态照片（兼容 Google/Xiaomi 内嵌格式）
  - `getVideoMetaData`：提取内嵌 MP4 到指定路径，返回 `{errorCode, videoPath, videoSize, videoDuration}`（mvhd v0/v1 时长解析）
  - `exportLivePhoto`：按 MMLivePhotoExportData JSON 合成动态 JPEG + 封面
- **配置写入持久收敛**：写后读回校验；Instrumentation.callApplicationOnCreate 入口 + 定时/周期/Activity.onResume 多重兜底重试，抵御 Tinker 补丁导致的 MMKV 时序漂移
- **补丁自退位**：检测到已安装补丁时自动放行原生实现

验证：
- 相册 LIVE 角标识别、聊天发送、朋友圈发表、接收查看（聊天+朋友圈）、保存到相册全链路通过
- 实测识别率：66 张照片中正确识别 39 张动态照片，视频时长解析 0.9~3.0s 全部准确

## v1.0.0 (2026-08-24)

- 两阶段自动切换策略：解锁实况 UI + 等待官方 Tinker 补丁落地后固化 G6 云控
- Repairer / WxExptAppKeyMmkv 本地配置写入
- wp.b.<clinit> hook 强制 e=true（保留原生上报行为）
- 局限：只能接收/查看实况，无法识别与发送（v1 误判"等待补丁"可行——后续证实所有已观测补丁均为桩类）
