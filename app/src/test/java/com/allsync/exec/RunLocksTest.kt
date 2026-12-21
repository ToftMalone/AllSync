package com.allsync.exec

import android.app.Application
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowPowerManager

/** Verrous de veille et Wi-Fi d'une synchro : pris pendant, toujours rendus après. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RunLocksTest {
    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
    }

    private fun RunLocks.allHeld(): Boolean {
        val (wake, wifi) = locksForTest()
        return wake?.isHeld == true && wifi.size == 2 && wifi.all { it.isHeld }
    }

    private fun RunLocks.noneHeld(): Boolean {
        val (wake, wifi) = locksForTest()
        return wake?.isHeld != true && wifi.none { it.isHeld }
    }

    @Test
    fun held_during_the_run_and_released_after() = runBlocking {
        val locks = RunLocks()
        val result = locks.holding(app) {
            assertTrue(locks.allHeld())
            val wake = ShadowPowerManager.getLatestWakeLock()
            assertNotNull(wake)
            assertTrue(wake === locks.locksForTest().first)
            assertEquals("AllSync:sync", shadowOf(wake).tag)
            42
        }
        assertEquals(42, result)
        assertTrue(locks.noneHeld())
        assertEquals(0, locks.holderCount)
    }

    @Test
    fun released_when_the_run_fails() = runBlocking {
        val locks = RunLocks()
        try {
            locks.holding(app) { error("panne") }
            fail()
        } catch (e: IllegalStateException) {
            assertEquals("panne", e.message)
        }
        assertTrue(locks.noneHeld())
        assertEquals(0, locks.holderCount)
    }

    @Test
    fun released_when_the_run_is_cancelled() = runBlocking {
        val locks = RunLocks()
        val inside = CompletableDeferred<Unit>()
        val run = async(Dispatchers.Default) {
            locks.holding(app) {
                inside.complete(Unit)
                awaitCancellation()
            }
        }
        withTimeout(5_000) { inside.await() }
        assertTrue(locks.allHeld())
        run.cancel()
        try {
            run.await()
            fail()
        } catch (_: CancellationException) {
        }
        assertTrue(locks.noneHeld())
        assertEquals(0, locks.holderCount)
    }

    @Test
    fun a_pause_gives_them_back_until_the_sync_resumes() = runBlocking {
        val locks = RunLocks(pauseGraceMs = 50)
        val paused = MutableStateFlow(false)
        val end = CompletableDeferred<Unit>()
        val run = async(Dispatchers.Default) { locks.holding(app, paused) { end.await() } }
        suspend fun waitFor(count: Int) = withTimeout(5_000) { while (locks.holderCount != count) delay(5) }
        waitFor(1)
        paused.value = true
        waitFor(0)
        assertTrue(locks.noneHeld())
        paused.value = false
        waitFor(1)
        assertTrue(locks.allHeld())
        // Arrêtée pendant une pause : rien n'est rendu deux fois (une autre synchro garde les siens).
        locks.acquire(app)
        paused.value = true
        waitFor(1)
        end.complete(Unit)
        withTimeout(5_000) { run.await() }
        assertEquals(1, locks.holderCount)
        assertTrue(locks.allHeld())
        locks.release()
    }

    @Test
    fun shared_by_concurrent_runs_until_the_last_one_ends() = runBlocking {
        val locks = RunLocks()
        val endFirst = CompletableDeferred<Unit>()
        val endSecond = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val first = async(Dispatchers.Default) { locks.holding(app) { started.complete(Unit); endFirst.await() } }
        withTimeout(5_000) { started.await() }
        val secondStarted = CompletableDeferred<Unit>()
        val second = async(Dispatchers.Default) { locks.holding(app) { secondStarted.complete(Unit); endSecond.await() } }
        withTimeout(5_000) { secondStarted.await() }
        assertEquals(2, locks.holderCount)
        endFirst.complete(Unit)
        withTimeout(5_000) { first.await() }
        assertTrue(locks.allHeld())
        endSecond.complete(Unit)
        withTimeout(5_000) { second.await() }
        assertTrue(locks.noneHeld())
        assertEquals(0, locks.holderCount)
    }

    @Test
    fun safety_timeout_releases_everything_and_a_refresh_takes_them_back() {
        val locks = RunLocks(timeoutMs = 60_000, refreshMs = 3_600_000)
        locks.acquire(app)
        assertTrue(locks.allHeld())
        ShadowLooper.idleMainLooper(30, TimeUnit.SECONDS)
        assertTrue(locks.allHeld())
        // Un rafraîchissement repousse l'échéance…
        locks.refresh()
        ShadowLooper.idleMainLooper(45, TimeUnit.SECONDS)
        assertTrue(locks.allHeld())
        // … sans nouvelle, tout est rendu.
        ShadowLooper.idleMainLooper(61, TimeUnit.SECONDS)
        assertFalse(locks.allHeld())
        assertFalse(locks.locksForTest().second.any { it.isHeld })
        // La synchro tourne encore : le rafraîchissement suivant reprend les verrous.
        locks.refresh()
        assertTrue(locks.allHeld())
        locks.release()
        assertTrue(locks.noneHeld())
        // Un rendu de trop ne casse rien.
        locks.release()
        assertEquals(0, locks.holderCount)
    }
}
