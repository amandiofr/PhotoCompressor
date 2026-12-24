package com.amandiofr.photocompressor.worker

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.amandiofr.photocompressor.PhotoCompressorApp
import com.amandiofr.photocompressor.R
import com.amandiofr.photocompressor.data.PhotoRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Compresse un lot de photos en tant que service en avant-plan : sans ça, Android peut tuer
 * le processus silencieusement dès que l'appli passe en arrière-plan (gros lots = traitement
 * long = forte probabilité de mise en arrière-plan par l'utilisateur).
 */
class CompressionWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    private val repository = PhotoRepository(appContext)

    override suspend fun doWork(): Result {
        // Le lot vit en mémoire (voir CompressionQueue) ; s'il a disparu, le Worker a été
        // relancé après une mort de processus et n'a plus rien à traiter.
        val batch = CompressionQueue.get(id) ?: run {
            Log.w(TAG, "Aucun lot pour le Worker $id : le processus a probablement été tué avant la reprise")
            return Result.failure()
        }

        // Si Android arrête le Worker (ex. limite de 6 h d'Android 15), il le relance ensuite :
        // le lot garde son avancement et reprend à la photo suivante.
        showProgress(batch)
        while (batch.compressNext(repository)) {
            currentCoroutineContext().ensureActive()
            showProgress(batch)
        }
        return Result.success()
    }

    private suspend fun showProgress(batch: CompressionBatch) {
        try {
            setForeground(foregroundInfo(batch.progress.value.done, batch.photos.size))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Relance en arrière-plan : Android peut refuser l'avant-plan. On continue sans.
            Log.w(TAG, "Passage en avant-plan refusé", e)
        }
    }

    private fun foregroundInfo(done: Int, total: Int): ForegroundInfo {
        val notification = NotificationCompat.Builder(applicationContext, PhotoCompressorApp.CHANNEL_PROGRESS)
            .setContentTitle(applicationContext.getString(R.string.notif_title))
            .setContentText(applicationContext.getString(R.string.notif_progress, done, total))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(PhotoCompressorApp.openAppIntent(applicationContext))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(total, done, false)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val TAG = "CompressionWorker"
        private const val NOTIFICATION_ID = 42
    }
}
