package uk.devguard.services

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Decides whether a remote wipe number from the server still has to run.
 *
 * The number is the server time in milliseconds, so it only fits in a [Long].
 */
internal object WipeNonceGate {
    private val mutex = Mutex()

    fun parse(raw: Any?): Long? = when (raw) {
        is Number -> raw.toLong()
        is String -> raw.toLongOrNull()
        else -> null
    }

    /**
     * Runs [wipe] once when [incoming] is newer than the stored number. The number is saved
     * after the wipe, so a wipe that is cut short runs again. Returns true when it wiped.
     */
    suspend fun runOnce(
        incoming: Long,
        readLast: () -> Long?,
        saveLast: (Long) -> Unit,
        wipe: suspend () -> Unit,
    ): Boolean {
        if (incoming <= 0) return false
        return mutex.withLock {
            val last = readLast()
            if (last != null) {
                if (incoming <= last) return@withLock false
                // SDK 1.0.3 and older stored the number cut down to an Int: same wipe, already done.
                if (incoming.toInt().toLong() == last) {
                    saveLast(incoming)
                    return@withLock false
                }
            }
            wipe()
            saveLast(incoming)
            true
        }
    }
}
