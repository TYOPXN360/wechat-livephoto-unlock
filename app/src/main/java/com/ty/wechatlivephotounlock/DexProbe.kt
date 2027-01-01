package com.ty.wechatlivephotounlock

import java.util.zip.ZipFile

/**
 * 运行时 dex 结构探测：不依赖混淆类名，按字段与方法签名特征定位：
 *  - wrapper：持有 LivePhotoCore 类型字段的类（8.0.77=wp.b / Play 8.0.72=fq.b / 8.0.81=iq.b）
 *  - viewGate：聊天实况查看门控，同类同时声明 `a()Z` 与 `b(com.tencent.mm.storage.*)Z`
 *              （3141=lo5.f / 3180=mq5.f / 8.0.81=aw5.i）
 *  - remux worker：同类同时声明
 *      聊天  (String,String,String,..,Continuation)->Object  （Vi / mh / dj / Tj）
 *      SNS   (RecordConfigProvider,Continuation)->Object      （Ui / vh / cj / Sj）
 *    及其同 dex 内的 (ZI) 构造器结果类（re0.e / ad0.e / nf0.e / ih0.e）
 *
 * 单趟扫描 ZipFile + dex 表，不加载类；避免冷启动重复解压 180MB+ dex。
 */
internal object DexProbe {

    data class Remux(val worker: String, val chat: String, val sns: String, val result: String)

    data class AllTargets(
        val wrapper: String? = null,
        val viewGate: String? = null,
        val remux: Remux? = null
    )

    private const val CORE = "Lcom/motion/core/LivePhotoCore;"
    private const val CONT = "Lkotlin/coroutines/Continuation;"
    private const val PROVIDER = "Lcom/tencent/mm/plugin/recordvideo/jumper/RecordConfigProvider;"
    private const val PREVIEW_CFG = "Lcom/tencent/mm/repairer/config/chatting/RepairerConfigC2CLiveImagePreview;"
    private const val STORAGE_PREFIX = "Lcom/tencent/mm/storage/"

    /** 单趟扫描 APK，仅探测尚未命中的目标，全部找到即提前结束 */
    fun probeAll(
        apkPath: String,
        needWrapper: Boolean = true,
        needViewGate: Boolean = true,
        needRemux: Boolean = true
    ): AllTargets {
        if (apkPath.isEmpty() || (!needWrapper && !needViewGate && !needRemux)) return AllTargets()
        var wrapper: String? = null
        var viewGateStrong: String? = null
        var viewGateWeak: String? = null
        var remux: Remux? = null

        ZipFile(apkPath).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                val n = e.name
                if (!n.startsWith("classes") || !n.endsWith(".dex")) continue
                val bytes = zip.getInputStream(e).use { it.readBytes() }
                val dex = ParsedDex.parse(bytes) ?: continue

                if (needWrapper && wrapper == null) {
                    wrapper = findWrapperInParsed(dex)
                }
                if (needViewGate && viewGateStrong == null) {
                    val (strong, weak) = findViewGateInParsed(dex)
                    if (strong != null) viewGateStrong = strong
                    else if (viewGateWeak == null && weak != null) viewGateWeak = weak
                }
                if (needRemux && remux == null) {
                    remux = findRemuxInParsed(dex)
                }

                val wDone = !needWrapper || wrapper != null
                val gDone = !needViewGate || viewGateStrong != null
                val rDone = !needRemux || remux != null
                if (wDone && gDone && rDone) break
            }
        }
        return AllTargets(wrapper, viewGateStrong ?: viewGateWeak, remux)
    }

    fun findRemux(apkPath: String): Remux? =
        probeAll(apkPath, needWrapper = false, needViewGate = false, needRemux = true).remux

    fun findWrapper(apkPath: String): String? =
        probeAll(apkPath, needWrapper = true, needViewGate = false, needRemux = false).wrapper

    fun findViewGate(apkPath: String): String? =
        probeAll(apkPath, needWrapper = false, needViewGate = true, needRemux = false).viewGate

    // ---------- 最小 dex 解析：string/type/proto/field/method 表（懒解码字符串） ----------

    private class Reader(val b: ByteArray) {
        fun u4(p: Int): Int =
            (b[p].toInt() and 0xff) or ((b[p + 1].toInt() and 0xff) shl 8) or
                ((b[p + 2].toInt() and 0xff) shl 16) or ((b[p + 3].toInt() and 0xff) shl 24)
        fun u2(p: Int): Int = (b[p].toInt() and 0xff) or ((b[p + 1].toInt() and 0xff) shl 8)
        fun uleb(p0: Int): Pair<Int, Int> {
            var p = p0; var res = 0; var sh = 0
            while (true) {
                val x = b[p].toInt() and 0xff; p++
                res = res or ((x and 0x7f) shl sh)
                if (x and 0x80 == 0) break
                sh += 7
            }
            return res to p
        }
        fun mutf8(idx: Int, strData: IntArray): String {
            val (len, s0) = uleb(strData[idx])
            val sb = StringBuilder(len)
            var p = s0
            repeat(len) {
                val x = b[p].toInt() and 0xff; p++
                when {
                    x < 0x80 -> if (x != 0) sb.append(x.toChar())
                    x and 0xe0 == 0xc0 -> {
                        val y = b[p].toInt() and 0xff; p++
                        sb.append(((x and 0x1f) shl 6 or (y and 0x3f)).toChar())
                    }
                    else -> {
                        val y = b[p].toInt() and 0xff; p++
                        val z = b[p].toInt() and 0xff; p++
                        sb.append(((x and 0x0f) shl 12 or (y and 0x3f) shl 6 or (z and 0x3f)).toChar())
                    }
                }
            }
            return sb.toString()
        }
    }

    private class ParsedDex(
        val r: Reader,
        val strData: IntArray,
        val types: Array<String>,
        val protoSize: Int,
        val protoOff: Int,
        val fieldSize: Int,
        val fieldOff: Int,
        val methodSize: Int,
        val methodOff: Int
    ) {
        private var cachedProtoParams: Array<List<String>>? = null
        private var cachedProtoRet: Array<String>? = null

        fun protoParams(): Array<List<String>> {
            cachedProtoParams?.let { return it }
            val arr = Array(protoSize) { k ->
                val listOff = r.u4(protoOff + 12 * k + 8)
                if (listOff == 0) emptyList()
                else List(r.u4(listOff)) { j -> types[r.u2(listOff + 4 + 2 * j)] }
            }
            cachedProtoParams = arr
            return arr
        }

        fun protoRet(): Array<String> {
            cachedProtoRet?.let { return it }
            val arr = Array(protoSize) { k -> types[r.u4(protoOff + 12 * k + 4)] }
            cachedProtoRet = arr
            return arr
        }

        fun str(idx: Int): String = r.mutf8(idx, strData)

        companion object {
            fun parse(b: ByteArray): ParsedDex? {
                if (b.size < 0x70) return null
                val r = Reader(b)
                val strSize = r.u4(0x38); val strOff = r.u4(0x3c)
                val typeSize = r.u4(0x40); val typeOff = r.u4(0x44)
                val protoSize = r.u4(0x48); val protoOff = r.u4(0x4c)
                val fieldSize = r.u4(0x50); val fieldOff = r.u4(0x54)
                val methodSize = r.u4(0x58); val methodOff = r.u4(0x5c)
                if (strSize <= 0 || strSize > 5_000_000 || typeSize > 1_000_000 ||
                    protoSize > 1_000_000 || fieldSize > 3_000_000 || methodSize > 5_000_000
                ) return null
                val strData = IntArray(strSize) { k -> r.u4(strOff + 4 * k) }
                val types = Array(typeSize) { k -> r.mutf8(r.u4(typeOff + 4 * k), strData) }
                return ParsedDex(r, strData, types, protoSize, protoOff, fieldSize, fieldOff, methodSize, methodOff)
            }
        }
    }

    internal fun findInDex(b: ByteArray): Remux? = ParsedDex.parse(b)?.let { findRemuxInParsed(it) }

    internal fun findViewGateInDex(b: ByteArray): String? =
        ParsedDex.parse(b)?.let { val (s, w) = findViewGateInParsed(it); s ?: w }

    internal fun findWrapperInDex(b: ByteArray): String? = ParsedDex.parse(b)?.let { findWrapperInParsed(it) }

    private fun findWrapperInParsed(d: ParsedDex): String? {
        if (!d.types.contains(CORE)) return null
        val r = d.r
        for (k in 0 until d.fieldSize) {
            val o = d.fieldOff + 8 * k
            val owner = d.types.getOrNull(r.u2(o)) ?: continue
            if (d.types.getOrNull(r.u2(o + 2)) == CORE && owner.startsWith("L")) {
                return owner.drop(1).dropLast(1).replace('/', '.')
            }
        }
        return null
    }

    private fun findRemuxInParsed(d: ParsedDex): Remux? {
        // 快速过滤：同 dex 必须引用 RecordConfigProvider 和 Continuation
        if (!d.types.contains(PROVIDER) || !d.types.contains(CONT)) return null
        val r = d.r
        val protoParams = d.protoParams()
        val protoRet = d.protoRet()

        data class Sig(var chat: String? = null, var sns: String? = null)
        val sigs = HashMap<String, Sig>()
        for (k in 0 until d.methodSize) {
            val o = d.methodOff + 8 * k
            val cls = d.types.getOrNull(r.u2(o)) ?: continue
            if (!cls.startsWith("L") || !cls.contains('/')) continue
            val pi = r.u2(o + 2)
            val ret = protoRet.getOrNull(pi) ?: continue
            if (ret != "Ljava/lang/Object;") continue
            val params = protoParams.getOrNull(pi) ?: continue
            val isChat = params.size >= 4 && params[0] == "Ljava/lang/String;" &&
                params[1] == "Ljava/lang/String;" && params[2] == "Ljava/lang/String;" &&
                params.last() == CONT
            val isSns = params.size == 2 && params[0] == PROVIDER && params[1] == CONT
            if (!isChat && !isSns) continue
            val name = d.str(r.u4(o + 4))
            val s = sigs.getOrPut(cls) { Sig() }
            if (isChat) s.chat = name
            if (isSns) s.sns = name
        }
        val hit = sigs.entries.firstOrNull { it.value.chat != null && it.value.sns != null } ?: return null
        val (cls, s) = hit
        val zi = ArrayList<String>()
        for (k in 0 until d.methodSize) {
            val o = d.methodOff + 8 * k
            val pp = protoParams.getOrNull(r.u2(o + 2)) ?: continue
            if (pp.size == 2 && pp[0] == "Z" && pp[1] == "I" && d.str(r.u4(o + 4)) == "<init>") {
                d.types.getOrNull(r.u2(o))?.let { zi.add(it) }
            }
        }
        val result = (zi.firstOrNull { it.endsWith("/e;") } ?: zi.firstOrNull() ?: "")
            .drop(1).dropLast(1).replace('/', '.')
        return Remux(cls.drop(1).dropLast(1).replace('/', '.'), s.chat!!, s.sns!!, result)
    }

    /**
     * 返回 Pair(强命中, 弱命中)：
     *  - 同类同时声明 `a()Z` 与 `b(Lcom/tencent/mm/storage/<short>;)Z` 且类为两段短名混淆类（如 aw5/i、mq5/f、lo5/f）
     *  - 若同 dex 同时引用 RepairerConfigC2CLiveImagePreview 则为强命中，直接锁定；避免跨 dex 误命中无关类。
     */
    private fun findViewGateInParsed(d: ParsedDex): Pair<String?, String?> {
        val hasPreviewCfg = d.types.contains(PREVIEW_CFG)
        val hasStorageMsg = d.types.any { isStorageMsgType(it) }
        if (!hasStorageMsg) return null to null

        val r = d.r
        val protoParams = d.protoParams()
        val protoRet = d.protoRet()
        val hasA = HashSet<String>()
        val hasB = HashSet<String>()
        for (k in 0 until d.methodSize) {
            val o = d.methodOff + 8 * k
            val cls = d.types.getOrNull(r.u2(o)) ?: continue
            if (!isShortObfuscatedClass(cls)) continue
            val pi = r.u2(o + 2)
            if (protoRet.getOrNull(pi) != "Z") continue
            val params = protoParams.getOrNull(pi) ?: continue
            if (params.isEmpty()) {
                if (d.str(r.u4(o + 4)) == "a") hasA.add(cls)
            } else if (params.size == 1 && isStorageMsgType(params[0])) {
                if (d.str(r.u4(o + 4)) == "b") hasB.add(cls)
            }
        }
        val pick = hasA.intersect(hasB).firstOrNull() ?: return null to null
        val dotted = pick.drop(1).dropLast(1).replace('/', '.')
        return if (hasPreviewCfg) dotted to null else null to dotted
    }

    private fun isStorageMsgType(desc: String): Boolean {
        if (!desc.startsWith(STORAGE_PREFIX) || !desc.endsWith(";")) return false
        val simple = desc.substring(STORAGE_PREFIX.length, desc.length - 1)
        return simple.isNotEmpty() && !simple.contains('/') && simple.length <= 4
    }

    private fun isShortObfuscatedClass(desc: String): Boolean {
        if (!desc.startsWith("L") || !desc.endsWith(";") || desc.length >= 12) return false
        val slash = desc.indexOf('/')
        return slash in 2 until (desc.length - 2) && desc.indexOf('/', slash + 1) < 0
    }
}
