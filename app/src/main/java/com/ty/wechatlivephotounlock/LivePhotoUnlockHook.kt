package com.ty.wechatlivephotounlock

import android.app.Application
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Process
import android.provider.MediaStore
import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * 微信实况照片解锁（libxposed 102，纯 Kotlin）。
 *
 * v2.12.0（8.0.81 适配 + 相册性能优化）：
 *   1. 修复 8.0.81 启动卡死/ANR：不再主动调用 MMKV.initialize(ctx)（避免覆盖微信 MMKV 2.x 的
 *      nativeWriteLogFunc 回调导致后台线程持锁崩溃并死锁主线程），改为等待微信初始化就绪后直接
 *      以多进程模式打开；同时移除对全部 MMKV.mmkvWithID 重载的高频热路径 hook。
 *   2. 修复 8.0.81 查看门控失效与误 hook：storage 消息类从 e9 变为 i9，原版探测失败后误将
 *      lo5.f.a()V（AnimOutAction）当成门控 hook；新版按完整签名 (a()Z + b(storage.*)Z) 严格校验，
 *      精准命中 aw5.i。
 *   3. 加速冷启动与相册加载：优先反射校验快路径（8.0.81 冷启动免扫 180MB dex），兜底单趟 DexProbe；
 *      相册识别引入 XMP 头部快检 + 偏移定向校验 + 普通 JPEG 尾标(FF D9)秒排 + 内存 LRU 缓存 +
 *      批量并发扫描；视频提取/缩略图/导出全链路流式拷贝，支持 100MB+ 超大实况图。
 *   4. 不在微信数据目录写入额外缓存文件，精简日志输出。
 */
class LivePhotoUnlockHook : XposedModule() {

    /** 已解析的实况包装类（多版本自适应匹配结果） */
    private var wrapperClass: Class<*>? = null

    /** 已解析的 remux 结果类名（避免发送时重复扫描 APK） */
    @Volatile
    private var remuxResultClassName: String? = null

    /** 真补丁已安装时置 true：所有核心方法 hook 自动放行原生实现（模块退位） */
    @Volatile
    private var nativePatchMode = false

    /** 批量相册检测专用守护线程池（仅在批量较大时启用） */
    private val scanExecutor by lazy {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        Executors.newFixedThreadPool(threads) { r ->
            Thread(r, "lp-scan").apply { isDaemon = true }
        }
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (MediaProviderLivePhoto.isMediaProviderPackage(param.packageName)) {
            registerMediaProviderHooks(param)
            return
        }
        if (param.packageName != PKG_WECHAT) return
        if (!isMainProcess()) return

        // ===== 1. 等 Application 创建完成（Tinker 补丁已挂载）后，用最终 classloader 注册全部 hook =====
        try {
            val ins = Class.forName("android.app.Instrumentation", false, param.classLoader)
            val m = ins.getDeclaredMethod("callApplicationOnCreate", Application::class.java)
            hook(m)
                .setPriority(PRIORITY_HIGHEST)
                .intercept { chain ->
                    val result = chain.proceed()
                    val app = chain.getArgs()[0] as? Application
                    if (app != null) {
                        try {
                            sAppContext = app.baseContext ?: app.applicationContext
                            registerAllHooks(app.classLoader)
                            scheduleConfigWrites()
                        } catch (t: Throwable) {
                            log(Log.ERROR, TAG, "appOnCreate failed", t)
                        }
                    }
                    result
                }
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "Instrumentation hook setup failed", t)
        }

        // ===== 2. Activity onResume 兜底重试（配置写完后即短路零开销） =====
        try {
            val ins = Class.forName("android.app.Instrumentation", false, param.classLoader)
            val m = ins.getDeclaredMethod("callActivityOnResume", android.app.Activity::class.java)
            hook(m)
                .intercept { chain ->
                    val result = chain.proceed()
                    if (!allWritesDone()) {
                        try { attemptConfigWrites() } catch (_: Throwable) {}
                    }
                    result
                }
        } catch (_: Throwable) {}
    }

    /**
     * MediaProvider 分支：只 hook 查询入口，实际改写由 [MediaProviderLivePhoto] 完成。
     * 微信分支保持原样，LSPosed 作用域只勾 MediaProvider 时不会进入这里以外的路径。
     */
    private fun registerMediaProviderHooks(param: PackageReadyParam) {
        try {
            val cls = Class.forName("com.android.providers.media.MediaProvider", false, param.classLoader)
            val methods = cls.declaredMethods.filter { m ->
                m.name == "query" && m.parameterTypes.size >= 2 &&
                    m.parameterTypes[0] == Uri::class.java &&
                    m.parameterTypes[1].isArray &&
                    m.parameterTypes[1].componentType == String::class.java
            }
            var hooked = 0
            for (m in methods) {
                try {
                    m.isAccessible = true
                    hook(m).setPriority(PRIORITY_HIGHEST).intercept { chain ->
                        MediaProviderLivePhoto.handleQuery(chain)
                    }
                    hooked++
                } catch (t: Throwable) {
                    log(Log.WARN, TAG, "MediaProvider query hook failed: ${m.name}", t)
                }
            }
            log(Log.INFO, TAG, "MediaProvider hooks registered: $hooked/${methods.size}")
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "MediaProvider hook setup failed", t)
        }
    }

    // ==================== 多版本结构校验（快路径优先 → 单趟 DexProbe 兜底） ====================

    private data class ResolvedRemux(
        val workerClass: Class<*>,
        val chatMethod: Method,
        val snsMethod: Method,
        val resultName: String
    )

    private data class ResolvedGate(
        val gateClass: Class<*>,
        val aMethod: Method,
        val bMethod: Method
    )

    /** 找到 LivePhotoCore 类型的字段（类型匹配，不依赖字段名） */
    private fun findCoreField(wrapper: Class<*>): java.lang.reflect.Field? {
        return runCatching { wrapper.getDeclaredField("b") }.getOrNull()?.takeIf { it.type.name == CLS_CORE }
            ?: wrapper.declaredFields.firstOrNull { it.type.name == CLS_CORE }
    }

    /** 严格校验查看门控：必须同时声明无参 a()Z 与单参 b(com.tencent.mm.storage.*)Z */
    private fun matchViewGate(cls: Class<*>): ResolvedGate? {
        val a = cls.declaredMethods.firstOrNull {
            it.name == "a" && it.parameterTypes.isEmpty() && it.returnType == Boolean::class.javaPrimitiveType
        } ?: return null
        val b = cls.declaredMethods.firstOrNull {
            it.name == "b" && it.parameterTypes.size == 1 &&
                it.parameterTypes[0].name.startsWith(PKG_STORAGE_PREFIX) &&
                it.returnType == Boolean::class.javaPrimitiveType
        } ?: return null
        return ResolvedGate(cls, a, b)
    }

    /** 严格校验 remux worker：同类同时具备聊天 (String,String,String,..,Continuation)->Object 与 SNS (RecordConfigProvider,Continuation)->Object */
    private fun matchRemuxWorker(cls: Class<*>, resultHint: String, loader: ClassLoader): ResolvedRemux? {
        var chat: Method? = null
        var sns: Method? = null
        for (m in cls.declaredMethods) {
            if (m.returnType != Any::class.java) continue
            val p = m.parameterTypes
            if (p.size >= 4 &&
                p[0] == String::class.java && p[1] == String::class.java && p[2] == String::class.java &&
                p.last().name == CLS_CONT
            ) {
                chat = m
            } else if (p.size == 2 && p[0].name == CLS_PROVIDER && p[1].name == CLS_CONT) {
                sns = m
            }
        }
        if (chat == null || sns == null) return null
        val validResult = resultHint.takeIf { hasZiConstructor(it, loader) } ?: ""
        return ResolvedRemux(cls, chat, sns, validResult)
    }

    private fun hasZiConstructor(className: String, loader: ClassLoader): Boolean {
        if (className.isEmpty()) return false
        return try {
            Class.forName(className, false, loader).getDeclaredConstructor(
                Boolean::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun resolveTargets(loader: ClassLoader): Triple<Class<*>?, ResolvedGate?, ResolvedRemux?> {
        // 1. 反射快路径（结构校验，不会误中改名后的无关类）
        var wrapper: Class<*>? = null
        for (name in WRAPPER_CANDIDATES) {
            val cls = runCatching { Class.forName(name, false, loader) }.getOrNull() ?: continue
            if (findCoreField(cls) != null) { wrapper = cls; break }
        }

        var gate: ResolvedGate? = null
        for (name in VIEW_GATE_CANDIDATES) {
            val cls = runCatching { Class.forName(name, false, loader) }.getOrNull() ?: continue
            val matched = matchViewGate(cls)
            if (matched != null) { gate = matched; break }
        }

        var remux: ResolvedRemux? = null
        for ((workerName, resultName) in REMUX_CANDIDATES) {
            val cls = runCatching { Class.forName(workerName, false, loader) }.getOrNull() ?: continue
            val matched = matchRemuxWorker(cls, resultName, loader)
            if (matched != null && matched.resultName.isNotEmpty()) { remux = matched; break }
        }

        // 2. 任一未命中时，单趟扫描 APK 补全（微信升级漂移自适应）
        if (wrapper == null || gate == null || remux == null) {
            val probed = runCatching {
                DexProbe.probeAll(
                    appApkPath(),
                    needWrapper = wrapper == null,
                    needViewGate = gate == null,
                    needRemux = remux == null
                )
            }.getOrNull()

            if (wrapper == null && probed?.wrapper != null) {
                val cls = runCatching { Class.forName(probed.wrapper, false, loader) }.getOrNull()
                if (cls != null && findCoreField(cls) != null) wrapper = cls
            }
            if (gate == null && probed?.viewGate != null) {
                val cls = runCatching { Class.forName(probed.viewGate, false, loader) }.getOrNull()
                if (cls != null) gate = matchViewGate(cls)
            }
            if (remux == null && probed?.remux != null) {
                val cls = runCatching { Class.forName(probed.remux.worker, false, loader) }.getOrNull()
                if (cls != null) remux = matchRemuxWorker(cls, probed.remux.result, loader)
            }
        }
        return Triple(wrapper, gate, remux)
    }

    /** 在补丁已加载的最终 classloader 上注册所有 hook */
    private fun registerAllHooks(loader: ClassLoader) {
        val (wpb, resolvedGate, resolvedRemux) = resolveTargets(loader)

        // ----- 1. 实况包装类 <clinit> 后：e=true + 创建核心实例 b -----
        if (wpb != null) {
            wrapperClass = wpb
            try {
                hookClassInitializer(wpb)
                    .setPriority(PRIORITY_HIGHEST)
                    .intercept { chain ->
                        val result = chain.proceed()
                        if (!nativePatchMode) {
                            setStaticBool(wpb, true)
                            installCoreInstance(wpb, loader)
                        }
                        result
                    }
            } catch (t: Throwable) {
                log(Log.ERROR, TAG, "wrapper clinit hook failed on ${wpb.name}", t)
            }
        } else {
            log(Log.ERROR, TAG, "wrapper class not found")
        }

        // ----- 2. LivePhotoCore 桩方法接管 -----
        try {
            val core = Class.forName(CLS_CORE, false, loader)

            hook(core.getDeclaredMethod("initCore", Context::class.java))
                .setPriority(PRIORITY_HIGHEST)
                .intercept { chain -> if (nativePatchMode) chain.proceed() else 0 }

            hook(core.getDeclaredMethod("isSupport"))
                .setPriority(PRIORITY_HIGHEST)
                .intercept { chain -> if (nativePatchMode) chain.proceed() else true }

            hook(core.getDeclaredMethod("getCoreMetaData"))
                .setPriority(PRIORITY_HIGHEST)
                .intercept { chain -> if (nativePatchMode) chain.proceed() else CORE_META_JSON }

            hook(core.getDeclaredMethod("getVideoMetaData", Long::class.javaPrimitiveType, String::class.java))
                .setPriority(PRIORITY_HIGHEST)
                .intercept { chain ->
                    if (nativePatchMode) chain.proceed() else {
                        val mediaId = (chain.getArgs()[0] as? Number)?.toLong() ?: -1L
                        val savePath = chain.getArgs()[1] as? String ?: ""
                        tryExtractVideo(mediaId, savePath) ?: ""
                    }
                }

            hook(core.getDeclaredMethod("isLivePhoto", List::class.java))
                .setPriority(PRIORITY_HIGHEST)
                .intercept { chain ->
                    if (nativePatchMode) chain.proceed() else {
                        @Suppress("UNCHECKED_CAST")
                        val ids = (chain.getArgs()[0] as? List<Long>) ?: emptyList()
                        detectLivePhotos(ids)
                    }
                }

            hook(core.getDeclaredMethod("exportLivePhoto", String::class.java))
                .setPriority(PRIORITY_HIGHEST)
                .intercept { chain ->
                    if (nativePatchMode) chain.proceed() else {
                        val json = chain.getArgs()[0] as? String ?: ""
                        if (tryExportLivePhoto(json)) 0 else chain.proceed()
                    }
                }
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "core hook setup failed", t)
        }

        // ----- 3. 包装类 b() 校验放行（放行 ratio error / 时长限制等校验） -----
        if (wpb != null) {
            runCatching {
                val bMethod = wpb.getDeclaredMethod(
                    "b", Long::class.javaPrimitiveType, String::class.java,
                    String::class.java, Long::class.javaPrimitiveType
                )
                hook(bMethod)
                    .setPriority(PRIORITY_HIGHEST)
                    .intercept { chain ->
                        val result = chain.proceed()
                        if (result != null) {
                            runCatching {
                                val t0 = result.javaClass.getDeclaredField("a").apply { isAccessible = true }.get(result)
                                if (t0 != null) {
                                    val t0Cls = t0.javaClass
                                    val successField = t0Cls.getDeclaredField("a").apply { isAccessible = true }
                                    if (!successField.getBoolean(t0)) {
                                        successField.setBoolean(t0, true)
                                        t0Cls.getDeclaredField("b").apply { isAccessible = true }.setInt(t0, 0)
                                    }
                                }
                            }
                        }
                        result
                    }
            }
        }

        // ----- 4. 聊天实况查看与发送门控（RepairerConfig 默认值 + gate.a()Z + gate.b(msg)Z） -----
        for (cfgName in arrayOf(
            CLS_PREVIEW_CFG,
            CLS_SEND_CFG,
            CLS_ALBUM_AUTO_CFG
        )) {
            runCatching {
                val cfg = Class.forName(cfgName, false, loader)
                val c = cfg.declaredMethods.firstOrNull { it.name == "c" && it.parameterTypes.isEmpty() }
                if (c != null) {
                    hook(c).setPriority(PRIORITY_HIGHEST).intercept { _ -> 1 }
                }
            }
        }

        if (resolvedGate != null) {
            runCatching {
                hook(resolvedGate.aMethod).setPriority(PRIORITY_HIGHEST).intercept { _ -> true }
            }.onFailure { log(Log.ERROR, TAG, "preview gate a() hook failed", it) }

            runCatching {
                hook(resolvedGate.bMethod).setPriority(PRIORITY_HIGHEST).intercept { chain ->
                    val orig = (chain.proceed() as? Boolean) ?: false
                    if (orig) false else orig
                }
            }.onFailure { log(Log.ERROR, TAG, "preview gate b(msg) hook failed", it) }
        } else {
            log(Log.WARN, TAG, "view gate not found")
        }

        // 兼容 8.0.78 等旧版的静态画廊开关 q1.B 与 ss.v.c()Z（8.0.81 不存在则静默跳过）
        runCatching {
            val q1 = Class.forName("com.tencent.mm.ui.chatting.gallery.q1", false, loader)
            val f = q1.declaredFields.firstOrNull {
                Modifier.isStatic(it.modifiers) && it.type == Boolean::class.javaPrimitiveType
            }
            if (f != null) {
                f.isAccessible = true
                f.setBoolean(null, true)
            }
        }
        runCatching {
            val v = Class.forName("ss.v", false, loader)
            val c = v.getDeclaredMethod("c")
            if (c.returnType == Boolean::class.javaPrimitiveType) {
                hook(c).setPriority(PRIORITY_HIGHEST).intercept { _ -> true }
            }
        }

        // ----- 5. 直通 Remux 转码（聊天 + 朋友圈） -----
        if (resolvedRemux != null) {
            remuxResultClassName = resolvedRemux.resultName.ifEmpty { null }
            runCatching {
                hook(resolvedRemux.chatMethod)
                    .setPriority(PRIORITY_HIGHEST)
                    .intercept { chain ->
                        val args = chain.getArgs()
                        val srcPath = args[0] as? String ?: ""
                        val dstPath = args[1] as? String ?: ""
                        val thumbPath = args.getOrNull(2) as? String ?: ""
                        val copyOk = copyVideoFile(srcPath, dstPath)
                        ensureThumbFile(srcPath, dstPath, thumbPath)
                        val thumbLen = if (thumbPath.isNotEmpty()) File(thumbPath).length() else -1L
                        log(Log.INFO, TAG, "chat remux: copyOk=$copyOk srcLen=${File(srcPath).length()} dstLen=${File(dstPath).length()} thumbLen=$thumbLen")
                        newRemuxResult(loader, copyOk) ?: chain.proceed()
                    }
            }.onFailure { log(Log.ERROR, TAG, "chat remux hook failed", it) }

            runCatching {
                hook(resolvedRemux.snsMethod)
                    .setPriority(PRIORITY_HIGHEST)
                    .intercept { chain ->
                        val provider = chain.getArgs()[0]
                        var srcPath = ""
                        var dstPath = ""
                        var thumbPath = ""
                        if (provider != null) {
                            runCatching {
                                val pCls = provider.javaClass
                                srcPath = readStringField(pCls, provider, "A")
                                dstPath = readStringField(pCls, provider, "B")
                                thumbPath = readStringField(pCls, provider, "C")
                            }
                        }
                        val copyOk = copyVideoFile(srcPath, dstPath)
                        ensureThumbFile(srcPath, dstPath, thumbPath)
                        val thumbLen = if (thumbPath.isNotEmpty()) File(thumbPath).length() else -1L
                        log(Log.INFO, TAG, "sns remux: copyOk=$copyOk srcLen=${File(srcPath).length()} dstLen=${File(dstPath).length()} thumbLen=$thumbLen")
                        newRemuxResult(loader, copyOk) ?: chain.proceed()
                    }
            }.onFailure { log(Log.ERROR, TAG, "sns remux hook failed", it) }
        } else {
            log(Log.WARN, TAG, "remux worker not found")
        }

        // ----- 6. Android 17 跨进程 Parcelable 脱敏传递（防止 system_server BadParcelableException） -----
        runCatching {
            val intentCls = android.content.Intent::class.java
            val putParcList = intentCls.getMethod(
                "putParcelableArrayListExtra", String::class.java, java.util.ArrayList::class.java
            )
            hook(putParcList)
                .setPriority(PRIORITY_HIGHEST)
                .intercept { chain ->
                    val key = chain.getArgs()[0] as? String ?: ""
                    val list = chain.getArgs()[1] as? java.util.ArrayList<*>
                    val intent = chain.getThisObject() as? android.content.Intent
                    if (intent != null && list != null && list.isNotEmpty() &&
                        list[0]?.javaClass?.name?.contains("SnsPublishLivePhotoItem") == true
                    ) {
                        try {
                            val parcel = android.os.Parcel.obtain()
                            parcel.writeList(list)
                            val bytes = parcel.marshall()
                            parcel.recycle()
                            intent.putExtra(PARCEL_BLOB_PREFIX + key, bytes)
                            return@intercept intent
                        } catch (_: Throwable) {}
                    }
                    chain.proceed()
                }

            val getParcList = intentCls.getMethod("getParcelableArrayListExtra", String::class.java)
            hook(getParcList)
                .setPriority(PRIORITY_HIGHEST)
                .intercept { chain ->
                    val key = chain.getArgs()[0] as? String ?: ""
                    val intent = chain.getThisObject() as? android.content.Intent
                    val blobKey = PARCEL_BLOB_PREFIX + key
                    if (intent != null && intent.hasExtra(blobKey)) {
                        val bytes = intent.getByteArrayExtra(blobKey)
                        if (bytes != null && bytes.isNotEmpty()) {
                            try {
                                val parcel = android.os.Parcel.obtain()
                                parcel.unmarshall(bytes, 0, bytes.size)
                                parcel.setDataPosition(0)
                                val list = java.util.ArrayList<Any?>()
                                parcel.readList(list, loader)
                                parcel.recycle()
                                return@intercept list
                            } catch (_: Throwable) {}
                        }
                    }
                    chain.proceed()
                }
        }

        // ----- 7. 仅在配置尚未完成时监听 MMKV.initialize（不 hook 高频 mmkvWithID，也不主动重调 initialize） -----
        runCatching {
            val mmkvCls = Class.forName(MMKV_CLASS, false, loader)
            for (m in mmkvCls.declaredMethods) {
                if (m.name == "initialize" && Modifier.isStatic(m.modifiers) &&
                    m.parameterTypes.firstOrNull() == Context::class.java
                ) {
                    hook(m).setPriority(PRIORITY_HIGHEST).intercept { chain ->
                        val r = chain.proceed()
                        if (!allWritesDone()) {
                            try { attemptConfigWrites() } catch (_: Throwable) {}
                        }
                        r
                    }
                }
            }
        }

        // ----- 8. 新版聊天相册（LocalMediaPickerUI）实况模式兜底放行 -----
        val pickerLiveHooked = runCatching {
            val pickerCls = Class.forName(CLS_LOCAL_MEDIA_PICKER_UI, false, loader)
            val onCreate = pickerCls.getDeclaredMethod("onCreate", android.os.Bundle::class.java)
            hook(onCreate)
                .setPriority(PRIORITY_HIGHEST)
                .intercept { chain ->
                    runCatching {
                        val act = chain.getThisObject() as? android.app.Activity
                        val intent = act?.intent
                        if (intent != null) {
                            val provider = intent.getStringExtra(EXTRA_PICKER_PROVIDER)
                            if (provider == CLS_CHATTING_PICKER_PROVIDER) {
                                val curMode = intent.getStringExtra(EXTRA_PICKER_LIVE_MODE)
                                if (curMode != "ENABLED_AUTO") {
                                    intent.putExtra(EXTRA_PICKER_LIVE_MODE, "ENABLED_AUTO")
                                }
                            }
                        }
                    }
                    chain.proceed()
                }
            true
        }.getOrDefault(false)

        // ----- 9. Pixel 视频兼容 + 缩略图实况角标 + 实况图单次自动播放 -----
        val pixelStatus = runCatching { PixelVideoHelper.registerHooks(this, loader) }
            .getOrElse { "pixelErr=${it.javaClass.simpleName}" }

        val badgeStatus = runCatching { TimelineLiveBadge.registerHooks(this, loader) }
            .getOrElse { "timelineBadge=err" }
        val autoPlayStatus = runCatching { LivePhotoAutoPlay.registerHooks(this, loader) }
            .getOrElse { "autoPlay=err" }

        log(
            Log.INFO, TAG,
            "ready v2.16.1: wrapper=${wpb?.name}, gate=${resolvedGate?.gateClass?.name}, " +
                "remux=${resolvedRemux?.workerClass?.name}.${resolvedRemux?.chatMethod?.name}/${resolvedRemux?.snsMethod?.name}->${resolvedRemux?.resultName}, " +
                "pickerLive=$pickerLiveHooked, $pixelStatus, $badgeStatus, $autoPlayStatus"
        )
    }

    // ==================== 核心实例注入 ====================

    private fun installCoreInstance(wpb: Class<*>, loader: ClassLoader): Boolean {
        return try {
            val f = findCoreField(wpb) ?: return false
            f.isAccessible = true
            if (f.get(null) == null) {
                val core = Class.forName(CLS_CORE, false, loader).getDeclaredConstructor().newInstance()
                f.set(null, core)
            }
            true
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "installCoreInstance failed", t)
            false
        }
    }

    private fun setStaticBool(wpb: Class<*>, value: Boolean): Boolean {
        return try {
            val f = wpb.declaredFields.firstOrNull {
                Modifier.isStatic(it.modifiers) && it.type == Boolean::class.javaPrimitiveType
            } ?: return false
            f.isAccessible = true
            f.setBoolean(null, value)
            true
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "setStaticBool failed", t)
            false
        }
    }

    // ==================== 实况识别与流式视频提取 ====================

    /** 批量解析 MediaStore 图片路径并做运动照片检测（带内存 LRU 缓存与并发扫描） */
    private fun detectLivePhotos(ids: List<Long>): HashMap<Long, Boolean> {
        val out = HashMap<Long, Boolean>(ids.size * 2)
        val app = hostApp() ?: return out
        val idToPath = resolveImagePaths(app, ids)
        if (idToPath.size < 8) {
            for ((id, path) in idToPath) {
                out[id] = LivePhotoMedia.isMotionPhotoFile(path)
            }
            return out
        }
        val entries = idToPath.entries.toList()
        val tasks = entries.map { (id, path) ->
            Callable { id to LivePhotoMedia.isMotionPhotoFile(path) }
        }
        try {
            for (future in scanExecutor.invokeAll(tasks)) {
                val (id, live) = future.get()
                out[id] = live
            }
        } catch (_: Throwable) {
            for ((id, path) in entries) {
                if (!out.containsKey(id)) out[id] = LivePhotoMedia.isMotionPhotoFile(path)
            }
        }
        return out
    }

    /** MediaStore 分块查询 _id -> _data */
    private fun resolveImagePaths(app: Application, ids: List<Long>): Map<Long, String> {
        val result = HashMap<Long, String>()
        if (ids.isEmpty()) return result
        val uri: Uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val chunk = 300
        var i = 0
        while (i < ids.size) {
            val part = ids.subList(i, minOf(i + chunk, ids.size))
            i += chunk
            val sel = StringBuilder("_id IN (")
            val args = arrayOfNulls<String>(part.size)
            part.forEachIndexed { idx, id ->
                if (idx > 0) sel.append(',')
                sel.append('?')
                args[idx] = id.toString()
            }
            sel.append(')')
            var c: Cursor? = null
            try {
                c = app.contentResolver.query(uri, PROJECTION, sel.toString(), args, null)
                while (c != null && c.moveToNext()) {
                    val id = c.getLong(0)
                    val path = c.getString(1)
                    if (!path.isNullOrEmpty()) result[id] = path
                }
            } catch (t: Throwable) {
                log(Log.ERROR, TAG, "resolveImagePaths query failed", t)
            } finally {
                try { c?.close() } catch (_: Throwable) {}
            }
        }
        return result
    }

    /** 流式提取内嵌 MP4 写到 savePath，返回微信约定 JSON */
    private fun tryExtractVideo(mediaId: Long, savePath: String): String? {
        if (savePath.isEmpty()) return null
        val app = hostApp() ?: return null
        val srcPath = resolveImagePaths(app, listOf(mediaId))[mediaId] ?: return null
        return try {
            val src = File(srcPath)
            val off = LivePhotoMedia.findVideoOffset(src)
            if (off <= 0L) return null
            val videoLen = src.length() - off
            if (videoLen <= 0L) return null
            val dst = File(savePath)
            val copied = LivePhotoMedia.streamCopyRange(src, off, videoLen, dst)
            if (copied <= 0L) return null
            synchronized(sVideoSource) { sVideoSource[dst.absolutePath] = srcPath }
            val meta = LivePhotoMedia.parseVideoMeta(dst)
            val durField = if (meta.durationMs > 0L) ",\"videoDuration\":${meta.durationMs}" else ""
            val sizeField = if (meta.width > 0 && meta.height > 0) {
                ",\"videoWidth\":${meta.width},\"videoHeight\":${meta.height}"
            } else ""
            "{\"errorCode\":0,\"videoPath\":\"${dst.absolutePath.replace("\\", "\\\\")}\"," +
                "\"videoSize\":$copied$durField$sizeField,\"coverTimeStampMs\":0}"
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "tryExtractVideo($srcPath) failed", t)
            null
        }
    }

    // ==================== 导出与转码辅助 ====================

    /** videoFilePath -> 源图片路径（提取时记录，供导出与转码阶段回查） */
    private val sVideoSource = HashMap<String, String>()

    private fun copyVideoFile(srcPath: String, dstPath: String): Boolean {
        if (srcPath.isEmpty() || dstPath.isEmpty()) return false
        return try {
            val src = File(srcPath)
            if (!src.isFile || src.length() <= 0L) return false
            val dst = File(dstPath)
            LivePhotoMedia.streamCopyRange(src, 0L, src.length(), dst) > 0L
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "remux copy failed", t)
            false
        }
    }

    private fun readStringField(cls: Class<*>, obj: Any, name: String): String {
        return runCatching { cls.getField(name).get(obj) as? String }.getOrNull()
            ?: runCatching { cls.getDeclaredField(name).apply { isAccessible = true }.get(obj) as? String }.getOrNull()
            ?: ""
    }

    /** 构造 remux 结果对象（(ZI) 构造器）：直接使用启动时缓存的类名，不再扫 APK */
    private fun newRemuxResult(loader: ClassLoader, ok: Boolean): Any? {
        val candidates = listOfNotNull(remuxResultClassName, "ih0.e", "nf0.e", "re0.e", "ad0.e").distinct()
        for (n in candidates) {
            try {
                val ctor = Class.forName(n, false, loader).getDeclaredConstructor(
                    Boolean::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
                ctor.isAccessible = true
                return ctor.newInstance(ok, 0)
            } catch (_: Throwable) {}
        }
        return null
    }

    private fun appApkPath(): String = sAppContext?.applicationInfo?.sourceDir ?: ""

    /**
     * 确保转码产物的封面缩略图存在（满足微信 UploadManager / CDN field_thumbpath 校验）：
     *  1. 优先从 sVideoSource 源图提取并压缩为适中尺寸纯 JPEG；
     *  2. 其次扫描源视频/缩略图同目录下的任意 JPEG 文件（兼容朋友圈草稿目录无 .jpg 后缀的
     *     pre_temp_sns_live_photo<md5> 封面文件）；
     *  3. 最终兜底：用 MediaMetadataRetriever 从视频第 0 帧直接解码生成 JPEG 缩略图。
     */
    private fun ensureThumbFile(srcVideoPath: String, dstVideoPath: String, thumbPath: String) {
        if (thumbPath.isEmpty()) return
        val dst = File(thumbPath)
        if (dst.isFile && dst.length() > 0L) return
        dst.parentFile?.mkdirs()

        // 1. 从 sVideoSource 反查源图
        val srcImg = synchronized(sVideoSource) { sVideoSource[srcVideoPath] }
        if (!srcImg.isNullOrEmpty()) {
            val f = File(srcImg)
            if (writeJpegThumbFromFile(f, dst)) return
        }

        // 2. 扫描同目录任意 JPEG 魔数文件（不限扩展名，覆盖朋友圈无后缀草稿图）
        val skipPaths = setOf(srcVideoPath, dstVideoPath, thumbPath)
        val dirs = listOfNotNull(File(srcVideoPath).parentFile, dst.parentFile).distinctBy { it.absolutePath }
        for (dir in dirs) {
            if (!dir.isDirectory) continue
            val cand = dir.listFiles()
                ?.filter { f ->
                    f.isFile && f.length() > 64L &&
                        f.absolutePath !in skipPaths &&
                        LivePhotoMedia.isJpegFile(f)
                }
                ?.sortedWith(
                    compareByDescending<File> { it.name.startsWith("pre_temp_sns_live_photo") && !it.name.contains("remux") && !it.name.contains("parse") }
                        .thenByDescending { it.lastModified() }
                )
                ?.firstOrNull()
            if (cand != null && writeJpegThumbFromFile(cand, dst)) return
        }

        // 3. 终极兜底：直接从视频抽首帧生成缩略图
        val videoForFrame = srcVideoPath.takeIf { it.isNotEmpty() && File(it).isFile }
            ?: dstVideoPath.takeIf { it.isNotEmpty() && File(it).isFile }
            ?: return
        extractVideoFrameThumb(videoForFrame, dst)
    }

    /** 将 JPEG（可能内嵌 MP4）输出为尺寸受控（≤960px）的纯 JPEG 缩略图，避免超过 CDN 缩略图体积限制 */
    private fun writeJpegThumbFromFile(src: File, dst: File): Boolean {
        if (!src.isFile || src.length() < 64L) return false
        val off = LivePhotoMedia.findVideoOffset(src)
        val jpegLen = if (off > 0L) off else src.length()
        if (jpegLen <= 256 * 1024L) {
            return LivePhotoMedia.streamCopyRange(src, 0L, jpegLen, dst) > 0L
        }
        // 大图缩放到最长边 ≤ 960px 再以 JPEG 85 质量输出，失败再退回流式原样截取
        val resized = try {
            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(src.absolutePath, opts)
            val maxDim = maxOf(opts.outWidth, opts.outHeight)
            if (maxDim > 0) {
                var sample = 1
                while (maxDim / (sample * 2) >= 720) sample *= 2
                val decOpts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                val bmp = android.graphics.BitmapFactory.decodeFile(src.absolutePath, decOpts)
                if (bmp != null) {
                    try {
                        saveBitmapAsThumb(bmp, dst)
                    } finally {
                        bmp.recycle()
                    }
                } else false
            } else false
        } catch (_: Throwable) {
            false
        }
        if (resized) return true
        return LivePhotoMedia.streamCopyRange(src, 0L, jpegLen, dst) > 0L
    }

    private fun extractVideoFrameThumb(videoPath: String, dst: File): Boolean {
        val mmr = android.media.MediaMetadataRetriever()
        return try {
            mmr.setDataSource(videoPath)
            val frame = mmr.getFrameAtTime(0L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: mmr.getFrameAtTime()
                ?: return false
            try {
                saveBitmapAsThumb(frame, dst)
            } finally {
                frame.recycle()
            }
        } catch (_: Throwable) {
            false
        } finally {
            try { mmr.release() } catch (_: Throwable) {}
        }
    }

    private fun saveBitmapAsThumb(bmp: android.graphics.Bitmap, dst: File): Boolean {
        val maxEdge = 960
        val w = bmp.width
        val h = bmp.height
        val target = if (w > maxEdge || h > maxEdge) {
            val scale = maxEdge.toFloat() / maxOf(w, h).toFloat()
            android.graphics.Bitmap.createScaledBitmap(
                bmp,
                (w * scale).toInt().coerceAtLeast(1),
                (h * scale).toInt().coerceAtLeast(1),
                true
            )
        } else bmp
        return try {
            dst.parentFile?.mkdirs()
            java.io.FileOutputStream(dst).use { fos ->
                target.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, fos)
            }
            dst.isFile && dst.length() > 0L
        } finally {
            if (target !== bmp) target.recycle()
        }
    }

    /** exportLivePhoto(json) 流式实现：纯 JPEG 封面 + MP4 拼接写入 exportPath */
    private fun tryExportLivePhoto(json: String): Boolean {
        if (json.isBlank()) return false
        return try {
            val obj = org.json.JSONObject(json)
            val videoPath = obj.optString("videoPath")
            val coverPath = obj.optString("coverPath")
            val exportPath = obj.optString("exportPath")
            if (exportPath.isEmpty()) return false

            var imgFile: File? = coverPath.takeIf { it.isNotEmpty() }?.let { File(it) }
                ?.takeIf { LivePhotoMedia.isJpegFile(it) }
            if (imgFile == null && videoPath.isNotEmpty()) {
                val srcImg = synchronized(sVideoSource) { sVideoSource[videoPath] }
                if (!srcImg.isNullOrEmpty()) {
                    imgFile = File(srcImg).takeIf { LivePhotoMedia.isJpegFile(it) }
                }
            }
            if (imgFile == null && coverPath.isNotEmpty()) {
                val dir = File(coverPath).parentFile
                if (dir != null && dir.isDirectory) {
                    imgFile = dir.listFiles { _, name -> name.endsWith(".jpg", true) || name.endsWith(".jpeg", true) }
                        ?.maxByOrNull { it.lastModified() }
                        ?.takeIf { LivePhotoMedia.isJpegFile(it) }
                }
            }
            val resolvedImg = imgFile ?: return false
            val embeddedOff = LivePhotoMedia.findVideoOffset(resolvedImg)
            val pureImgLen = if (embeddedOff > 0L) embeddedOff else resolvedImg.length()

            var videoFile: File? = videoPath.takeIf { it.isNotEmpty() }?.let { File(it) }
                ?.takeIf { it.isFile && it.length() > 64L }
            var videoOffset = 0L
            if (videoFile == null && embeddedOff > 0L) {
                videoFile = resolvedImg
                videoOffset = embeddedOff
            }
            val resolvedVideo = videoFile ?: return false

            val ok = LivePhotoMedia.streamConcat(resolvedImg, pureImgLen, resolvedVideo, videoOffset, File(exportPath))
            if (!ok) return false

            if (coverPath.isNotEmpty()) {
                val cf = File(coverPath)
                if (!cf.isFile) LivePhotoMedia.streamCopyRange(resolvedImg, 0L, pureImgLen, cf)
            }
            if (videoPath.isNotEmpty()) {
                val vf = File(videoPath)
                if (!vf.isFile) {
                    val vLen = resolvedVideo.length() - videoOffset
                    if (vLen > 0L) LivePhotoMedia.streamCopyRange(resolvedVideo, videoOffset, vLen, vf)
                }
            }
            true
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "tryExportLivePhoto failed", t)
            false
        }
    }

    // ==================== 配置写入（绝不重调 MMKV.initialize，等微信就绪后安全写入） ====================

    private val sWriteLock = Any()
    private var sAppContext: Context? = null
    @Volatile private var sPreviewDone = false
    @Volatile private var sSendDone = false
    @Volatile private var sExptDone = false
    @Volatile private var sStage2Done = false
    private var sLastAttemptMs = 0L

    private fun allWritesDone(): Boolean =
        sPreviewDone && sSendDone && sExptDone && sStage2Done

    private fun scheduleConfigWrites() {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val delays = longArrayOf(0L, 5_000L, 15_000L)
        for (d in delays) {
            handler.postDelayed({ runAttempt() }, d)
        }
    }

    private fun runAttempt() {
        if (allWritesDone()) return
        val now = System.currentTimeMillis()
        synchronized(sWriteLock) {
            if (now - sLastAttemptMs < 3_000L) return
            sLastAttemptMs = now
        }
        try {
            attemptConfigWrites()
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "config write attempt failed", t)
        }
    }

    private fun attemptConfigWrites() {
        val ctx = sAppContext ?: return
        synchronized(sWriteLock) {
            if (allWritesDone()) return

            // 1. Repairer 配置（只有拿到有效 MMKV 实例才标记完成）
            if (!sPreviewDone || !sSendDone) {
                val mkv = mmkv(MMKV_REPAIRER)
                if (mkv != null) {
                    var changed = false
                    for (key in ALL_REPAIRER_KEYS) {
                        val targetVal = if (key == "RepairerConfig_Chatting_C2C_Live_Hevc_Soft_Encode") 0 else 1
                        if (mmkvGetInt(mkv, key, -1) != targetVal) {
                            mmkvPutInt(mkv, key, targetVal)
                            changed = true
                        }
                    }
                    if (changed) mmkvSync(mkv)
                    sPreviewDone = true
                    sSendDone = true
                }
            }

            // 2. 云控 expt 发送开关
            if (!sExptDone) {
                val uin = ctx.getSharedPreferences(SP_SYSTEM_CONFIG, Application.MODE_PRIVATE)
                    .getInt(KEY_UIN, 0)
                if (uin != 0) {
                    val keyMkv = mmkv("${uin}_WxExptAppKeyMmkv")
                    val idMkv = mmkv("${uin}_WxExptAppIdMmkv")
                    if (keyMkv != null && idMkv != null) {
                        if (mmkvGetInt(keyMkv, KEY_EXPT_SEND, 0) != EXPT_ID_SEND) {
                            mmkvPutInt(keyMkv, KEY_EXPT_SEND, EXPT_ID_SEND)
                            mmkvPutString(idMkv, EXPT_ID_SEND.toString(), exptJson(EXPT_ID_SEND, KEY_EXPT_SEND))
                            mmkvSync(keyMkv); mmkvSync(idMkv)
                        }
                        if (mmkvGetInt(keyMkv, KEY_EXPT_SEND, 0) == EXPT_ID_SEND) {
                            sExptDone = true
                        }
                    }
                }
            }

            // 3. 阶段二检测（配置就绪后执行一次）
            if (!sStage2Done && sPreviewDone && sExptDone) {
                sStage2Done = true
                handleStage2(ctx)
            }
        }
    }

    private fun handleStage2(context: Context) {
        val sp = context.getSharedPreferences(SP_TINKER_SHARE, Application.MODE_PRIVATE)
        val installInfo = sp.getString(KEY_BOOTS_INSTALL, "")
        val hasPatch = !installInfo.isNullOrEmpty()
        nativePatchMode = hasPatch
        if (!hasPatch) return

        val uin = context.getSharedPreferences(SP_SYSTEM_CONFIG, Application.MODE_PRIVATE)
            .getInt(KEY_UIN, 0)
        if (uin == 0) return

        val keyMkv = mmkv("${uin}_WxExptAppKeyMmkv") ?: return
        if (mmkvGetInt(keyMkv, KEY_WRITTEN_MARK, 0) != 0) return
        mmkvPutInt(keyMkv, KEY_G6, EXPT_ID_G6)
        mmkvPutInt(keyMkv, KEY_WRITTEN_MARK, 1)
        val idMkv = mmkv("${uin}_WxExptAppIdMmkv") ?: return
        mmkvPutString(idMkv, EXPT_ID_G6.toString(), exptJson(EXPT_ID_G6, KEY_G6))
        mmkvSync(keyMkv)
        mmkvSync(idMkv)

        log(Log.INFO, TAG, "stage-2: G6 written, restarting WeChat")
        Process.killProcess(Process.myPid())
    }

    // ==================== 反射 MMKV 工具（安全模式：绝不重调 initialize） ====================

    private fun mmkv(mmapId: String): Any? {
        val ctx = sAppContext ?: return null
        return try {
            val mmkvCls = Class.forName(MMKV_CLASS, false, ctx.classLoader)
            // 必须等待微信自身完成 MMKV.initialize（否则重调会清空微信自定义日志回调导致 native 崩溃死锁）
            val rootDir = runCatching { mmkvCls.getMethod("getRootDir").invoke(null) as? String }.getOrNull()
            if (rootDir.isNullOrEmpty()) return null
            // 与微信 p4 保持一致，优先使用 MULTI_PROCESS_MODE (2)
            runCatching {
                mmkvCls.getMethod("mmkvWithID", String::class.java, Int::class.javaPrimitiveType)
                    .invoke(null, mmapId, MMKV_MULTI_PROCESS_MODE)
            }.getOrNull() ?: mmkvCls.getMethod("mmkvWithID", String::class.java).invoke(null, mmapId)
        } catch (t: Throwable) {
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.cause ?: t
            log(Log.ERROR, TAG, "mmkvWithID failed: $mmapId (${cause.javaClass.simpleName}: ${cause.message})")
            null
        }
    }

    private fun mmkvPutInt(mkv: Any, key: String, value: Int) {
        try {
            mkv.javaClass.getMethod("putInt", String::class.java, Int::class.javaPrimitiveType)
                .invoke(mkv, key, value)
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "mmkv putInt failed: $key", t)
        }
    }

    private fun mmkvPutString(mkv: Any, key: String, value: String) {
        try {
            mkv.javaClass.getMethod("putString", String::class.java, String::class.java)
                .invoke(mkv, key, value)
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "mmkv putString failed: $key", t)
        }
    }

    private fun mmkvGetInt(mkv: Any, key: String, def: Int): Int {
        return try {
            mkv.javaClass.getMethod("getInt", String::class.java, Int::class.javaPrimitiveType)
                .invoke(mkv, key, def) as? Int ?: def
        } catch (_: Throwable) {
            def
        }
    }

    private fun mmkvSync(mkv: Any) {
        try {
            mkv.javaClass.getMethod("sync").invoke(mkv)
        } catch (_: Throwable) {}
    }

    // ==================== 工具 ====================

    private fun hostApp(): Application? {
        return try {
            Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication").invoke(null) as? Application
        } catch (_: Throwable) {
            null
        }
    }

    private fun isMainProcess(): Boolean {
        return try {
            val activityThread = Class.forName("android.app.ActivityThread")
            val name = activityThread.getDeclaredMethod("currentProcessName").invoke(null) as? String
            name == PKG_WECHAT
        } catch (_: Throwable) {
            true
        }
    }

    companion object {
        private const val TAG = "LivePhotoUnlock"
        private const val PKG_WECHAT = "com.tencent.mm"
        private const val CLS_CORE = "com.motion.core.LivePhotoCore"
        private const val CLS_CONT = "kotlin.coroutines.Continuation"
        private const val CLS_PROVIDER = "com.tencent.mm.plugin.recordvideo.jumper.RecordConfigProvider"
        private const val CLS_PREVIEW_CFG = "com.tencent.mm.repairer.config.chatting.RepairerConfigC2CLiveImagePreview"
        private const val CLS_SEND_CFG = "com.tencent.mm.repairer.config.chatting.RepairerConfigC2CLiveImageSend"
        private const val CLS_ALBUM_AUTO_CFG = "com.tencent.mm.repairer.config.chatting.RepairerConfigC2CLiveAlbumAutoEnableConfig"
        private const val CLS_LOCAL_MEDIA_PICKER_UI = "com.tencent.mm.plugin.picker.LocalMediaPickerUI"
        private const val CLS_CHATTING_PICKER_PROVIDER = "com.tencent.mm.plugin.picker.scene.chatting.ChattingLocalMediaPickerFeatureProvider"
        private const val EXTRA_PICKER_PROVIDER = "local_media_picker_feature_provider"
        private const val EXTRA_PICKER_LIVE_MODE = "local_media_picker_live_photo_mode"
        private const val PKG_STORAGE_PREFIX = "com.tencent.mm.storage."

        /** 合法核心元数据（使包装类 <clinit> 原生校验通过，避免 JSONException 与异常上报） */
        private const val CORE_META_JSON =
            "{\"coreVersion\":1,\"sysVersion\":\"1\",\"wechatKey\":\"303e1e50a7e5a84dc261223a0dd6a083\"}"

        /** 快路径候选（均经反射结构二次验证，未命中自动走单趟 DexProbe） */
        private val WRAPPER_CANDIDATES = arrayOf("iq.b", "wp.b", "qp.b", "fq.b")
        private val VIEW_GATE_CANDIDATES = arrayOf("aw5.i", "mq5.f", "lo5.f")
        private val REMUX_CANDIDATES = arrayOf(
            "s25.b0" to "ih0.e",
            "ox4.b0" to "nf0.e",
            "yt4.b0" to "re0.e",
            "np4.b0" to "ad0.e"
        )

        private const val SP_TINKER_SHARE = "tinker_patch_share_config"
        private const val KEY_BOOTS_INSTALL = "tinker-boots-install-info"

        private const val MMKV_CLASS = "com.tencent.mmkv.MMKV"
        private const val MMKV_MULTI_PROCESS_MODE = 2
        private const val MMKV_REPAIRER = "Repairer"
        private val ALL_REPAIRER_KEYS = arrayOf(
            "RepairerConfig_Chatting_C2C_Live_Preview_V2",
            "RepairerConfig_Chatting_C2C_Live_Send_V4",
            "RepairerConfig_Chatting_C2C_Live_Album_Auto_Enable",
            "RepairerConfig_Chatting_C2C_Live_Hevc_Soft_Encode",
            "RepairerConfig_SnsSaveLivePhoto",
            "RepairerConfig_SnsPublishLivePhoto",
            "RepairerConfig_SnsCheckSysLivePhoto",
            "RepairerConfig_SnsLivePhotoPreDownload",
            "RepairerConfig_SnsPreDownloadLivePhoto",
            "RepairerConfig_TextStatus_Gallery_LivePhoto_Enable",
        )

        private const val SP_SYSTEM_CONFIG = "system_config_prefs"
        private const val KEY_UIN = "default_uin"

        private const val KEY_EXPT_SEND = "clicfg_chatting_c2c_live_send_v4"
        private const val KEY_G6 = "clicfg_live_photo_extra_manufacturer"
        private const val KEY_WRITTEN_MARK = "_g6_written"
        private const val EXPT_ID_G6 = 99999
        private const val EXPT_ID_SEND = 100000

        private val PROJECTION = arrayOf("_id", "_data")
        private const val VAL_BASE64_ONE = "MQ=="
        private const val PARCEL_BLOB_PREFIX = "__lp_blob_"

        private fun exptJson(exptId: Int, key: String): String =
            "{\"ExptId\":$exptId,\"GroupId\":0,\"ExptSequence\":1,\"Priority\":1,\"NeedReport\":0," +
                "\"StartTime\":0,\"EndTime\":0,\"ExptType\":4,\"SvrType\":1,\"ExptCheckSum\":\"\"," +
                "\"Args\":[{\"Key\":\"$key\",\"Val\":\"$VAL_BASE64_ONE\"}]}"
    }
}
