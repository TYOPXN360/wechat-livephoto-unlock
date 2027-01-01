package com.ty.wechatlivephotounlock

import android.content.ContentProvider
import android.content.Context
import android.database.Cursor
import android.database.CursorWrapper
import android.os.Binder
import android.util.Log
import io.github.libxposed.api.XposedInterface
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * MediaProvider 侧的 Oplus 私有列兼容层。
 *
 * 只改写微信（com.tencent.mm）发起的、且 projection 里包含 o_* 虚拟列的查询；
 * 其他调用方与其他查询全部原样放行。它不改变微信进程内的 isDeviceSupport /
 * initCore 判定，只负责把 OEM LivePhotoCore 期望的 o_* 列补出来。
 */
internal object MediaProviderLivePhoto {
    private const val TAG = "LivePhotoUnlock"
    private const val PKG_WECHAT = "com.tencent.mm"

    private val MEDIA_PROVIDER_PACKAGES = setOf(
        "com.google.android.providers.media.module",
        "com.android.providers.media.module",
        "com.android.providers.media",
    )

    private val queryGuard = ThreadLocal<Boolean>()
    private val servedOnce = AtomicBoolean(false)

    fun isMediaProviderPackage(packageName: String): Boolean = packageName in MEDIA_PROVIDER_PACKAGES

    fun handleQuery(chain: XposedInterface.Chain): Any? {
        val args = chain.getArgs()
        if (args.size < 2) return chain.proceed()
        val projection = args[1] as? Array<*> ?: return chain.proceed()
        if (projection.isEmpty() || !OplusColumns.hasVirtual(projection)) return chain.proceed()
        if (queryGuard.get() == true) return chain.proceed()

        val provider = chain.getThisObject() as? ContentProvider ?: return chain.proceed()
        val context = provider.context ?: return chain.proceed()
        if (!isWeChatCaller(provider, context)) return chain.proceed()

        val requested = ArrayList<String>(projection.size)
        for (item in projection) {
            requested.add(item as? String ?: return chain.proceed())
        }
        val requestedArray = requested.toTypedArray()
        val plan = OplusColumns.plan(requestedArray)

        queryGuard.set(true)
        try {
            val newArgs = args.toTypedArray()
            newArgs[1] = plan.realProjection
            val result = chain.proceed(newArgs)
            if (result is Cursor) {
                if (servedOnce.compareAndSet(false, true)) {
                    Log.i(TAG, "MediaProvider: serving Oplus columns to WeChat")
                }
                return OplusMediaCursor(result, requestedArray, plan)
            }
            return result
        } finally {
            queryGuard.remove()
        }
    }

    private fun isWeChatCaller(provider: ContentProvider, context: Context): Boolean {
        try {
            if (provider.callingPackage == PKG_WECHAT) return true
        } catch (_: Throwable) {
        }
        val uid = Binder.getCallingUid()
        val pm = context.packageManager
        try {
            val names = pm.getPackagesForUid(uid)
            if (names != null && names.any { it == PKG_WECHAT }) return true
        } catch (_: Throwable) {
        }
        return try {
            pm.getPackageUid(PKG_WECHAT, 0) == uid
        } catch (_: Throwable) {
            false
        }
    }
}

internal object OplusColumns {
    const val IS_LIVE = "o_is_live_photo"
    const val VIDEO_WIDTH = "o_video_width"
    const val VIDEO_HEIGHT = "o_video_height"
    const val VIDEO_SIZE = "o_video_size"
    const val VIDEO_DURATION = "o_video_duration"
    const val COVER_TIME = "o_cover_time_stamps"

    private val VIRTUAL = setOf(
        IS_LIVE, VIDEO_WIDTH, VIDEO_HEIGHT, VIDEO_SIZE, VIDEO_DURATION, COVER_TIME,
    ).map { it.lowercase(Locale.ROOT) }.toSet()

    private val HEAVY = setOf(VIDEO_SIZE, VIDEO_DURATION, COVER_TIME)
        .map { it.lowercase(Locale.ROOT) }.toSet()

    fun isVirtual(name: String): Boolean = name.lowercase(Locale.ROOT) in VIRTUAL

    fun hasVirtual(projection: Array<*>): Boolean =
        projection.any { it is String && isVirtual(it) }

    fun plan(requested: Array<String>): QueryPlan {
        val real = ArrayList<String>(requested.size + 3)
        val seen = HashSet<String>()
        var fullMetadata = false
        for (name in requested) {
            val lower = name.lowercase(Locale.ROOT)
            if (lower in VIRTUAL) {
                if (lower in HEAVY) fullMetadata = true
                continue
            }
            if (seen.add(lower)) real.add(name)
        }
        for (helper in listOf("_id", "_data", "_special_format")) {
            if (seen.add(helper)) real.add(helper)
        }
        return QueryPlan(real.toTypedArray(), fullMetadata)
    }

    data class QueryPlan(val realProjection: Array<String>, val fullMetadata: Boolean)
}

private class OplusMediaCursor(
    private val base: Cursor,
    private val requested: Array<String>,
    private val plan: OplusColumns.QueryPlan,
) : CursorWrapper(base) {
    private val realIndex = IntArray(requested.size) { i ->
        if (OplusColumns.isVirtual(requested[i])) -1 else base.getColumnIndex(requested[i])
    }
    private val idIndex = base.getColumnIndex("_id")
    private val dataIndex = base.getColumnIndex("_data")
    private val specialFormatIndex = base.getColumnIndex("_special_format")
    private val imageWidthIndex = base.getColumnIndex("width")
    private val imageHeightIndex = base.getColumnIndex("height")

    private var cachedPosition = Int.MIN_VALUE
    private var cachedRow: Row? = null

    override fun getColumnNames(): Array<String> = requested.copyOf()
    override fun getColumnCount(): Int = requested.size
    override fun getColumnName(columnIndex: Int): String = requested[columnIndex]

    override fun getColumnIndex(columnName: String?): Int {
        if (columnName == null) return -1
        for (i in requested.indices) {
            if (requested[i].equals(columnName, ignoreCase = true)) return i
        }
        return -1
    }

    override fun getColumnIndexOrThrow(columnName: String?): Int {
        val index = getColumnIndex(columnName)
        if (index < 0) throw IllegalArgumentException("column '$columnName' does not exist")
        return index
    }

    override fun getType(columnIndex: Int): Int =
        if (isVirtual(columnIndex)) Cursor.FIELD_TYPE_INTEGER else base.getType(realIndex[columnIndex])

    override fun getInt(columnIndex: Int): Int =
        if (isVirtual(columnIndex)) virtualValue(columnIndex).toInt() else base.getInt(realIndex[columnIndex])

    override fun getLong(columnIndex: Int): Long =
        if (isVirtual(columnIndex)) virtualValue(columnIndex) else base.getLong(realIndex[columnIndex])

    override fun getShort(columnIndex: Int): Short =
        if (isVirtual(columnIndex)) virtualValue(columnIndex).toShort() else base.getShort(realIndex[columnIndex])

    override fun getFloat(columnIndex: Int): Float =
        if (isVirtual(columnIndex)) virtualValue(columnIndex).toFloat() else base.getFloat(realIndex[columnIndex])

    override fun getDouble(columnIndex: Int): Double =
        if (isVirtual(columnIndex)) virtualValue(columnIndex).toDouble() else base.getDouble(realIndex[columnIndex])

    override fun getString(columnIndex: Int): String? =
        if (isVirtual(columnIndex)) virtualValue(columnIndex).toString() else base.getString(realIndex[columnIndex])

    override fun getBlob(columnIndex: Int): ByteArray? =
        if (isVirtual(columnIndex)) null else base.getBlob(realIndex[columnIndex])

    override fun isNull(columnIndex: Int): Boolean =
        if (isVirtual(columnIndex)) false else base.isNull(realIndex[columnIndex])

    private fun isVirtual(columnIndex: Int): Boolean =
        columnIndex in requested.indices && OplusColumns.isVirtual(requested[columnIndex])

    private fun virtualValue(columnIndex: Int): Long {
        val row = row()
        return when (requested[columnIndex].lowercase(Locale.ROOT)) {
            OplusColumns.IS_LIVE -> row.isLive.toLong()
            OplusColumns.VIDEO_WIDTH -> row.videoWidth.toLong()
            OplusColumns.VIDEO_HEIGHT -> row.videoHeight.toLong()
            OplusColumns.VIDEO_SIZE -> row.videoSize
            OplusColumns.VIDEO_DURATION -> row.videoDuration
            OplusColumns.COVER_TIME -> row.coverTime
            else -> 0L
        }
    }

    private fun row(): Row {
        val position = base.position
        cachedRow?.let { if (cachedPosition == position) return it }
        val computed = computeRow()
        cachedRow = computed
        cachedPosition = position
        return computed
    }

    private fun computeRow(): Row {
        val special = if (specialFormatIndex >= 0) {
            if (base.isNull(specialFormatIndex)) 0 else base.getInt(specialFormatIndex)
        } else {
            -1
        }
        val path = if (dataIndex >= 0 && !base.isNull(dataIndex)) base.getString(dataIndex) else null
        val imageWidth = if (imageWidthIndex >= 0 && !base.isNull(imageWidthIndex)) base.getInt(imageWidthIndex) else 0
        val imageHeight = if (imageHeightIndex >= 0 && !base.isNull(imageHeightIndex)) base.getInt(imageHeightIndex) else 0

        if (plan.fullMetadata) {
            val probe = if (!path.isNullOrEmpty()) LivePhotoProbe.probe(path) else LivePhotoProbe.EMPTY
            val isLive = special == 2 || probe.isLive
            return Row(
                isLive = if (isLive) 1 else 0,
                videoWidth = if (isLive) probe.videoWidth else 0,
                videoHeight = if (isLive) probe.videoHeight else 0,
                videoSize = if (isLive) probe.videoSize else 0L,
                videoDuration = if (isLive) probe.videoDurationMs else 0L,
                coverTime = if (isLive) probe.coverTimeMs else 0L,
            )
        }

        val isLive = when {
            special >= 0 -> special == 2
            !path.isNullOrEmpty() -> LivePhotoMedia.isMotionPhotoFile(path)
            else -> false
        }
        return Row(
            isLive = if (isLive) 1 else 0,
            videoWidth = if (isLive) imageWidth else 0,
            videoHeight = if (isLive) imageHeight else 0,
            videoSize = 0L,
            videoDuration = 0L,
            coverTime = 0L,
        )
    }

    private data class Row(
        val isLive: Int,
        val videoWidth: Int,
        val videoHeight: Int,
        val videoSize: Long,
        val videoDuration: Long,
        val coverTime: Long,
    )
}

private object LivePhotoProbe {
    private const val XMP_HEAD_LIMIT = 384 * 1024
    private const val VIDEO_HEAD_LIMIT = 1024 * 1024
    private const val VIDEO_TAIL_LIMIT = 4 * 1024 * 1024

    private val VIDEO_LENGTH_RE = Regex("OpCamera:VideoLength\\s*(?:=\\s*[\"']?|>\\s*)(\\d+)")
    private val COVER_TIME_RE = Regex("(?:OpCamera:MotionPhotoPrimaryPresentationTimestampUs|GCamera:MotionPhotoPresentationTimestampUs)\\s*(?:=\\s*[\"']?|>\\s*)(\\d+)")
    private val MOTION_PHOTO_RE = Regex("GCamera:MotionPhoto\\s*(?:=\\s*[\"']?|>\\s*)1")

    data class Meta(
        val isLive: Boolean,
        val videoWidth: Int,
        val videoHeight: Int,
        val videoSize: Long,
        val videoDurationMs: Long,
        val coverTimeMs: Long,
    )

    val EMPTY = Meta(false, 0, 0, 0L, 0L, 0L)

    fun probe(path: String): Meta {
        val file = File(path)
        if (!file.isFile || file.length() < 64L) return EMPTY
        return try {
            val xmp = readXmp(file)
            val videoOffset = LivePhotoMedia.findVideoOffset(file)
            if (videoOffset <= 0L) {
                return Meta(xmp.isLive, 0, 0, 0L, 0L, xmp.coverTimeMs)
            }
            val videoTotal = file.length() - videoOffset
            val meta = parseEmbeddedVideo(file, videoOffset)
            val videoSize = if (xmp.videoLength in 1 until file.length()) xmp.videoLength else videoTotal
            Meta(
                isLive = xmp.isLive || videoOffset > 0L,
                videoWidth = meta.first,
                videoHeight = meta.second,
                videoSize = videoSize,
                videoDurationMs = meta.third,
                coverTimeMs = xmp.coverTimeMs,
            )
        } catch (_: Throwable) {
            EMPTY
        }
    }

    private data class Xmp(val isLive: Boolean, val videoLength: Long, val coverTimeMs: Long)

    private fun readXmp(file: File): Xmp {
        val headLen = minOf(file.length(), XMP_HEAD_LIMIT.toLong()).toInt()
        val head = ByteArray(headLen)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(0L)
            raf.readFully(head)
        }
        val text = String(head, Charsets.ISO_8859_1)
        val isLive = text.contains("OpCamera:OLivePhotoVersion") || MOTION_PHOTO_RE.containsMatchIn(text)
        val videoLength = VIDEO_LENGTH_RE.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
        val coverUs = COVER_TIME_RE.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        return Xmp(isLive, videoLength, coverUs / 1000L)
    }

    private fun parseEmbeddedVideo(file: File, offset: Long): Triple<Int, Int, Long> {
        val total = file.length() - offset
        if (total < 32L) return Triple(0, 0, 0L)
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val headLen = minOf(total, VIDEO_HEAD_LIMIT.toLong()).toInt()
                val head = ByteArray(headLen)
                raf.seek(offset)
                raf.readFully(head)
                var duration = LivePhotoMedia.parseMvhdDurationMs(head)
                var size = LivePhotoMedia.parseTkhdSize(head)
                if ((duration <= 0L || size.first <= 0) && total > headLen) {
                    val tailLen = minOf(total, VIDEO_TAIL_LIMIT.toLong()).toInt()
                    val tail = ByteArray(tailLen)
                    raf.seek(file.length() - tailLen)
                    raf.readFully(tail)
                    if (duration <= 0L) duration = LivePhotoMedia.parseMvhdDurationMs(tail)
                    if (size.first <= 0) size = LivePhotoMedia.parseTkhdSize(tail)
                }
                Triple(size.first, size.second, duration)
            }
        } catch (_: Throwable) {
            Triple(0, 0, 0L)
        }
    }
}
