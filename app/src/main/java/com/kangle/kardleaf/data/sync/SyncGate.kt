package com.kangle.kardleaf.data.sync

import kotlinx.coroutines.sync.Mutex

internal object SyncGate {
    val cloudMutex = Mutex()
    val fileMutex = Mutex()
    @Volatile var activeRoot: String? = null
    private val saveRequests = java.util.concurrent.atomic.AtomicLong()
    fun requestNoteSave() { saveRequests.incrementAndGet() }
    fun checkpoint(): () -> Unit {
        val start = saveRequests.get()
        return { if (start != saveRequests.get()) throw SavePending() }
    }
}

internal class SavePending : java.io.IOException()
