package com.ty.wechatlivephotounlock

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.util.WeakHashMap

/**
 * 实况照片点开 / 切换查看时自动播放一次（不循环）。
 *
 * 1. 朋友圈实况查看（FlexibleLivePhotoView）：
 *    - 在 prepareLivePhoto (o()) 之后将 isReadyCanPlay (B) 置为 true，大图加载完成回调 pp4.n
 *      调用 FlexibleLivePhotoView.n(...) 时会自动播放一次并立即将 B 复位为 false（不循环）。
 *    - 在滑动选中已预加载的实况页时（l("updateWhenScrollSelect")），通过 view.post 检查若大图已就绪
 *      则置 B=true 并触发一次播放（n(...) 内部同样自动将 B 复位为 false，绝不循环）。
 *
 * 2. 好友/群聊与聊天记录画廊实况查看（aw5.m0 / sq5.e2）：
 *    - 在页面选中回调 S()（onPageSelected）之后延迟 220ms（等待进场缩放动画稳定、避免闪烁），
 *      触发一次 startPlay（E0 / F0）：资源已就绪直接播放一次（不循环）；尚未下载完成则由微信自身设置
 *      A=true，在 DOWNLOAD_SUCCESS 后自动播放一次并清零 A。
 *    - 在页面取消选中 l() 或回收 recycle() 时取消尚未执行的延迟任务，防止快速滑动时后台误播。
 *
 * 纯本地 UI 播放触发，不联网、不写文件。
 */
internal object LivePhotoAutoPlay {

    private const val TAG = "LivePhotoUnlock"
    private const val CLS_SNS_LIVE_VIEW =
        "com.tencent.mm.plugin.sns.ui.improve.view.flexible.FlexibleLivePhotoView"
    private const val CLS_CHAT_LIVE_LAYER = "aw5.m0"
    private const val CLS_HISTORY_LIVE_LAYER = "sq5.e2"
    private const val CLS_PICKER_PREVIEW_LIVE_LAYER = "v14.y"
    private const val CHAT_PLAY_DELAY_MS = 220L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingTasks = WeakHashMap<Any, Runnable>()

    fun registerHooks(module: XposedModule, loader: ClassLoader): String {
        val snsOk = hookSnsAutoPlay(module, loader)
        val chatOk = hookMediaGalleryLayer(module, loader, CLS_CHAT_LIVE_LAYER, "E0")
        val historyOk = hookMediaGalleryLayer(module, loader, CLS_HISTORY_LIVE_LAYER, "F0")
        val pickerOk = hookPickerPreviewLayer(module, loader)
        return "autoPlay(sns=$snsOk,chat=$chatOk,hist=$historyOk,picker=$pickerOk)"
    }

    private fun hookSnsAutoPlay(module: XposedModule, loader: ClassLoader): Boolean {
        return runCatching {
            val cls = Class.forName(CLS_SNS_LIVE_VIEW, false, loader)
            val fieldReady = cls.getDeclaredField("B").apply { isAccessible = true }
            val fieldState = cls.getDeclaredField("w").apply { isAccessible = true }
            val methodPrepare = cls.getDeclaredMethod("o").apply { isAccessible = true }
            val methodLog = cls.getDeclaredMethod("l", String::class.java).apply { isAccessible = true }
            val methodPlay = cls.getDeclaredMethod(
                "n",
                cls,
                Boolean::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Any::class.java
            ).apply { isAccessible = true }

            module.hook(methodPrepare)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .intercept { chain ->
                    val res = chain.proceed()
                    runCatching {
                        val self = chain.getThisObject()
                        if (self != null) fieldReady.setBoolean(self, true)
                    }
                    res
                }

            module.hook(methodLog)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .intercept { chain ->
                    val res = chain.proceed()
                    val msg = chain.getArgs().firstOrNull() as? String
                    if (msg == "updateWhenScrollSelect") {
                        val view = chain.getThisObject() as? View
                        view?.post {
                            runCatching {
                                fieldReady.setBoolean(view, true)
                                val stateName = (fieldState.get(view) as? Enum<*>)?.name
                                if (stateName == "DOWNLOAD_BIG_IMAGE_SUC") {
                                    methodPlay.invoke(null, view, true, 0, null)
                                }
                            }
                        }
                    }
                    res
                }

            true
        }.getOrElse {
            module.log(Log.WARN, TAG, "sns auto-play hook skipped: ${it.message}")
            false
        }
    }

    private fun hookMediaGalleryLayer(
        module: XposedModule,
        loader: ClassLoader,
        className: String,
        startPlayMethodName: String
    ): Boolean {
        return runCatching {
            val cls = Class.forName(className, false, loader)
            val methodOnPageSelected = cls.getDeclaredMethod("S").apply { isAccessible = true }
            val methodStartPlay = cls.getDeclaredMethod(startPlayMethodName).apply { isAccessible = true }

            module.hook(methodOnPageSelected)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .intercept { chain ->
                    val res = chain.proceed()
                    val self = chain.getThisObject()
                    if (self != null) {
                        cancelPending(self)
                        val task = Runnable {
                            synchronized(pendingTasks) { pendingTasks.remove(self) }
                            runCatching { methodStartPlay.invoke(self) }
                        }
                        synchronized(pendingTasks) { pendingTasks[self] = task }
                        mainHandler.postDelayed(task, CHAT_PLAY_DELAY_MS)
                    }
                    res
                }

            // 页面滑走（l()）或回收（recycle()）时取消未执行的延迟播放，避免后台误播
            for (cancelName in arrayOf("l", "recycle")) {
                runCatching {
                    val m = findMethodInHierarchy(cls, cancelName)
                    if (m != null) {
                        m.isAccessible = true
                        module.hook(m)
                            .setPriority(XposedInterface.PRIORITY_DEFAULT)
                            .intercept { chain ->
                                chain.getThisObject()?.let { cancelPending(it) }
                                chain.proceed()
                            }
                    }
                }
            }

            true
        }.getOrElse {
            module.log(Log.WARN, TAG, "chat auto-play ($className) hook skipped: ${it.message}")
            false
        }
    }

    /**
     * 新版聊天相册预览（LocalMediaPreviewUI -> v14.y / LocalMediaPreviewLivePhotoFeature$LivePhotoLayer）：
     * 页面选中 o() 后延迟 220ms 置 pendingPlay(u)=true 并调用 h()；
     * 若实况视频已就绪则立即单次播放并由微信自动将 u 复位为 false（不循环）；
     * 若尚未解析完成则等解析回调自动触发 h() 单次播放；滑走 m() 或销毁 a() 时取消待播任务。
     */
    private fun hookPickerPreviewLayer(module: XposedModule, loader: ClassLoader): Boolean {
        return runCatching {
            val cls = Class.forName(CLS_PICKER_PREVIEW_LIVE_LAYER, false, loader)
            val methodOnActive = cls.getDeclaredMethod("o").apply { isAccessible = true }
            val methodTryPlay = cls.getDeclaredMethod("h").apply { isAccessible = true }
            val fieldPendingPlay = cls.getDeclaredField("u").apply { isAccessible = true }
            val fieldActive = cls.getDeclaredField("t").apply { isAccessible = true }

            module.hook(methodOnActive)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .intercept { chain ->
                    val res = chain.proceed()
                    val self = chain.getThisObject()
                    if (self != null) {
                        cancelPending(self)
                        val task = Runnable {
                            synchronized(pendingTasks) { pendingTasks.remove(self) }
                            runCatching {
                                if (fieldActive.getBoolean(self)) {
                                    fieldPendingPlay.setBoolean(self, true)
                                    methodTryPlay.invoke(self)
                                }
                            }
                        }
                        synchronized(pendingTasks) { pendingTasks[self] = task }
                        mainHandler.postDelayed(task, CHAT_PLAY_DELAY_MS)
                    }
                    res
                }

            for (cancelName in arrayOf("m", "a")) {
                runCatching {
                    val m = cls.getDeclaredMethod(cancelName).apply { isAccessible = true }
                    module.hook(m)
                        .setPriority(XposedInterface.PRIORITY_DEFAULT)
                        .intercept { chain ->
                            chain.getThisObject()?.let { cancelPending(it) }
                            chain.proceed()
                        }
                }
            }

            true
        }.getOrElse {
            module.log(Log.WARN, TAG, "picker preview auto-play hook skipped: ${it.message}")
            false
        }
    }

    private fun cancelPending(target: Any) {
        val prev = synchronized(pendingTasks) { pendingTasks.remove(target) }
        if (prev != null) {
            mainHandler.removeCallbacks(prev)
        }
    }

    private fun findMethodInHierarchy(cls: Class<*>, name: String): java.lang.reflect.Method? {
        var c: Class<*>? = cls
        while (c != null && c != Any::class.java) {
            val m = runCatching { c.getDeclaredMethod(name) }.getOrNull()
            if (m != null) return m
            c = c.superclass
        }
        return null
    }
}
