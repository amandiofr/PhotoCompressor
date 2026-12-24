package com.amandiofr.photocompressor.data

import android.app.ActivityManager
import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class PhotoInfo(
    val uri: Uri,
    val sizeBytes: Long,
    val displayName: String,
    /** Date connue de la galerie (prise de vue, sinon modification du fichier), 0 si inconnue. */
    val dateMillis: Long = 0L
)

sealed class CompressResult {
    data class Compressed(val freedBytes: Long) : CompressResult()
    /** Pas assez de gain, ou photo animée : fichier laissé tel quel. */
    data object Skipped : CompressResult()
    data class Error(val reason: String) : CompressResult()
}

class PhotoRepository(private val context: Context) {

    companion object {
        private const val TAG            = "PhotoRepository"
        private const val MIN_SIZE_BYTES = 200 * 1024L  // ignore < 200 Ko
        private const val JPEG_QUALITY   = 80
        private const val MIN_GAIN_RATIO = 0.90         // ignorer si gain < 10 %
        // MediaStore.MediaColumns.DATE_TAKEN, constante publique seulement depuis Android 10
        private const val DATE_TAKEN     = "datetaken"
    }

    /**
     * Versions compressées en cours de remplacement. Un fichier n'y reste que si l'appli a été
     * tuée pendant l'écriture de la photo : il sert alors à la réparer (voir [repairInterrupted]).
     */
    private val pendingDir get() = File(context.filesDir, "pending").apply { mkdirs() }

    fun getFreeSpace(): Long = StatFs(Environment.getExternalStorageDirectory().absolutePath).availableBytes

    fun getTotalSpace(): Long = StatFs(Environment.getExternalStorageDirectory().absolutePath).totalBytes

    fun queryPhotos(): List<PhotoInfo> {
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.DATE_MODIFIED,
            DATE_TAKEN
        )
        val selection    = "${MediaStore.Images.Media.MIME_TYPE} = ?"
        val selectionArgs = arrayOf("image/jpeg")

        val photos = mutableListOf<PhotoInfo>()
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection, selection, selectionArgs,
            "${MediaStore.Images.Media.DATE_ADDED} DESC"
        )?.use { cursor ->
            val idCol       = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameCol     = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val sizeCol     = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
            val modifiedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)
            val takenCol    = cursor.getColumnIndexOrThrow(DATE_TAKEN)
            while (cursor.moveToNext()) {
                val size = cursor.getLong(sizeCol)
                if (size < MIN_SIZE_BYTES) continue
                val taken = cursor.getLong(takenCol)
                photos.add(
                    PhotoInfo(
                        uri         = photoUri(cursor.getLong(idCol)),
                        sizeBytes   = size,
                        displayName = cursor.getString(nameCol) ?: "",
                        dateMillis  = if (taken > 0) taken else cursor.getLong(modifiedCol) * 1000
                    )
                )
            }
        }
        return photos
    }

    suspend fun compress(photo: PhotoInfo): CompressResult = withContext(Dispatchers.IO) {
        try {
            val original = readOriginal(photo.uri)
            if (!Jpeg.isComplete(original)) return@withContext CompressResult.Error("Damaged file: ${photo.displayName}")
            if (Jpeg.isMotionPhoto(original)) return@withContext CompressResult.Skipped

            val size = decodeSize(original)
            val image = encode(original, size)
            val compressed = Jpeg.withMetadataOf(original, image)

            // Pas assez de gain → on ne touche pas au fichier
            if (compressed.size >= original.size * MIN_GAIN_RATIO) return@withContext CompressResult.Skipped

            // La version définitive est terminée, vérifiée et enregistrée AVANT de toucher à la photo
            val pending = savePending(photo, original, compressed, size)
            val data = pending.readBytes()
            val fileDate = resolveFilePath(photo.uri)?.let { File(it).lastModified() } ?: 0L
            pending.setLastModified(fileDate) // retrouvée par repairInterrupted en cas d'interruption
            try {
                writeBack(photo.uri, data)
            } catch (e: IOException) {
                Log.w(TAG, "Nouvel essai d'écriture de ${photo.displayName}", e)
                writeBack(photo.uri, data)
            }
            restoreFileDate(photo.uri, fileDate)
            pending.delete()

            CompressResult.Compressed(original.size.toLong() - data.size)
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "Mémoire insuffisante pour compresser ${photo.displayName} (${photo.sizeBytes} o)", e)
            CompressResult.Error("Out of memory: ${photo.displayName}")
        } catch (e: Exception) {
            Log.e(TAG, "Échec de compression de ${photo.displayName}", e)
            CompressResult.Error(e.message ?: photo.displayName)
        }
    }

    /**
     * Termine les remplacements interrompus. Retourne les photos abîmées que l'appli n'a pas le
     * droit d'écrire : demander l'accès, puis rappeler cette fonction.
     */
    fun repairInterrupted(): List<Uri> {
        val needAccess = mutableListOf<Uri>()
        pendingDir.listFiles().orEmpty().forEach { file ->
            val id = file.name.removeSuffix(".jpg").toLongOrNull()
            if (id == null) { // fichier temporaire inachevé : la photo n'avait pas encore été touchée
                file.delete()
                return@forEach
            }
            val uri = photoUri(id)
            val current = try {
                readOriginal(uri)
            } catch (e: Exception) {
                Log.w(TAG, "Photo $uri illisible, copie de secours conservée", e)
                return@forEach
            }
            val saved = file.readBytes()
            val truncated = current.size < saved.size && current.indices.all { current[it] == saved[it] }
            if (truncated || !Jpeg.isComplete(current)) {
                try {
                    writeBack(uri, saved)
                } catch (e: Exception) {
                    Log.w(TAG, "Réparation de $uri impossible pour l'instant", e)
                    needAccess += uri
                    return@forEach
                }
                restoreFileDate(uri, file.lastModified())
            } else if (current.contentEquals(saved)) { // interrompu juste après l'écriture
                restoreFileDate(uri, file.lastModified())
            }
            file.delete()
        }
        return needAccess
    }

    private fun photoUri(id: Long): Uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)

    // Android 10+ masque la position GPS sauf si on demande l'original. Sans ACCESS_MEDIA_LOCATION
    // la lecture échoue : la photo est comptée en erreur et reste intacte.
    private fun readOriginal(uri: Uri): ByteArray {
        val source = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.setRequireOriginal(uri) else uri
        val stream = context.contentResolver.openInputStream(source) ?: throw IOException("Cannot read $uri")
        return stream.use { it.readBytes() }
    }

    private fun decodeSize(jpeg: ByteArray): Pair<Int, Int> {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) throw IOException("Unreadable image")
        return opts.outWidth to opts.outHeight
    }

    /** Réencode l'image seule. Décodage 32 bits : garde les dégradés, les couleurs étendues et le HDR. */
    private fun encode(original: ByteArray, size: Pair<Int, Int>): ByteArray {
        // Un dépassement ferait tuer l'appli par le système, sans OutOfMemoryError
        val memory = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
        val needed = size.first.toLong() * size.second * 4
        if (needed > memory.availMem - memory.threshold) throw OutOfMemoryError("$needed bytes needed")

        val bitmap = BitmapFactory.decodeByteArray(original, 0, original.size) ?: throw IOException("Unreadable image")
        try {
            val out = ByteArrayOutputStream(original.size / 2)
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) throw IOException("Encoding failed")
            return out.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun savePending(photo: PhotoInfo, original: ByteArray, compressed: ByteArray, size: Pair<Int, Int>): File {
        val id = ContentUris.parseId(photo.uri)
        val temp = File(pendingDir, "$id.tmp")
        try {
            temp.writeBytes(compressed)
            addMissingDate(temp, original, photo.dateMillis)

            val data = temp.readBytes()
            Jpeg.fixPrimaryImageSize(data)
            if (!Jpeg.isComplete(data) || decodeSize(data) != size) throw IOException("Compressed image is not valid")
            FileOutputStream(temp).use {
                it.write(data)
                it.fd.sync()
            }
            val pending = File(pendingDir, "$id.jpg")
            if (!temp.renameTo(pending)) throw IOException("Cannot save $pending")
            return pending
        } finally {
            temp.delete()
        }
    }

    /**
     * Sans date dans l'EXIF (photos WhatsApp…), la galerie se rabat sur la date du fichier, que la
     * réécriture remplace par celle du jour. On inscrit donc l'ancienne date dans la photo.
     */
    private fun addMissingDate(file: File, original: ByteArray, dateMillis: Long) {
        if (dateMillis <= 0) return
        val source = ExifInterface(ByteArrayInputStream(original))
        val hasDate = listOf(
            ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_DATETIME
        ).any { !source.getAttribute(it).isNullOrBlank() }
        if (hasDate) return

        val date   = Instant.ofEpochMilli(dateMillis).atZone(ZoneId.systemDefault())
        val text   = date.format(DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss", Locale.US))
        val offset = date.format(DateTimeFormatter.ofPattern("xxx", Locale.US))
        ExifInterface(file).apply {
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, text)
            setAttribute(ExifInterface.TAG_DATETIME, text)
            setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, offset)
            setAttribute(ExifInterface.TAG_OFFSET_TIME, offset)
            saveAttributes()
        }
    }

    /** N'aboutit que si tout est réellement écrit sur le stockage. */
    private fun writeBack(uri: Uri, data: ByteArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pfd = context.contentResolver.openFileDescriptor(uri, "wt") ?: throw IOException("Cannot write $uri")
            pfd.use { writeAndSync(FileOutputStream(it.fileDescriptor), data) }
        } else {
            val path = resolveFilePath(uri) ?: throw IOException("Cannot write $uri")
            FileOutputStream(path).use { writeAndSync(it, data) }
        }
    }

    /**
     * Remet la date d'origine sur le fichier réécrit. Sans fuseau horaire dans l'EXIF (cas courant),
     * Android n'accepte la date de prise de vue que si elle est proche de celle du fichier : sinon
     * la photo n'a plus de date dans la galerie et remonte à aujourd'hui.
     */
    private fun restoreFileDate(uri: Uri, dateMillis: Long) {
        val path = resolveFilePath(uri) ?: return
        if (dateMillis > 0 && !File(path).setLastModified(dateMillis)) Log.w(TAG, "Date du fichier non rétablie : $uri")
        // La galerie doit relire la date et la taille
        MediaScannerConnection.scanFile(context, arrayOf(path), arrayOf("image/jpeg"), null)
    }

    private fun writeAndSync(out: FileOutputStream, data: ByteArray) {
        out.write(data)
        out.fd.sync()
    }

    private fun resolveFilePath(uri: Uri): String? {
        @Suppress("DEPRECATION")
        return context.contentResolver.query(
            uri, arrayOf(MediaStore.Images.Media.DATA), null, null, null
        )?.use { c ->
            if (c.moveToFirst()) c.getString(c.getColumnIndexOrThrow(MediaStore.Images.Media.DATA)) else null
        }
    }
}
