package dev.tuckcue.app

import dev.tuckcue.app.ui.SharedGrants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SharedGrantsTest {
    /** Stands in for ContentResolver's persisted grants: one per URI, however many imports use it. */
    private class FakeResolver {
        val granted: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
        val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val refused = mutableSetOf<String>()
        @Volatile var onRelease: (String) -> Unit = {}

        fun take(uri: String) {
            if (uri in refused) throw SecurityException("no grant")
            log += "take $uri"
            granted += uri
        }

        fun release(uri: String) {
            log += "release $uri"
            onRelease(uri)
            granted -= uri
        }
    }

    private val resolver = FakeResolver()
    private val grants = SharedGrants(resolver::take, resolver::release)

    @Test
    fun anOlderImportReleasingCannotDropTheGrantANewerOneJustTook() {
        grants.acquire(listOf("u"))
        val releasing = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        resolver.onRelease = { releasing.countDown(); proceed.await(5, TimeUnit.SECONDS) }
        // The older import has dropped its last reference and is inside the platform release call.
        val older = thread { grants.release(listOf("u")) }
        assertTrue(releasing.await(5, TimeUnit.SECONDS))
        resolver.onRelease = {}
        var held = emptyList<String>()
        val newer = thread { held = grants.acquire(listOf("u")) }
        // Gives an unsynchronised acquire time to finish before the older release completes.
        newer.join(500)
        proceed.countDown()
        older.join()
        newer.join()
        assertEquals(listOf("u"), held)
        assertTrue("the newer import lost its grant: ${resolver.log}", "u" in resolver.granted)
        grants.release(held)
        assertTrue("u" !in resolver.granted)
    }

    @Test
    fun aGrantIsTakenByTheFirstUserAndReleasedOnceByTheLast() {
        assertEquals(listOf("a", "b"), grants.acquire(listOf("a", "b", "a")))
        assertEquals(listOf("b", "c"), grants.acquire(listOf("b", "c")))
        grants.release(listOf("a", "b"))
        assertEquals(setOf("b", "c"), resolver.granted)
        grants.release(listOf("b", "c"))
        assertEquals(emptySet<String>(), resolver.granted)
        assertEquals(listOf("take a", "take b", "take c", "release a", "release b", "release c"), resolver.log)
    }

    @Test
    fun aRefusedGrantIsNotHeldOrReleased() {
        resolver.refused += "x"
        assertEquals(listOf("y"), grants.acquire(listOf("x", "y")))
        grants.release(listOf("y"))
        // Releasing what nobody holds does nothing.
        grants.release(listOf("x", "y"))
        assertEquals(listOf("take y", "release y"), resolver.log)
    }

    @Test
    fun aFailedReleaseDoesNotStopTheOthersOrTheNextImport() {
        grants.acquire(listOf("a", "b"))
        resolver.onRelease = { if (it == "a") throw SecurityException("gone") }
        grants.release(listOf("a", "b"))
        assertEquals(setOf("a"), resolver.granted)
        resolver.onRelease = {}
        assertEquals(listOf("a"), grants.acquire(listOf("a")))
        assertEquals(listOf("take a", "take b", "release a", "release b", "take a"), resolver.log)
    }
}
