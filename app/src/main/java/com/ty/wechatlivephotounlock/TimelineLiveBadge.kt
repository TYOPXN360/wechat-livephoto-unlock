package com.ty.wechatlivephotounlock

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.util.Log
import android.util.LruCache
import android.util.SparseArray
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 朋友圈时间线 + 好友/群聊气泡 + 聊天「图片与视频」历史宫格缩略图直接显示「实况」角标（无需点开）。
 *
 * 1. 朋友圈时间线（SnsMultiLineImageLineMgr / com.tencent.mm.plugin.sns.ui.vo）：
 *    覆盖单图 e、多图逐张 g、多图批量 h，实况图直接显示自带 livePhotoTagView，普通图隐藏。
 *
 * 2. 好友/群聊图片气泡（ChattingImgMvvmView.setItemTag）：
 *    读取消息 XML 中的 <live> 节点（兼容属性与子元素格式），按 msgId LRU 缓存结果避免滑动重复正则，
 *    在实况图左上角叠加半透明「实况」胶囊角标。
 *
 * 3. 聊天所有图片/视频/文件页面（MsgHistoryGalleryUI）：
 *    - 在 o61.mb.a(iv3.g, i9) 准备缩略图数据时记录 msgId 是否为实况图到共享 LRU 缓存；
 *    - 在 yq5.f2.s(Context, um.l2, yq5.h2) 绑定宫格缩略图时按 msgId 显示/隐藏「实况」胶囊角标；
 *    - 在 pq5.j0.v(um.l2) 复用重置时隐藏角标，防止宫格滑动复用残留。
 *
 * 纯 UI 显示逻辑，不联网、不写文件。
 */
internal object TimelineLiveBadge {

    private const val TAG = "LivePhotoUnlock"
    private const val CLS_LINE_MGR = "com.tencent.mm.plugin.sns.ui.vo"
    private const val CLS_TAG_CONTAINER = "com.tencent.mm.plugin.sns.ui.MaskImageWithLivePhotoTagView"
    private const val CLS_CHAT_IMG_VIEW = "com.tencent.mm.ui.chatting.viewitems.mvvmview.ChattingImgMvvmView"
    private const val CLS_HIST_IMG_HELPER = "o61.mb"
    private const val CLS_HIST_IMG_CONVERT = "yq5.f2"
    private const val CLS_HIST_GRID_BASE = "pq5.j0"
    private const val CHAT_BADGE_TAG = "livephoto_chat_badge_v1"

    // 兼容 <live size="123" />（属性）与 <live><size>123</size></live>（子元素）两种 WeChat XML 格式
    private val LIVE_TAG_REGEX = Regex(
        """<live\b[^>]*(?:\b(?:size|hdsize)="[1-9]\d*"|>(?:(?!</live>).)*<(?:size|hdsize)>[1-9]\d*</(?:size|hdsize)>)""",
        RegexOption.DOT_MATCHES_ALL
    )

    /** 聊天与历史宫格共享的 msgId -> isLivePhoto 内存 LRU 缓存（避免滑动反复跑正则） */
    private val msgLiveCache = LruCache<Long, Boolean>(1024)

    @Volatile private var snsLiveField: Field? = null
    @Volatile private var snsGetTagMethod: Method? = null

    @Volatile private var chatGetMainIvMethod: Method? = null
    @Volatile private var ctMsgGetter: Method? = null
    @Volatile private var ctMsgField: Field? = null
    @Volatile private var msgIdGetter: Method? = null
    @Volatile private var msgContentGetter: Method? = null
    @Volatile private var msgContentField: Field? = null

    fun registerHooks(module: XposedModule, loader: ClassLoader): String {
        val snsCount = hookSnsTimelineBadge(module, loader)
        val chatOk = hookChatImgBadge(module, loader)
        val histOk = hookHistoryGridBadge(module, loader)
        return "timelineBadge=${snsCount > 0 && snsLiveField != null}(n=$snsCount), chatBadge=$chatOk, histBadge=$histOk"
    }

    // ==================== 1. 朋友圈时间线缩略图角标 ====================

    private fun hookSnsTimelineBadge(module: XposedModule, loader: ClassLoader): Int {
        return runCatching {
            val mgr = Class.forName(CLS_LINE_MGR, false, loader)
            val container = Class.forName(CLS_TAG_CONTAINER, false, loader)
            snsGetTagMethod = container.getDeclaredMethod("getLivePhotoTagView").apply { isAccessible = true }
            var hookedCount = 0

            for (m in mgr.declaredMethods) {
                val p = m.parameterTypes
                val isE = m.name == "e" && p.size == 12 && View::class.java.isAssignableFrom(p[11])
                // QFadeImageView 继承自 QImageView(View)，不是 android.widget.ImageView
                val isG = m.name == "g" && p.size == 6 &&
                    p[0] == String::class.java && View::class.java.isAssignableFrom(p[2])
                val isH = m.name == "h" && p.size == 6 &&
                    p[1] == SparseArray::class.java && p[2] == SparseArray::class.java

                if (!isE && !isG && !isH) continue

                if (isE || isG) {
                    val mediaType = p[if (isE) 0 else 1]
                    ensureSnsLiveField(mediaType)
                }

                m.isAccessible = true
                module.hook(m).setPriority(XposedInterface.PRIORITY_DEFAULT).intercept { chain ->
                    val result = chain.proceed()
                    runCatching {
                        val args = chain.getArgs()
                        when {
                            isE -> applySnsBadge(args[0], findTagContainer(args[11] as? View, container))
                            isG -> applySnsBadge(args[1], findTagContainer(args[2] as? View, container))
                            isH -> {
                                val medias = args[1] as? SparseArray<*>
                                val views = args[2] as? SparseArray<*>
                                if (medias != null && views != null) {
                                    for (i in 0 until medias.size()) {
                                        val key = medias.keyAt(i)
                                        val media = medias.get(key)
                                        val holder = findTagContainer(views.get(key) as? View, container)
                                        if (media != null && snsLiveField == null) {
                                            ensureSnsLiveField(media.javaClass)
                                        }
                                        applySnsBadge(media, holder)
                                    }
                                }
                            }
                        }
                    }
                    result
                }
                hookedCount++
            }
            hookedCount
        }.getOrElse {
            module.log(Log.WARN, TAG, "sns timeline badge hook failed", it)
            0
        }
    }

    private fun ensureSnsLiveField(mediaType: Class<*>) {
        if (snsLiveField != null) return
        snsLiveField = mediaType.declaredFields.firstOrNull {
            it.type == mediaType && !Modifier.isStatic(it.modifiers)
        }?.apply { isAccessible = true }
    }

    private fun findTagContainer(start: View?, container: Class<*>): View? {
        var cur: Any? = start
        repeat(4) {
            if (cur == null) return null
            if (container.isInstance(cur)) return cur as View
            cur = (cur as? View)?.parent
        }
        return null
    }

    private fun applySnsBadge(media: Any?, holder: View?) {
        if (media == null || holder == null) return
        val live = snsLiveField?.get(media) != null
        val tag = snsGetTagMethod?.invoke(holder) as? View ?: return
        val target = if (live) View.VISIBLE else View.GONE
        if (tag.visibility != target) tag.visibility = target
    }

    // ==================== 2. 聊天图片气泡实况角标 ====================

    private fun hookChatImgBadge(module: XposedModule, loader: ClassLoader): Boolean {
        return runCatching {
            val viewCls = Class.forName(CLS_CHAT_IMG_VIEW, false, loader)
            chatGetMainIvMethod = viewCls.getDeclaredMethod("getMainContentIv").apply { isAccessible = true }
            val setItemTag = viewCls.declaredMethods.firstOrNull {
                it.name == "setItemTag" && it.parameterTypes.size == 1
            } ?: return false

            setItemTag.isAccessible = true
            module.hook(setItemTag).setPriority(XposedInterface.PRIORITY_DEFAULT).intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    val imgMvvmView = chain.getThisObject()
                    val itemTag = chain.getArgs().firstOrNull()
                    if (imgMvvmView != null && itemTag != null) {
                        val isLive = isChatTagLivePhoto(itemTag)
                        val iv = chatGetMainIvMethod?.invoke(imgMvvmView) as? ImageView
                        val container = iv?.parent as? ViewGroup
                        if (container != null) {
                            updateOverlayBadge(container, isLive, marginDp = 6f)
                        }
                    }
                }
                result
            }
            true
        }.getOrElse {
            module.log(Log.WARN, TAG, "chat badge hook failed", it)
            false
        }
    }

    // ==================== 3. 聊天「所有图片/视频/文件」宫格缩略图实况角标 ====================

    private fun hookHistoryGridBadge(module: XposedModule, loader: ClassLoader): Boolean {
        return runCatching {
            val helperCls = Class.forName(CLS_HIST_IMG_HELPER, false, loader)
            val convertCls = Class.forName(CLS_HIST_IMG_CONVERT, false, loader)
            val baseCls = Class.forName(CLS_HIST_GRID_BASE, false, loader)

            val mbMethod = helperCls.declaredMethods.firstOrNull {
                it.name == "a" && it.parameterTypes.size == 2 && Modifier.isStatic(it.modifiers)
            } ?: return false
            val bindMethod = convertCls.declaredMethods.firstOrNull {
                it.name == "s" && it.parameterTypes.size == 3 &&
                    it.parameterTypes[0] == Context::class.java
            } ?: return false
            val resetMethod = baseCls.declaredMethods.firstOrNull {
                it.name == "v" && it.parameterTypes.size == 1
            }

            // 缓存：记录 msgId -> isLivePhoto（从 MsgInfo 读取）
            mbMethod.isAccessible = true
            module.hook(mbMethod).setPriority(XposedInterface.PRIORITY_DEFAULT).intercept { chain ->
                val res = chain.proceed()
                runCatching {
                    val msgInfo = chain.getArgs().getOrNull(1)
                    if (msgInfo != null) {
                        isMsgLivePhoto(msgInfo)
                    }
                }
                res
            }

            // 宫格图片项绑定：um.l2 (binding) + yq5.h2 (viewModel -> h2.a: iv3.g -> localId at d+0)
            var h2InfoField: Field? = null
            var hBaseIdxField: Field? = null
            var getLongMethod: Method? = null
            var vbRootField: Field? = null
            var vbImageMethod: Method? = null

            bindMethod.isAccessible = true
            module.hook(bindMethod).setPriority(XposedInterface.PRIORITY_DEFAULT).intercept { chain ->
                val res = chain.proceed()
                runCatching {
                    val args = chain.getArgs()
                    val binding = args[1] ?: return@runCatching
                    val vm = args[2] ?: return@runCatching

                    val fInfo = h2InfoField ?: vm.javaClass.getDeclaredField("a")
                        .apply { isAccessible = true }.also { h2InfoField = it }
                    val gObj = fInfo.get(vm) ?: return@runCatching

                    val fIdx = hBaseIdxField ?: findFieldInHierarchy(gObj.javaClass, "d")
                        ?.also { hBaseIdxField = it } ?: return@runCatching
                    val mGetLong = getLongMethod ?: findMethodInHierarchy(
                        gObj.javaClass, "getLong", Int::class.javaPrimitiveType!!
                    )?.also { getLongMethod = it } ?: return@runCatching

                    val baseIdx = fIdx.getInt(gObj)
                    val msgId = (mGetLong.invoke(gObj, baseIdx) as? Long) ?: 0L
                    val isLive = msgId != 0L && msgLiveCache.get(msgId) == true

                    val container = resolveHistoryItemContainer(
                        binding,
                        { vbImageMethod ?: binding.javaClass.getDeclaredMethod("a").apply { isAccessible = true }.also { vbImageMethod = it } },
                        { vbRootField ?: binding.javaClass.getDeclaredField("a").apply { isAccessible = true }.also { vbRootField = it } }
                    )
                    if (container != null) {
                        updateOverlayBadge(container, isLive, marginDp = 4f)
                    }
                }
                res
            }

            // 复用重置时隐藏角标，避免普通图片或视频格出现残留
            if (resetMethod != null) {
                resetMethod.isAccessible = true
                module.hook(resetMethod).setPriority(XposedInterface.PRIORITY_DEFAULT).intercept { chain ->
                    val res = chain.proceed()
                    runCatching {
                        val binding = chain.getArgs().firstOrNull() ?: return@runCatching
                        val container = resolveHistoryItemContainer(
                            binding,
                            { vbImageMethod ?: binding.javaClass.getDeclaredMethod("a").apply { isAccessible = true }.also { vbImageMethod = it } },
                            { vbRootField ?: binding.javaClass.getDeclaredField("a").apply { isAccessible = true }.also { vbRootField = it } }
                        )
                        val existing = container?.findViewWithTag<View>(CHAT_BADGE_TAG)
                        if (existing != null && existing.visibility != View.GONE) {
                            existing.visibility = View.GONE
                        }
                    }
                    res
                }
            }

            true
        }.getOrElse {
            module.log(Log.WARN, TAG, "history grid badge hook failed", it)
            false
        }
    }

    private fun resolveHistoryItemContainer(
        binding: Any,
        imgMethodProvider: () -> Method,
        rootFieldProvider: () -> Field
    ): ViewGroup? {
        val iv = runCatching { imgMethodProvider().invoke(binding) as? View }.getOrNull()
        val parent = iv?.parent as? ViewGroup
        if (parent != null) return parent
        return runCatching { rootFieldProvider().get(binding) as? ViewGroup }.getOrNull()
    }

    // ==================== 公共工具：消息实况判定 & 胶囊角标 ====================

    private fun isChatTagLivePhoto(itemTag: Any): Boolean {
        val msg = extractMsgFromTag(itemTag) ?: return false
        return isMsgLivePhoto(msg)
    }

    private fun isMsgLivePhoto(msg: Any): Boolean {
        val msgId = readMsgId(msg)
        if (msgId != 0L) {
            msgLiveCache.get(msgId)?.let { return it }
        }
        val xml = readMsgContent(msg) ?: return false
        val isLive = xml.contains("<live") && LIVE_TAG_REGEX.containsMatchIn(xml)
        if (msgId != 0L) {
            msgLiveCache.put(msgId, isLive)
        }
        return isLive
    }

    private fun readMsgId(msg: Any): Long {
        msgIdGetter?.let { m ->
            return runCatching { (m.invoke(msg) as? Long) ?: 0L }.getOrDefault(0L)
        }
        val m = runCatching { msg.javaClass.getMethod("getMsgId") }.getOrNull()
        if (m != null && m.returnType == Long::class.javaPrimitiveType) {
            m.isAccessible = true
            msgIdGetter = m
            return runCatching { (m.invoke(msg) as? Long) ?: 0L }.getOrDefault(0L)
        }
        return 0L
    }

    private fun extractMsgFromTag(tag: Any): Any? {
        ctMsgGetter?.let { m ->
            return runCatching { m.invoke(tag) }.getOrNull()
        }
        ctMsgField?.let { f ->
            return runCatching { f.get(tag) }.getOrNull()
        }
        val cMethod = runCatching { tag.javaClass.getMethod("c") }.getOrNull()
        if (cMethod != null && !Modifier.isStatic(cMethod.modifiers) &&
            cMethod.returnType != Void.TYPE && !cMethod.returnType.isPrimitive &&
            cMethod.returnType != String::class.java
        ) {
            val v = runCatching { cMethod.invoke(tag) }.getOrNull()
            if (v != null && readMsgContent(v) != null) {
                ctMsgGetter = cMethod
                return v
            }
        }
        var c: Class<*>? = tag.javaClass
        while (c != null && c != Any::class.java) {
            val getter = c.declaredMethods.firstOrNull {
                it.parameterTypes.isEmpty() &&
                    !Modifier.isStatic(it.modifiers) &&
                    it.returnType.name.startsWith("com.tencent.mm.storage.")
            }
            if (getter != null) {
                getter.isAccessible = true
                ctMsgGetter = getter
                return runCatching { getter.invoke(tag) }.getOrNull()
            }
            val field = c.declaredFields.firstOrNull {
                !Modifier.isStatic(it.modifiers) &&
                    it.type.name.startsWith("com.tencent.mm.storage.")
            }
            if (field != null) {
                field.isAccessible = true
                ctMsgField = field
                return runCatching { field.get(tag) }.getOrNull()
            }
            c = c.superclass
        }
        return null
    }

    private fun readMsgContent(msg: Any): String? {
        msgContentGetter?.let { m ->
            return runCatching { m.invoke(msg) as? String }.getOrNull()
        }
        msgContentField?.let { f ->
            return runCatching { f.get(msg) as? String }.getOrNull()
        }
        val m = runCatching { msg.javaClass.getMethod("j") }.getOrNull()
        if (m != null && m.returnType == String::class.java) {
            m.isAccessible = true
            msgContentGetter = m
            return runCatching { m.invoke(msg) as? String }.getOrNull()
        }
        var c: Class<*>? = msg.javaClass
        while (c != null && c != Any::class.java) {
            val f = runCatching { c.getDeclaredField("field_content") }.getOrNull()
            if (f != null && f.type == String::class.java) {
                f.isAccessible = true
                msgContentField = f
                return runCatching { f.get(msg) as? String }.getOrNull()
            }
            c = c.superclass
        }
        return null
    }

    private fun findFieldInHierarchy(cls: Class<*>, name: String): Field? {
        var c: Class<*>? = cls
        while (c != null && c != Any::class.java) {
            val f = runCatching { c.getDeclaredField(name) }.getOrNull()
            if (f != null) {
                f.isAccessible = true
                return f
            }
            c = c.superclass
        }
        return null
    }

    private fun findMethodInHierarchy(cls: Class<*>, name: String, vararg params: Class<*>): Method? {
        var c: Class<*>? = cls
        while (c != null && c != Any::class.java) {
            val m = runCatching { c.getDeclaredMethod(name, *params) }.getOrNull()
            if (m != null) {
                m.isAccessible = true
                return m
            }
            c = c.superclass
        }
        return null
    }

    private fun updateOverlayBadge(container: ViewGroup, isLive: Boolean, marginDp: Float) {
        val existing = container.findViewWithTag<View>(CHAT_BADGE_TAG)
        if (!isLive) {
            if (existing != null && existing.visibility != View.GONE) {
                existing.visibility = View.GONE
            }
            return
        }
        val badge = existing ?: createChatBadgeView(container.context).also { v ->
            val dp = container.context.resources.displayMetrics.density
            val m = (marginDp * dp).toInt()
            val lp: ViewGroup.LayoutParams = when (container) {
                is FrameLayout -> FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.START
                ).apply {
                    topMargin = m
                    marginStart = m
                }
                is RelativeLayout -> RelativeLayout.LayoutParams(
                    RelativeLayout.LayoutParams.WRAP_CONTENT,
                    RelativeLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    addRule(RelativeLayout.ALIGN_PARENT_TOP)
                    addRule(RelativeLayout.ALIGN_PARENT_START)
                    topMargin = m
                    marginStart = m
                }
                else -> ViewGroup.MarginLayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = m
                    marginStart = m
                }
            }
            container.addView(v, lp)
        }
        if (badge.visibility != View.VISIBLE) {
            badge.visibility = View.VISIBLE
        }
        badge.bringToFront()
    }

    private fun createChatBadgeView(context: Context): View {
        val dp = context.resources.displayMetrics.density
        val pill = LinearLayout(context).apply {
            tag = CHAT_BADGE_TAG
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = false
            isFocusable = false
            val hPad = (6f * dp).toInt()
            val vPad = (2.5f * dp).toInt()
            setPadding(hPad, vPad, hPad, vPad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 10f * dp
                setColor(0x88000000.toInt())
            }
        }
        val iconSize = (11f * dp).toInt()
        val icon = LivePhotoIconView(context, dp).apply {
            layoutParams = LinearLayout.LayoutParams(iconSize, iconSize)
        }
        val label = TextView(context).apply {
            text = "实况"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = (3f * dp).toInt()
            }
        }
        pill.addView(icon)
        pill.addView(label)
        return pill
    }

    /** 绘制标准同心圆 Live Photo 小图标（矢量清晰、零资源依赖） */
    private class LivePhotoIconView(context: Context, dp: Float) : View(context) {
        private val outerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 1.1f * dp
            pathEffect = DashPathEffect(floatArrayOf(1.6f * dp, 1.4f * dp), 0f)
        }
        private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 1.1f * dp
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width * 0.5f
            val cy = height * 0.5f
            val r = minOf(cx, cy) - outerPaint.strokeWidth
            if (r <= 0f) return
            canvas.drawCircle(cx, cy, r, outerPaint)
            canvas.drawCircle(cx, cy, r * 0.58f, innerPaint)
            canvas.drawCircle(cx, cy, r * 0.22f, dotPaint)
        }
    }
}
