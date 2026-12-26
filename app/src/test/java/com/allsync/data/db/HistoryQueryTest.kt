package com.allsync.data.db

import android.app.Application
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class HistoryQueryTest {
    /** Une synchro réécrit sa ligne à chaque fichier : l'historique ne se relit que si une synchro terminée change. */
    @Test
    fun a_running_sync_does_not_read_the_history_again_at_each_file() = runBlocking {
        val db = AllSyncDatabase.inMemory(RuntimeEnvironment.getApplication())
        val phone = db.storages().insert(StorageEntity(type = "PHONE", name = "Téléphone", auth = "None"))
        val job = db.jobs().insert(
            JobEntity(name = "Photos", localStorageId = phone, localPath = "/A", remoteStorageId = phone, remotePath = "/B", method = "SendOnly"),
        )
        val old = db.runs().insert(RunEntity(jobId = job, trigger = "Manual", state = "Failed", startedAt = 1, endedAt = 2))
        val reads = CopyOnWriteArrayList<List<RunEntity>>()
        val observer = launch(Dispatchers.Default) { db.runs().observeHistory().collect { reads += it } }
        suspend fun read(vararg ids: Long): RunEntity? {
            withTimeout(5_000) { while (reads.lastOrNull()?.map { it.id } != ids.toList()) delay(5) }
            return reads.last().firstOrNull()
        }
        read(old)

        var run = RunEntity(jobId = job, trigger = "Manual", state = "Running", startedAt = 3)
        run = run.copy(id = db.runs().insert(run))
        repeat(5) {
            run = run.copy(sent = run.sent + 1)
            db.runs().upsert(run)
            delay(50)
        }
        assertEquals("rien de terminé : une seule lecture", 1, reads.size)

        db.runs().upsert(run.copy(state = "Success", endedAt = 4))
        assertEquals("la synchro finie arrive tout de suite", 5, read(run.id, old)!!.sent)
        db.runs().setRetryAt(run.id, 99)
        withTimeout(5_000) { while (reads.last().first().retryAt != 99L) delay(5) }
        db.runs().deleteEndedBefore(3)
        read(run.id)
        db.jobs().delete(job)
        read()
        observer.cancel()
        db.close()
    }
}
