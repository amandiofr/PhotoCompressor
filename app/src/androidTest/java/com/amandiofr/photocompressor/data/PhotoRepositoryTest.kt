package com.amandiofr.photocompressor.data

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Gainmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.amandiofr.photocompressor.worker.CompressionBatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** Ne travaille que sur des photos créées par le test, supprimées à la fin. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 33)
class PhotoRepositoryTest {

    @get:Rule val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.ACCESS_MEDIA_LOCATION)

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val repository = PhotoRepository(context)
    private val created = mutableListOf<Uri>()
    private val pendingDir = File(context.filesDir, "pending")

    @After fun cleanUp() {
        created.forEach { context.contentResolver.delete(it, null, null) }
        pendingDir.deleteRecursively()
    }

    @Test fun keepsAllMetadataAndSecondRunSkips() = runBlocking {
        val original = withExif(jpeg(bitmap()))
        val photo = insert(original)

        val result = repository.compress(photo)

        assertTrue("$result", result is CompressResult.Compressed)
        val after = read(photo.uri)
        assertEquals(original.size.toLong() - after.size, (result as CompressResult.Compressed).freedBytes)
        assertTrue(after.size < original.size * 0.9)
        assertArrayEquals(exifSegment(original), exifSegment(after)) // MakerNote binaire compris
        val exif = ExifInterface(after.inputStream())
        assertEquals(48.5, exif.latLong!![0], 0.001)
        assertEquals("2020:05:06 07:08:09", exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
        assertEquals(ExifInterface.ORIENTATION_ROTATE_90, exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0))
        assertTrue(pendingDir.listFiles().orEmpty().isEmpty())

        assertEquals(CompressResult.Skipped, repository.compress(photo))
        assertArrayEquals(after, read(photo.uri))
    }

    @Test fun photoWithoutDateKeepsItsPlaceInTheGallery() = runBlocking {
        val photo = insert(jpeg(bitmap())).copy(dateMillis = 1_500_000_000_000)
        assertTrue(repository.compress(photo) is CompressResult.Compressed)
        val exif = ExifInterface(read(photo.uri).inputStream())
        assertEquals(1_500_000_000_000, exif.dateTimeOriginal)
    }

    @Test fun photoWithoutTimeZoneKeepsItsDateInTheGallery() = runBlocking {
        val photo = insert(withExif(jpeg(bitmap()))) // prise le 06/05/2020, sans fuseau horaire
        val file = File(column(photo.uri, MediaStore.Images.Media.DATA)!!)
        val fileDate = 1_588_748_890_000 // 06/05/2020 07:08:10 UTC
        assertTrue(file.setLastModified(fileDate))
        scan(file)
        val before = column(photo.uri, MediaStore.Images.Media.DATE_TAKEN)
        assertNotNull(before)

        assertTrue(repository.compress(photo) is CompressResult.Compressed)

        assertEquals(fileDate, file.lastModified())
        scan(file)
        assertEquals(before, column(photo.uri, MediaStore.Images.Media.DATE_TAKEN))
    }

    @Test fun damagedOrMotionPhotosAreNotTouched() = runBlocking {
        val whole = jpeg(bitmap())
        val truncated = whole.copyOf(whole.size / 2)
        val motion = whole + "MotionPhoto_Data".toByteArray() + ByteArray(1000)
        val truncatedPhoto = insert(truncated)
        val motionPhoto = insert(motion)

        assertTrue(repository.compress(truncatedPhoto) is CompressResult.Error)
        assertEquals(CompressResult.Skipped, repository.compress(motionPhoto))
        assertArrayEquals(truncated, read(truncatedPhoto.uri))
        assertArrayEquals(motion, read(motionPhoto.uri))
    }

    @Test fun interruptedReplacementIsRepaired() {
        val saved = jpeg(bitmap(), quality = 80)
        val emptied = insert(saved.copyOf(0))
        val half = insert(saved.copyOf(saved.size / 2))
        val untouched = jpeg(bitmap())
        val intact = insert(untouched)
        pendingDir.mkdirs()
        listOf(emptied, half, intact).forEach { File(pendingDir, "${ContentUris.parseId(it.uri)}.jpg").writeBytes(saved) }
        File(pendingDir, "1.tmp").writeBytes(ByteArray(10))

        assertTrue(repository.repairInterrupted().isEmpty())

        assertArrayEquals(saved, read(emptied.uri))
        assertArrayEquals(saved, read(half.uri))
        assertArrayEquals(untouched, read(intact.uri))
        assertTrue(pendingDir.listFiles().orEmpty().isEmpty())
    }

    @Test fun twoWorkersNeverProcessTheSamePhoto() = runBlocking {
        val batch = CompressionBatch(List(4) { insert(jpeg(bitmap())) })
        val workers = List(2) { launch(Dispatchers.Default) { while (batch.compressNext(repository)) Unit } }
        workers.forEach { it.join() }
        val progress = batch.progress.value
        assertEquals(4, progress.done)
        assertEquals(0, progress.skipped + progress.errors)
    }

    @Test fun wideColorsAreKept() = runBlocking {
        val p3 = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
        val photo = insert(jpeg(bitmap(p3)))
        assertTrue(repository.compress(photo) is CompressResult.Compressed)
        assertEquals(p3, decode(photo.uri).colorSpace)
    }

    @SdkSuppress(minSdkVersion = 34)
    @Test fun hdrIsKept() = runBlocking {
        val source = bitmap()
        source.gainmap = Gainmap(Bitmap.createScaledBitmap(source, 400, 300, true))
        val original = withExif(jpeg(source))
        val photo = insert(original)
        assertTrue(decode(photo.uri).hasGainmap())

        val result = repository.compress(photo)

        assertTrue("$result", result is CompressResult.Compressed)
        assertTrue(decode(photo.uri).hasGainmap())
        assertArrayEquals(exifSegment(original), exifSegment(read(photo.uri)))
    }

    private fun bitmap(space: ColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)): Bitmap {
        val random = Random(1)
        val pixels = IntArray(1600 * 1200) { Color.rgb(it % 1600 / 7, it / 1600 / 5, 100 + random.nextInt(24)) }
        val bitmap = Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888, false, space)
        bitmap.setPixels(pixels, 0, 1600, 0, 0, 1600, 1200)
        return bitmap
    }

    private fun jpeg(bitmap: Bitmap, quality: Int = 100): ByteArray =
        java.io.ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()

    private fun withExif(jpeg: ByteArray): ByteArray {
        val placeholder = "MAKERNOTE-PLACEHOLDER"
        val file = File(context.cacheDir, "exif.jpg").apply { writeBytes(jpeg) }
        ExifInterface(file).apply {
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2020:05:06 07:08:09")
            setAttribute(ExifInterface.TAG_ORIENTATION, "6")
            setAttribute(ExifInterface.TAG_MAKER_NOTE, placeholder)
            setLatLong(48.5, 7.7)
            saveAttributes()
        }
        val data = file.readBytes()
        file.delete()
        val at = String(data, Charsets.ISO_8859_1).indexOf(placeholder)
        assertTrue(at > 0)
        placeholder.indices.forEach { data[at + it] = (it * 13).toByte() } // zéros et octets non imprimables
        return data
    }

    private fun exifSegment(jpeg: ByteArray): ByteArray {
        val at = String(jpeg, Charsets.ISO_8859_1).indexOf("Exif\u0000\u0000")
        assertTrue(at > 0)
        val length = (jpeg[at - 2].toInt() and 0xFF shl 8) or (jpeg[at - 1].toInt() and 0xFF)
        return jpeg.copyOfRange(at, at - 2 + length)
    }

    private fun insert(data: ByteArray): PhotoInfo {
        val name = "photocompressor-test-${System.nanoTime()}.jpg"
        val uri = context.contentResolver.insert(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            }
        )!!
        created += uri
        context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(data) }
        return PhotoInfo(uri, data.size.toLong(), name)
    }

    private fun column(uri: Uri, name: String): String? =
        context.contentResolver.query(uri, arrayOf(name), null, null, null)!!.use { it.moveToFirst(); it.getString(0) }

    private fun scan(file: File) {
        val done = CountDownLatch(1)
        MediaScannerConnection.scanFile(context, arrayOf(file.path), null) { _, _ -> done.countDown() }
        assertTrue(done.await(20, TimeUnit.SECONDS))
    }

    private fun read(uri: Uri) =
        context.contentResolver.openInputStream(MediaStore.setRequireOriginal(uri))!!.use { it.readBytes() }

    private fun decode(uri: Uri): Bitmap = read(uri).let { BitmapFactory.decodeByteArray(it, 0, it.size) }
}
