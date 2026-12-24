package com.amandiofr.photocompressor.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JpegTest {
    private val soi = bytes(0xFF, 0xD8)
    private val scan = segment(0xDA, bytes(1, 2, 3)) + bytes(10, 20, 0xFF, 0x00, 30)
    private val eoi = bytes(0xFF, 0xD9)
    private val exif = segment(0xE1, "Exif\u0000\u0000".b() + bytes(0, 1, 0xFF, 0xD9, 200, 3)) // contenu binaire
    private val iptc = segment(0xED, "Photoshop 3.0\u0000abc".b())
    private val jfif = segment(0xE0, "JFIF\u0000".b())
    private val compressed = soi + jfif + scan + eoi

    @Test fun `complete only with end marker after the image data`() {
        assertTrue(Jpeg.isComplete(soi + exif + scan + eoi))
        assertFalse(Jpeg.isComplete(soi + exif + scan))
        assertFalse(Jpeg.isComplete(soi + exif))
        assertFalse(Jpeg.isComplete(ByteArray(0)))
        assertFalse(Jpeg.isComplete("not a jpeg".b()))
    }

    @Test fun `metadata is copied byte for byte`() {
        val xmp = xmp("<x>rating</x>")
        val result = Jpeg.withMetadataOf(soi + exif + xmp + iptc + scan + eoi, compressed)
        assertArrayEquals(soi + exif + xmp + iptc + jfif + scan + eoi, result)
    }

    @Test fun `photo without metadata stays valid`() {
        assertArrayEquals(compressed, Jpeg.withMetadataOf(soi + scan + eoi, compressed))
    }

    @Test fun `obsolete HDR description is dropped`() {
        val hdr = xmp("http://ns.adobe.com/hdr-gain-map/1.0/")
        assertArrayEquals(soi + exif + jfif + scan + eoi, Jpeg.withMetadataOf(soi + exif + hdr + scan + eoi, compressed))
    }

    @Test fun `motion photos are detected`() {
        assertTrue(Jpeg.isMotionPhoto(soi + xmp("GCamera:MotionPhoto=\"1\"") + scan + eoi))
        assertTrue(Jpeg.isMotionPhoto(soi + xmp("<GCamera:MicroVideo>1</GCamera:MicroVideo>") + scan + eoi))
        assertTrue(Jpeg.isMotionPhoto(soi + scan + eoi + "MotionPhoto_Datamp4".b()))
        assertFalse(Jpeg.isMotionPhoto(soi + xmp("GCamera:MotionPhoto=\"0\"") + scan + eoi))
        assertFalse(Jpeg.isMotionPhoto(compressed))
    }

    @Test fun `primary image size is corrected in both byte orders`() {
        for (little in listOf(true, false)) {
            fun n(v: Int, size: Int) = ByteArray(size) { (v ushr 8 * (if (little) it else size - 1 - it)).toByte() }
            fun file(primarySize: Int, second: Int): ByteArray {
                val ifd = n(1, 2) + n(0xB002, 2) + n(7, 2) + n(32, 4) + n(26, 4) + n(0, 4)
                val images = n(0, 4) + n(primarySize, 4) + n(0, 8) + n(0, 4) + n(5, 4) + n(second, 4) + n(0, 4)
                val mpf = "MPF\u0000".b() + (if (little) "II" else "MM").b() + n(42, 2) + n(8, 4) + ifd + images
                return soi + exif + segment(0xE2, mpf) + scan + eoi
            }
            val base = soi.size + exif.size + 4 + 4
            val primarySize = file(0, 0).size
            val wrong = file(1, primarySize - base) + bytes(9, 9, 9, 9, 9)
            Jpeg.fixPrimaryImageSize(wrong)
            assertArrayEquals(file(primarySize, primarySize - base) + bytes(9, 9, 9, 9, 9), wrong)
        }
        val before = compressed.copyOf()
        Jpeg.fixPrimaryImageSize(before)
        assertEquals(compressed.toList(), before.toList())
    }

    private fun xmp(text: String) = segment(0xE1, "http://ns.adobe.com/xap/1.0/\u0000$text".b())
    private fun segment(marker: Int, payload: ByteArray) =
        bytes(0xFF, marker, (payload.size + 2) shr 8, (payload.size + 2) and 0xFF) + payload
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun String.b() = toByteArray(Charsets.ISO_8859_1)
}
