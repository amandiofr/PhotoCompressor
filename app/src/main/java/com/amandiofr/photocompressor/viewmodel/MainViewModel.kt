package com.amandiofr.photocompressor.viewmodel

import android.app.Application
import android.content.IntentSender
import androidx.lifecycle.AndroidViewModel
import com.amandiofr.photocompressor.PhotoCompressorApp
import kotlinx.coroutines.flow.StateFlow

sealed class UiState {
    data object Idle       : UiState()
    data object Scanning   : UiState()
    data class  Ready(
        val photoCount: Int,
        val totalBytes: Long,
        val freeSpaceBefore: Long,
        val totalDiskSpace: Long
    ) : UiState()
    /** [repairing] : accès demandé pour réparer une photo abîmée par une interruption. */
    data class  WaitingForPermission(val sender: IntentSender, val repairing: Boolean) : UiState()
    data class  Compressing(
        val done: Int,
        val total: Int,
        val savedBytes: Long,
        val stopping: Boolean
    ) : UiState()
    data class  Done(
        val total: Int,
        val scannedTotal: Int,
        val savedBytes: Long,
        val skipped: Int,
        val errors: Int,
        val freeSpaceBefore: Long,
        val freeSpaceAfter: Long,
        val totalDiskSpace: Long
    ) : UiState()
}

/** Relie l'écran au CompressionController, qui survit à la fermeture de l'écran. */
class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val controller = (app as PhotoCompressorApp).controller

    val state: StateFlow<UiState> = controller.state

    fun scan() = controller.scan()
    fun requestCompression() = controller.requestCompression()
    fun takeAccessRequest(): IntentSender? = controller.takeAccessRequest()
    fun onAccessResult(granted: Boolean) = controller.onAccessResult(granted)
    fun stop() = controller.stop()
    fun reset() = controller.reset()
    fun onNewScreen() = controller.onNewScreen()
    fun onScreenVisible(visible: Boolean) = controller.onScreenVisible(visible)
}
