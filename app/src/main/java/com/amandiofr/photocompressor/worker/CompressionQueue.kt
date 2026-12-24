package com.amandiofr.photocompressor.worker

import com.amandiofr.photocompressor.data.CompressResult
import com.amandiofr.photocompressor.data.PhotoInfo
import com.amandiofr.photocompressor.data.PhotoRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class BatchProgress(
    val done: Int = 0,
    val savedBytes: Long = 0L,
    val skipped: Int = 0,
    val errors: Int = 0
)

/** Un lot de photos et son avancement, partagés entre le Worker et l'écran. */
class CompressionBatch(val photos: List<PhotoInfo>) {
    private val mutex = Mutex()
    private val _progress = MutableStateFlow(BatchProgress())
    val progress: StateFlow<BatchProgress> = _progress.asStateFlow()

    @Volatile private var stopRequested = false

    /** Arrêt demandé par l'utilisateur : la photo en cours est terminée, pas les suivantes. */
    fun requestStop() { stopRequested = true }

    /**
     * Traite la photo suivante ; retourne false quand il n'y a plus rien à faire. Le verrou empêche
     * un Worker relancé par Android de travailler en même temps que celui qui s'arrête, et une photo
     * commencée est toujours terminée et comptée, même si le Worker est annulé.
     */
    suspend fun compressNext(repository: PhotoRepository): Boolean = withContext(NonCancellable) {
        mutex.withLock {
            val current = _progress.value
            if (stopRequested || current.done >= photos.size) return@withContext false
            val done = current.done + 1
            _progress.value = when (val outcome = repository.compress(photos[current.done])) {
                is CompressResult.Compressed -> current.copy(done = done, savedBytes = current.savedBytes + outcome.freedBytes)
                CompressResult.Skipped       -> current.copy(done = done, skipped = current.skipped + 1)
                is CompressResult.Error      -> current.copy(done = done, errors = current.errors + 1)
            }
            true
        }
    }
}

/**
 * Passe les lots de photos aux CompressionWorker sans passer par WorkManager.Data,
 * dont la taille est limitée (~10 Ko) et bien trop petite pour des milliers d'URIs.
 * En mémoire uniquement : si le processus meurt, le lot en cours est perdu, mais
 * c'est justement ce que le service en avant-plan est censé empêcher.
 */
object CompressionQueue {
    private val pending = ConcurrentHashMap<UUID, CompressionBatch>()

    fun put(id: UUID, batch: CompressionBatch) {
        pending[id] = batch
    }

    fun get(id: UUID): CompressionBatch? = pending[id]

    fun remove(id: UUID) {
        pending.remove(id)
    }
}
