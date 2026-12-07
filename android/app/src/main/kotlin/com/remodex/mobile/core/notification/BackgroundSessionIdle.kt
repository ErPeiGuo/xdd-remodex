package com.remodex.mobile.core.notification

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Transfers hold a lease. Sleep and lease acquisition are atomic, so a late transfer cannot
 * start on a connection that is already being shut down. No alarm, wake lock or polling loop. */
internal class BackgroundWorkGate {
    private val lock = Any()
    private val _active = MutableStateFlow(0)
    val active: StateFlow<Int> = _active.asStateFlow()
    private val _sleeping = MutableStateFlow(false)
    val isSleeping: Boolean get() = _sleeping.value

    fun trySleep(): Boolean = synchronized(lock) {
        if (_active.value != 0 || _sleeping.value) false
        else { _sleeping.value = true; true }
    }

    fun wake() = synchronized(lock) { _sleeping.value = false }

    suspend fun <T> withWork(block: suspend () -> T): T {
        while (true) {
            _sleeping.first { !it }
            if (synchronized(lock) {
                if (_sleeping.value) false else { _active.value++; true }
            }) break
        }
        try { currentCoroutineContext().ensureActive(); return block() }
        finally { synchronized(lock) { _active.value-- } }
    }
}

internal object BackgroundSessionWork {
    val gate = BackgroundWorkGate()
}

/** Grace restarts when the app returns or an explicit transfer finishes; live server events
 * never count as user activity. collectLatest waits for disconnect cleanup before waking. */
internal class BackgroundSessionIdle(
    scope: CoroutineScope,
    foreground: StateFlow<Boolean>,
    private val gate: BackgroundWorkGate,
    timeoutMillis: Long = 15 * 60 * 1000L,
    onSleep: suspend () -> Unit,
    onWake: () -> Unit,
    onFailure: (Exception) -> Unit,
) {
    val isSleeping: Boolean get() = gate.isSleeping
    init {
        require(timeoutMillis > 0)
        scope.launch {
            yield() // The owner finishes constructing its reconnect state before an initial wake.
            combine(foreground, gate.active) { visible, active -> visible to active }
                .collectLatest { (visible, active) ->
                    if (visible) {
                        if (gate.isSleeping) { gate.wake(); onWake() }
                    } else if (active == 0 && !gate.isSleeping) {
                        delay(timeoutMillis)
                        if (!foreground.value && gate.trySleep()) {
                            // A foreground transition must not race a half-finished disconnect.
                            withContext(NonCancellable) {
                                try { onSleep() }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (failure: Exception) { onFailure(failure) }
                            }
                        }
                    }
                }
        }
    }
}
