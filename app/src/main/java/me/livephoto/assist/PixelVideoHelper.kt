package me.livephoto.assist

import android.media.MediaCrypto
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap

/**
 * Pixel / Android 17 微信视频兼容修复（beta3）。
 *
 * 1. 修复 Pixel 自带相机视频本地播放发白（HDR -> SDR 色调映射 + 禁用 sifeng 8-bit 锐化覆盖）：
 *    - 微信 8.0.81 的 ThumbPlayerVideoView 在 Android 12L+ 默认开启参数 451（mEnableRendererSharpen=1），
 *      强制将解码帧送入 8-bit RGBA_888 + BT.601 RGB<->YUV 锐化管线，且优先级高于 HDR 自定义渲染；
 *    - 同时 TPMediaCodecVideoDecoder.configCodec 未设置 MediaFormat.KEY_COLOR_TRANSFER_REQUEST = 3
 *      (COLOR_TRANSFER_SDR_VIDEO)，导致 Pixel 相机拍摄的 10-bit HLG/HDR 视频未经色调映射直接按 SDR
 *      显示，画面发白泛灰。
 *
 * 2. 修复 Android 17 聊天发送视频卡死 30s 超时（-206 video frame handler timeout / -540005）：
 *    - 微信软编 HEVC（CompositionSoftwareEncoder，isNeedVideoOutputTexture=true）使用离屏 FBO 纹理
 *      输出给 RGB->YUV 线程，却仍创建了一个无人消费的 dummy ImageReader(maxImages=1) 作为 EGLSurface，
 *      且 AssetWriterInput 每帧仍调用 RenderContext.swapBuffers()。
 *    - Android 17 的 Surface/BufferQueue 在 2~3 帧未消费后使 eglSwapBuffers/dequeueBuffer 永久阻塞，
 *      触发 30s 超时（step1/step4 均返回 -206）并最终红感叹号失败。
 *    - 修复：在 EncoderWriter / VideoEncoderHolder.createInputSurface 中识别软编离屏纹理模式对应的
 *      dummy Surface，并在 RenderContext.swapBuffers 中跳过对该 dummy Surface 的无效 eglSwapBuffers。
 */
internal object PixelVideoHelper {

    private const val TAG = "LivePhotoUnlock"

    private const val CLS_TP_BASE_DEC = "com.tencent.thumbplayer.core.decoder.TPBaseMediaCodecDecoder"
    private const val CLS_TP_VID_DEC = "com.tencent.thumbplayer.core.decoder.TPMediaCodecVideoDecoder"
    private const val CLS_TMEDIA_CODEC = "com.tencent.thumbplayer.tmediacodec.TMediaCodec"
    private const val CLS_TAV_ENCODER_WRITER = "com.tencent.tav.decoder.EncoderWriter"
    private const val CLS_TAV_VIDEO_ENCODER_HOLDER = "com.tencent.tav.core.pipeline.encoder.VideoEncoderHolder"
    private const val CLS_TAV_RENDER_CONTEXT = "com.tencent.tav.decoder.RenderContext"
    private const val CLS_XLOG = "com.tencent.mars.xlog.Log"

    private const val KEY_COLOR_TRANSFER_REQUEST = "color-transfer-request"
    private const val COLOR_TRANSFER_SDR_VIDEO = 3
    private const val TP_PARAM_ENABLE_SHARPEN = 100

    /** 当前线程的 TPMediaCodecVideoDecoder 是否已开启微信自带 HDR 自定义渲染（朋友圈 HDR 场景） */
    private val tlHdrCustomRender = ThreadLocal<Boolean>()

    /** 软编离屏纹理模式下创建的无消费 dummy Surface（WeakHashMap 自动随 GC 回收，零泄漏） */
    private val dummyEncoderSurfaces: MutableSet<Surface> =
        Collections.newSetFromMap(WeakHashMap())
    private val loggedDummySurfaces: MutableSet<Surface> =
        Collections.newSetFromMap(WeakHashMap())


    fun registerHooks(module: XposedModule, loader: ClassLoader): String {
        val playbackFixed = hookThumbPlayerPlayback(module, loader)
        val sendFixed = hookTavSoftEncodeFix(module, loader)
        return "pixelPlayback=$playbackFixed, tavSendFix=$sendFixed"
    }

    private fun hookThumbPlayerPlayback(module: XposedModule, loader: ClassLoader): Boolean {
        if (Build.VERSION.SDK_INT < 31) return false
        var hooked = false

        // 1. 禁用 ThumbPlayer sifeng 8-bit 锐化后处理（防止拦截 HDR 渲染及 BT.601 8-bit 色彩失真）
        runCatching {
            val baseDecCls = Class.forName(CLS_TP_BASE_DEC, false, loader)
            val setParamInt = baseDecCls.getDeclaredMethod(
                "setParamInt", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
            )
            module.hook(setParamInt)
                .setPriority(XposedInterface.PRIORITY_HIGHEST)
                .intercept { chain ->
                    val args = chain.getArgs()
                    val key = (args[0] as? Number)?.toInt() ?: -1
                    val value = (args[1] as? Number)?.toInt() ?: 0
                    if (key == TP_PARAM_ENABLE_SHARPEN && value > 0) {
                        return@intercept true
                    }
                    chain.proceed()
                }
            hooked = true
        }.onFailure {
            module.log(Log.WARN, TAG, "pixel: setParamInt hook skipped: ${it.message}")
        }

        // 2. 跟踪 TPMediaCodecVideoDecoder.configCodec 是否开启了自定义 HDR 渲染
        runCatching {
            val vidDecCls = Class.forName(CLS_TP_VID_DEC, false, loader)
            val tmcCls = Class.forName(CLS_TMEDIA_CODEC, false, loader)
            val hdrField = runCatching {
                vidDecCls.superclass?.getDeclaredField("mEnableHdrCustomRender")?.apply { isAccessible = true }
            }.getOrNull()
            val configCodec = vidDecCls.getDeclaredMethod("configCodec", tmcCls, String::class.java)
            module.hook(configCodec)
                .setPriority(XposedInterface.PRIORITY_HIGHEST)
                .intercept { chain ->
                    val self = chain.getThisObject()
                    val hdrCustom = runCatching { hdrField?.getBoolean(self) == true }.getOrDefault(false)
                    tlHdrCustomRender.set(hdrCustom)
                    try {
                        chain.proceed()
                    } finally {
                        tlHdrCustomRender.remove()
                    }
                }
        }.onFailure {
            module.log(Log.WARN, TAG, "pixel: configCodec hook skipped: ${it.message}")
        }

        // 3. 在 TMediaCodec.configure 中为 Surface 视频解码注入 color-transfer-request = SDR (3)
        runCatching {
            val tmcCls = Class.forName(CLS_TMEDIA_CODEC, false, loader)
            val configure = tmcCls.getDeclaredMethod(
                "configure",
                MediaFormat::class.java,
                Surface::class.java,
                MediaCrypto::class.java,
                Int::class.javaPrimitiveType
            )
            module.hook(configure)
                .setPriority(XposedInterface.PRIORITY_HIGHEST)
                .intercept { chain ->
                    val args = chain.getArgs()
                    val format = args[0] as? MediaFormat
                    val surface = args[1] as? Surface
                    val hdrCustom = tlHdrCustomRender.get() == true
                    if (format != null && surface != null && !hdrCustom) {
                        val mime = runCatching { format.getString(MediaFormat.KEY_MIME) }.getOrNull()
                        if (mime != null && mime.startsWith("video/") && !format.containsKey(KEY_COLOR_TRANSFER_REQUEST)) {
                            runCatching {
                                format.setInteger(KEY_COLOR_TRANSFER_REQUEST, COLOR_TRANSFER_SDR_VIDEO)
                                val w = runCatching { format.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(0)
                                val h = runCatching { format.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(0)
                                module.log(Log.INFO, TAG, "tp hdr2sdr: mime=$mime ${w}x${h} transferReq=3")
                            }
                        }
                    }
                    chain.proceed()
                }
            hooked = true
        }.onFailure {
            module.log(Log.ERROR, TAG, "pixel: TMediaCodec.configure hook failed", it)
        }

        return hooked
    }

    /**
     * 修复 Android 17 上微信软编 HEVC 转码卡死 30s 超时（-206 video frame handler timeout）。
     * 全部基于未混淆的 com.tencent.tav.* 类与方法，跨微信版本通用。
     */
    private fun hookTavSoftEncodeFix(module: XposedModule, loader: ClassLoader): Boolean {
        var writerHooked = false
        var renderHooked = false

        fun hookCreateInputSurface(clsName: String): Boolean {
            return runCatching {
                val cls = Class.forName(clsName, false, loader)
                val createSurface: Method = cls.getDeclaredMethod("createInputSurface")
                val needTexMethod: Method = cls.getDeclaredMethod("isVideoEncodeNeedVideoRenderOutputTexture")
                needTexMethod.isAccessible = true
                module.hook(createSurface)
                    .setPriority(XposedInterface.PRIORITY_HIGHEST)
                    .intercept { chain ->
                        val surface = chain.proceed() as? Surface
                        if (surface != null) {
                            val needTex = runCatching {
                                needTexMethod.invoke(chain.getThisObject()) as? Boolean == true
                            }.getOrDefault(false)
                            if (needTex) {
                                synchronized(dummyEncoderSurfaces) {
                                    dummyEncoderSurfaces.add(surface)
                                }
                            }
                        }
                        surface
                    }
                true
            }.getOrDefault(false)
        }

        if (hookCreateInputSurface(CLS_TAV_ENCODER_WRITER)) writerHooked = true
        if (hookCreateInputSurface(CLS_TAV_VIDEO_ENCODER_HOLDER)) writerHooked = true

        runCatching {
            val rcCls = Class.forName(CLS_TAV_RENDER_CONTEXT, false, loader)
            val surfaceField: Field = rcCls.getDeclaredField("surface").apply { isAccessible = true }
            val swapBuffers = rcCls.getDeclaredMethod("swapBuffers")
            module.hook(swapBuffers)
                .setPriority(XposedInterface.PRIORITY_HIGHEST)
                .intercept { chain ->
                    val s = runCatching { surfaceField.get(chain.getThisObject()) as? Surface }.getOrNull()
                    if (s != null) {
                        val isDummy = synchronized(dummyEncoderSurfaces) {
                            dummyEncoderSurfaces.contains(s)
                        }
                        if (isDummy) {
                            val firstLog = synchronized(loggedDummySurfaces) {
                                loggedDummySurfaces.add(s)
                            }
                            if (firstLog) {
                                module.log(Log.INFO, TAG, "tav soft-enc: skip dummy swapBuffers")
                            }
                            return@intercept true
                        }
                    }
                    chain.proceed()
                }
            renderHooked = true
        }.onFailure {
            module.log(Log.ERROR, TAG, "pixel: RenderContext.swapBuffers hook failed", it)
        }

        return writerHooked && renderHooked
    }
}
