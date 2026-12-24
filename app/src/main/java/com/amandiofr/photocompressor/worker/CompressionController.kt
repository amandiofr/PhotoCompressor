package com.amandiofr.photocompressor.worker

import android.Manifest
import android.app.Application
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.amandiofr.photocompressor.PhotoCompressorApp
import com.amandiofr.photocompressor.R
import com.amandiofr.photocompressor.data.PhotoInfo
import com.amandiofr.photocompressor.data.PhotoRepository
import com.amandiofr.photocompressor.viewmodel.UiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Déroulement complet : analyse, demandes d'accès, lots, bilan. Unique pour tout le processus
 * (et non lié à l'Activity) : si l'écran est fermé puis rouvert, on retrouve la compression en
 * cours au lieu de pouvoir en lancer une seconde sur les mêmes photos.
 *
 * Toutes les fonctions s'appellent sur le thread principal. Chacune n'agit que dans l'état prévu :
 * un double appui ou une réponse reçue deux fois est sans effet.
 */
class CompressionController(private val app: Application) {

    companion object {
        private const val TAG = "CompressionController"
        private const val WORK_NAME = "compression"
        private const val NOTIFICATION_ACTION_ID = 43
        // MediaStore.createWriteRequest passe par le Binder (~1 Mo par appel) :
        // on découpe en lots pour rester très en dessous de cette limite, même
        // avec des dizaines de milliers de photos. Chaque lot affiche aussi une
        // popup système de confirmation : une valeur trop petite (ex. 300)
        // forcerait l'utilisateur à valider des dizaines de popups d'affilée
        // sur une grosse bibliothèque. 2000 reste très en dessous de la limite
        // Binder (~150-200 Ko par appel) tout en limitant le nombre de popups.
        private const val BATCH_SIZE = 2000
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val repository = PhotoRepository(app)
    private val workManager = WorkManager.getInstance(app)

    private val _state = MutableStateFlow<UiState>(UiState.Idle)
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var photos: List<PhotoInfo> = emptyList()
    private var freeSpaceBefore = 0L
    private var totalDiskSpace  = 0L

    private var batches: List<List<PhotoInfo>> = emptyList()
    private var batchIndex = 0
    private var totals = BatchProgress()
    private var runningBatch: CompressionBatch? = null
    private var stopRequested = false

    /** Photos abîmées par une interruption, en attente d'accès pour être réparées. */
    private var toRepair: List<Uri> = emptyList()

    private var senderLaunched = false
    private var screenVisible = false

    fun scan() {
        if (_state.value != UiState.Idle) return
        _state.value = UiState.Scanning
        scope.launch {
            toRepair = withContext(Dispatchers.IO) { repository.repairInterrupted() }
            if (toRepair.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) requestAccess()
            else analyze()
        }
    }

    private suspend fun analyze() {
        try {
            withContext(Dispatchers.IO) {
                freeSpaceBefore = repository.getFreeSpace()
                totalDiskSpace  = repository.getTotalSpace()
                photos          = repository.queryPhotos()
            }
        } catch (e: Exception) { // ex. accès aux photos retiré entre-temps
            Log.e(TAG, "Analyse impossible", e)
            _state.value = UiState.Idle
            return
        }
        _state.value = UiState.Ready(
            photoCount      = photos.size,
            totalBytes      = photos.sumOf { it.sizeBytes },
            freeSpaceBefore = freeSpaceBefore,
            totalDiskSpace  = totalDiskSpace
        )
    }

    fun requestCompression() {
        if (_state.value !is UiState.Ready || photos.isEmpty()) return
        batches       = photos.chunked(BATCH_SIZE)
        batchIndex    = 0
        totals        = BatchProgress()
        stopRequested = false
        startNextBatch()
    }

    private fun startNextBatch() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) requestAccess() else startCompression()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun requestAccess() {
        val repairing = toRepair.isNotEmpty()
        val uris = if (repairing) toRepair else batches[batchIndex].map { it.uri }
        try {
            val sender = MediaStore.createWriteRequest(app.contentResolver, uris).intentSender
            senderLaunched = false
            _state.value = UiState.WaitingForPermission(sender, repairing)
            if (!screenVisible) notifyActionNeeded()
        } catch (e: Exception) {
            // Ex. TransactionTooLargeException sur certains appareils : on
            // arrête proprement plutôt que de laisser planter l'appli.
            Log.e(TAG, "createWriteRequest a échoué pour ${uris.size} photos", e)
            if (repairing) continueAfterRepair(granted = false) else finish()
        }
    }

    /** Demande d'accès à afficher, une seule fois : null si elle est déjà à l'écran (ex. rotation). */
    fun takeAccessRequest(): IntentSender? {
        val waiting = _state.value as? UiState.WaitingForPermission ?: return null
        if (senderLaunched) return null
        senderLaunched = true
        return waiting.sender
    }

    fun onAccessResult(granted: Boolean) {
        if (_state.value !is UiState.WaitingForPermission) return
        when {
            toRepair.isNotEmpty() -> continueAfterRepair(granted)
            granted               -> startCompression()
            else                  -> finish() // refus : on récapitule ce qui a déjà été fait
        }
    }

    private fun continueAfterRepair(granted: Boolean) {
        toRepair = emptyList()
        _state.value = UiState.Scanning
        scope.launch {
            if (granted) withContext(Dispatchers.IO) { repository.repairInterrupted() }
            analyze()
        }
    }

    /** Écran ouvert à neuf : la réponse à une demande affichée par l'ancien écran n'arrivera plus. */
    fun onNewScreen() {
        if (_state.value is UiState.WaitingForPermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) requestAccess()
    }

    fun onScreenVisible(visible: Boolean) {
        screenVisible = visible
        if (visible) NotificationManagerCompat.from(app).cancel(NOTIFICATION_ACTION_ID)
    }

    /** Arrête après la photo en cours. */
    fun stop() {
        val current = _state.value as? UiState.Compressing ?: return
        stopRequested = true
        runningBatch?.requestStop()
        _state.value = current.copy(stopping = true)
    }

    fun reset() {
        if (_state.value !is UiState.Done) return
        photos  = emptyList()
        batches = emptyList()
        _state.value = UiState.Idle
    }

    private fun startCompression() {
        val batch = CompressionBatch(batches[batchIndex])
        val request = OneTimeWorkRequestBuilder<CompressionWorker>().build()
        runningBatch = batch
        CompressionQueue.put(request.id, batch)
        showProgress(batch.progress.value)
        // REPLACE : un travail du même nom ne peut être qu'un reste d'un processus tué
        workManager.enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)

        scope.launch {
            val display = launch { batch.progress.collect { showProgress(it) } }
            workManager.getWorkInfoByIdFlow(request.id).first { it != null && it.state.isFinished }
            display.cancel()
            CompressionQueue.remove(request.id)
            runningBatch = null

            val result = batch.progress.value
            totals = totals + result
            batchIndex++
            val complete = result.done == batch.photos.size
            if (complete && !stopRequested && batchIndex < batches.size) startNextBatch() else finish()
        }
    }

    private fun showProgress(batch: BatchProgress) {
        val sum = totals + batch
        _state.value = UiState.Compressing(sum.done, photos.size, sum.savedBytes, stopRequested)
    }

    private operator fun BatchProgress.plus(other: BatchProgress) = BatchProgress(
        done       = done + other.done,
        savedBytes = savedBytes + other.savedBytes,
        skipped    = skipped + other.skipped,
        errors     = errors + other.errors
    )

    private fun finish() {
        scope.launch {
            val freeSpaceAfter = withContext(Dispatchers.IO) { repository.getFreeSpace() }
            _state.value = UiState.Done(
                total           = totals.done,
                scannedTotal    = photos.size,
                savedBytes      = totals.savedBytes,
                skipped         = totals.skipped,
                errors          = totals.errors,
                freeSpaceBefore = freeSpaceBefore,
                freeSpaceAfter  = freeSpaceAfter,
                totalDiskSpace  = totalDiskSpace
            )
        }
    }

    /** L'accès au lot suivant ne peut être demandé que lorsque l'appli est à l'écran. */
    private fun notifyActionNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val text = app.getString(R.string.notif_action_text)
        val notification = NotificationCompat.Builder(app, PhotoCompressorApp.CHANNEL_ACTION)
            .setContentTitle(app.getString(R.string.notif_action_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(PhotoCompressorApp.openAppIntent(app))
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(app).notify(NOTIFICATION_ACTION_ID, notification)
    }
}
