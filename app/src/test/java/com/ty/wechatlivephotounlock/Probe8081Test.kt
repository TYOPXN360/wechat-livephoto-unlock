package com.ty.wechatlivephotounlock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class Probe8081Test {

    @Test
    fun probeWeChat8081SinglePass() {
        val apk = System.getenv("WX_APK") ?: return
        val t0 = System.currentTimeMillis()
        val all = DexProbe.probeAll(apk)
        val ms = System.currentTimeMillis() - t0
        println("PROBE_ALL ms=$ms wrapper=${all.wrapper} viewGate=${all.viewGate} remux=${all.remux}")
        assertEquals("iq.b", all.wrapper)
        assertEquals("aw5.i", all.viewGate)
        assertEquals(DexProbe.Remux("s25.b0", "Tj", "Sj", "ih0.e"), all.remux)
    }

    @Test
    fun testLivePhotoMediaDetectionAndStreaming() {
        LivePhotoMedia.clearCache()
        val dir = File(System.getProperty("java.io.tmpdir"), "lp_media_test_${System.nanoTime()}")
        dir.mkdirs()
        try {
            val mp4 = buildFakeMp4(durationMs = 2500L, width = 1080, height = 1920)

            // 1. Pixel Motion Photo v2 (XMP Item:Length + video/mp4)
            val xmpV2 = """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF><rdf:Description Camera:MotionPhoto="1" Camera:MotionPhotoVersion="1"><Container:Directory><rdf:Seq><rdf:li><Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary"/></rdf:li><rdf:li><Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="${mp4.size}"/></rdf:li></rdf:Seq></Container:Directory></rdf:Description></rdf:RDF></x:xmpmeta>"""
            val pixelJpeg = buildJpeg(xmpV2.toByteArray(Charsets.ISO_8859_1), mp4)
            val fPixel = File(dir, "PXL_live.jpg").apply { writeBytes(pixelJpeg) }
            assertTrue(LivePhotoMedia.isMotionPhotoFile(fPixel.absolutePath))
            val offPixel = LivePhotoMedia.findVideoOffset(fPixel)
            assertEquals((pixelJpeg.size - mp4.size).toLong(), offPixel)

            // Streaming extract + metadata parse
            val extracted = File(dir, "extracted.mp4")
            val copied = LivePhotoMedia.streamCopyRange(fPixel, offPixel, mp4.size.toLong(), extracted)
            assertEquals(mp4.size.toLong(), copied)
            val meta = LivePhotoMedia.parseVideoMeta(extracted)
            assertEquals(2500L, meta.durationMs)
            assertEquals(1080, meta.width)
            assertEquals(1920, meta.height)

            // Streaming export concat
            val exported = File(dir, "exported.jpg")
            assertTrue(LivePhotoMedia.streamConcat(fPixel, offPixel, extracted, 0L, exported))
            assertTrue(LivePhotoMedia.isMotionPhotoFile(exported.absolutePath))
            assertEquals(exported.length() - mp4.size, LivePhotoMedia.findVideoOffset(exported))

            // 2. Motion Photo v1 (MicroVideoOffset)
            val xmpV1 = """<x:xmpmeta><rdf:RDF><rdf:Description GCamera:MicroVideo="1" GCamera:MicroVideoOffset="${mp4.size}"/></rdf:RDF></x:xmpmeta>"""
            val fV1 = File(dir, "mv_v1.jpg").apply { writeBytes(buildJpeg(xmpV1.toByteArray(), mp4)) }
            assertTrue(LivePhotoMedia.isMotionPhotoFile(fV1.absolutePath))

            // 3. No-XMP motion photo (Xiaomi/Meizu style JPEG + raw appended MP4)
            val fNoXmp = File(dir, "xiaomi_live.jpg").apply { writeBytes(buildJpeg(ByteArray(0), mp4)) }
            assertTrue(LivePhotoMedia.isMotionPhotoFile(fNoXmp.absolutePath))

            // 4. Normal JPEG ending in FF D9 (no XMP)
            val fNormal = File(dir, "normal.jpg").apply { writeBytes(buildJpeg(ByteArray(0), ByteArray(0))) }
            assertFalse(LivePhotoMedia.isMotionPhotoFile(fNormal.absolutePath))

            // 5. Normal JPEG with MotionPhoto="0"
            val xmpZero = """<x:xmpmeta><rdf:RDF><rdf:Description Camera:MotionPhoto="0"/></rdf:RDF></x:xmpmeta>"""
            val fZero = File(dir, "not_live.jpg").apply { writeBytes(buildJpeg(xmpZero.toByteArray(), ByteArray(0))) }
            assertFalse(LivePhotoMedia.isMotionPhotoFile(fZero.absolutePath))

            // 6. Normal HEIC starting with ftyp at offset 0 (must NOT false positive!)
            val fHeic = File(dir, "photo.heic").apply { writeBytes(buildFakeMp4(0L, 0, 0, brand = "heic")) }
            assertFalse(LivePhotoMedia.isMotionPhotoFile(fHeic.absolutePath))

            // 7. PNG screenshot skipped immediately
            val fPng = File(dir, "screenshot.png").apply { writeBytes(pixelJpeg) }
            assertFalse(LivePhotoMedia.isMotionPhotoFile(fPng.absolutePath))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun exportInjectsValidGoogleMotionPhotoXmp() {
        val dir = createTempDir("lp-xmp")
        try {
            val mp4 = buildFakeMp4(durationMs = 2000L, width = 1080, height = 1440)
            val videoFile = File(dir, "vid.mp4").apply { writeBytes(mp4) }

            // 构造带 APP0 + Exif APP1 + 旧 MotionPhoto XMP + SOS 数据的标准 JPEG
            val exifPayload = "Exif\u0000\u0000MM\u0000*".toByteArray(Charsets.ISO_8859_1)
            val oldXmpPayload = ("http://ns.adobe.com/xap/1.0/\u0000" +
                "<x:xmpmeta><rdf:Description GCamera:MotionPhoto=\"1\" Item:Length=\"99999\"/></x:xmpmeta>").toByteArray(Charsets.UTF_8)
            val imgOut = ByteArrayOutputStream()
            imgOut.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            // APP0
            imgOut.write(byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0x00, 0x04, 0x4A, 0x46))
            // APP1 Exif
            imgOut.write(byteArrayOf(0xFF.toByte(), 0xE1.toByte(), ((exifPayload.size + 2) ushr 8).toByte(), ((exifPayload.size + 2) and 0xFF).toByte()))
            imgOut.write(exifPayload)
            // APP1 Old MotionPhoto XMP (should be stripped)
            imgOut.write(byteArrayOf(0xFF.toByte(), 0xE1.toByte(), ((oldXmpPayload.size + 2) ushr 8).toByte(), ((oldXmpPayload.size + 2) and 0xFF).toByte()))
            imgOut.write(oldXmpPayload)
            // SOS + scan data + EOI
            imgOut.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x04, 0x01, 0x02, 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte()))
            val imgFile = File(dir, "cover.jpg").apply { writeBytes(imgOut.toByteArray()) }

            val outFile = File(dir, "exported.jpg")
            assertTrue(LivePhotoMedia.streamConcat(imgFile, imgFile.length(), videoFile, 0L, outFile))

            val bytes = outFile.readBytes()
            val text = String(bytes, Charsets.ISO_8859_1)
            assertTrue("Exif should be preserved", text.contains("Exif\u0000\u0000"))
            assertFalse("Old stale Item:Length should be stripped", text.contains("Item:Length=\"99999\""))
            assertTrue("GCamera:MotionPhoto=1 missing", text.contains("GCamera:MotionPhoto=\"1\""))
            assertTrue("Exact Item:Length missing", text.contains("Item:Length=\"${mp4.size}\""))
            assertTrue("Exported file should be recognized as Motion Photo", LivePhotoMedia.isMotionPhotoFile(outFile.absolutePath))
            assertEquals(outFile.length() - mp4.size, LivePhotoMedia.findVideoOffset(outFile))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun buildJpeg(xmp: ByteArray, trailer: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte()))
        out.write(xmp)
        out.write(ByteArray(256) { 0x11 })
        out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        out.write(trailer)
        return out.toByteArray()
    }

    private fun buildFakeMp4(durationMs: Long, width: Int, height: Int, brand: String = "mp42"): ByteArray {
        val out = ByteArrayOutputStream()
        // ftyp box (20 bytes)
        val ftyp = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
        ftyp.putInt(20)
        ftyp.put("ftyp".toByteArray())
        ftyp.put(brand.toByteArray())
        ftyp.putInt(0)
        ftyp.put("isom".toByteArray())
        out.write(ftyp.array())

        // mvhd box v0 (108 bytes)
        val mvhd = ByteBuffer.allocate(108).order(ByteOrder.BIG_ENDIAN)
        mvhd.putInt(108)
        mvhd.put("mvhd".toByteArray())
        mvhd.put(0) // version 0
        mvhd.put(ByteArray(3)) // flags
        mvhd.putInt(0) // creation
        mvhd.putInt(0) // modification
        mvhd.putInt(1000) // timescale
        mvhd.putInt(durationMs.toInt()) // duration
        out.write(mvhd.array())

        // tkhd box v0 (92 bytes)
        val tkhd = ByteBuffer.allocate(92).order(ByteOrder.BIG_ENDIAN)
        tkhd.putInt(92)
        tkhd.put("tkhd".toByteArray())
        tkhd.put(0) // version 0
        tkhd.position(8 + 76)
        tkhd.putInt(width shl 16)
        tkhd.putInt(height shl 16)
        out.write(tkhd.array())

        return out.toByteArray()
    }
}
