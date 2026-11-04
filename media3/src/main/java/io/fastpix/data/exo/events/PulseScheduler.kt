package io.fastpix.data.exo.events

import io.fastpix.data.domain.enums.PlayerEventType
import io.fastpix.data.utils.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** Sends a pulse every 10 seconds while playback is active */
internal class PulseScheduler(private val sink: EventSink) {
    private val isScheduled = AtomicBoolean(false)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var job: Job? = null

    fun schedule() {
        if (isScheduled.get()) return

        isScheduled.set(true)
        Logger.log(TAG, "COROUTINE_START: scope=playerScope task=pulseLoop")
        job = scope.launch {
            while (isScheduled.get()) {
                delay(PULSE_INTERVAL_MS)
                if (isScheduled.get()) {
                    withContext(Dispatchers.Main) {
                        sink.dispatch(PlayerEventType.pulse)
                    }
                }
            }
        }
    }

    fun cancel() {
        if (isScheduled.get()) {
            Logger.log(TAG, "COROUTINE_CANCELLED: scope=playerScope task=pulseLoop")
            isScheduled.set(false)
            job?.cancel()
        }
    }

    private companion object {
        const val PULSE_INTERVAL_MS = 10_000L
    }
}
