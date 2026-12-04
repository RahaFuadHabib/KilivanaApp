package com.example.farmapp.ui.screens

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** All My Crops load triggers share this foreground, main-thread request guard.
 * Queues the latest request when a refresh is already in progress. */
internal class CropRefreshController {
    var refreshing by mutableStateOf(false)
        private set
    private val mutex = Mutex()
    private var queuedLoad: QueuedLoad? = null

    private data class QueuedLoad(val execute: suspend () -> Unit)

    suspend fun <T> refresh(load: suspend () -> T, onSuccess: (T) -> Unit, onFailure: (Exception) -> Unit) {
        val request = QueuedLoad {
            try {
                onSuccess(load())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onFailure(e)
            }
        }
        val shouldRun = mutex.withLock {
            if (refreshing) {
                queuedLoad = request
                false
            } else {
                refreshing = true
                true
            }
        }
        if (!shouldRun) return

        var completed = false
        try {
            var current: QueuedLoad? = request
            while (current != null) {
                current.execute()
                current = mutex.withLock {
                    val queued = queuedLoad
                    queuedLoad = null
                    if (queued == null) refreshing = false
                    queued
                }
            }
            completed = true
        } finally {
            if (!completed) {
                withContext(NonCancellable) {
                    mutex.withLock {
                        queuedLoad = null
                        refreshing = false
                    }
                }
            }
        }
    }
}
