package dev.tuckcue.app

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.CoroutineContext

/**
 * A dispatcher the test drives. While holding, work waits here; a queued task also marks the point
 * where a coroutine has finished a suspending call and not yet acted on it.
 */
class Stepper : CoroutineDispatcher() {
    private val held = mutableListOf<Pair<CoroutineContext, Runnable>>()
    private val serial = Dispatchers.Default.limitedParallelism(1)

    @Volatile
    var holding = false

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        synchronized(held) {
            if (holding) {
                held.add(context to block)
                return
            }
        }
        serial.dispatch(context, block)
    }

    val queued: Int get() = synchronized(held) { held.size }

    /** Runs the oldest held task, keeping whatever it dispatches next. */
    fun step() {
        val (context, block) = synchronized(held) { held.removeAt(0) }
        serial.dispatch(context, block)
    }

    /** Lets everything go, newest first if [reversed], which is an order a thread pool may also choose. */
    fun release(reversed: Boolean = false) {
        val tasks = synchronized(held) {
            holding = false
            held.toList().also { held.clear() }
        }
        (if (reversed) tasks.asReversed() else tasks).forEach { (context, block) -> serial.dispatch(context, block) }
    }
}
