package dev.tuckcue.app.network

import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Approval was withdrawn before the first byte: nothing was sent. */
class WithdrawnException : IOException("Withdrawn before sending")

/**
 * The last word on whether one request may still be sent. Every sender puts one in the coroutine
 * context (or on the OkHttp request); the transport runs it once connected, before the first byte.
 * [allowed] reads everything again, inside a database write transaction so that no change can commit
 * half way through it.
 */
class SendCheck(private val allowed: suspend () -> Boolean) : AbstractCoroutineContextElement(Key) {
    /** True once bytes may have left, so what was set aside for the request stays counted. */
    @Volatile var started = false
        private set

    /**
     * Calls [attempt] after a fresh check. It must call `begin` on the sending thread immediately before
     * the first byte, and return null without sending if that is false: something changed since the check.
     */
    suspend fun <T : Any> send(attempt: suspend (begin: () -> Boolean) -> T?): T {
        repeat(ATTEMPTS) {
            val seen = changes.get()
            if (!allowed()) throw WithdrawnException()
            attempt { (changes.get() == seen).also { if (it) started = true } }?.let { return it }
        }
        throw WithdrawnException()
    }

    companion object Key : CoroutineContext.Key<SendCheck> {
        private const val ATTEMPTS = 5
        private val changes = AtomicLong()

        /** Call after any change that can withdraw an approval: a setting, a key, privacy, an item, a queue. */
        fun changed() {
            changes.incrementAndGet()
        }
    }
}
