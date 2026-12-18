package com.example.experimentmonitor

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException

/** Serializes EV changes for a single capture. Never treats a failed restore as a new baseline. */
internal class ExposureSequence {
    private var pending: Int? = null

    suspend fun recover(apply: suspend (Int) -> Boolean) {
        val index = pending ?: return
        if (!apply(index)) throw IOException("노출 복원 실패 · 앱을 다시 여세요")
        pending = null
    }

    suspend fun run(
        base: Int, targets: List<Int>,
        sameOrientation: () -> Boolean,
        apply: suspend (Int) -> Boolean,
        capture: suspend (Int) -> Unit
    ): Boolean {
        check(pending == null)
        if (targets.isEmpty()) return true
        pending = base
        try {
            for (index in targets) {
                currentCoroutineContext().ensureActive()
                if (!sameOrientation()) break
                try {
                    if (apply(index) && sameOrientation()) capture(index)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // Unavailable EV or failed optional JPEG. Keep the original and try the next.
                }
            }
        } finally {
            withContext(NonCancellable) {
                repeat(2) {
                    val ok = try { apply(base) } catch (_: Exception) { false }
                    if (ok) {
                        pending = null
                        return@withContext
                    }
                }
            }
        }
        return pending == null
    }
}
