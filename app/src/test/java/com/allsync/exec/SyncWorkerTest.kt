package com.allsync.exec

import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.allsync.AllSyncApplication
import com.allsync.data.db.JobEntity
import com.allsync.data.db.StorageEntity
import com.allsync.data.model.RunTrigger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Un passage WorkManager qui trouve son job déjà en cours (synchro manuelle, ou celle qu'on vient d'interrompre). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = AllSyncApplication::class)
class SyncWorkerTest {
    private lateinit var app: AllSyncApplication
    private var jobId = 0L

    @Before
    fun setUp() = runBlocking {
        app = RuntimeEnvironment.getApplication() as AllSyncApplication
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val db = app.container.database
        val phone = db.storages().insert(StorageEntity(type = "PHONE", name = "Téléphone", auth = "None"))
        jobId = db.jobs().insert(
            JobEntity(
                name = "Photos", sourceStorageId = phone, sourcePath = "/DCIM", destinationStorageId = phone,
                destinationPath = "/Copie", mode = "Sauvegarde", onNewFile = true, scheduled = false,
            ),
        )
        app.container.registry.tryStart(jobId)!!
        Unit
    }

    @After
    fun tearDown() {
        app.container.registry.finish(jobId, null)
        app.container.database.close()
    }

    private fun worker(trigger: RunTrigger, slot: Int = 0) = TestListenableWorkerBuilder<SyncWorker>(app)
        .setInputData(SyncWorker.input(jobId, trigger, slot))
        .build()

    private fun infos(name: String) = WorkManager.getInstance(app).getWorkInfosForUniqueWork(name).get()

    @Test
    fun a_resume_that_finds_the_job_still_running_tries_again_later() = runBlocking {
        assertEquals(ListenableWorker.Result.retry(), worker(RunTrigger.Resume).doWork())
    }

    @Test
    fun a_new_file_pass_keeps_watching_and_catches_up_when_the_job_is_busy() = runBlocking {
        assertEquals(ListenableWorker.Result.success(), worker(RunTrigger.NewFile, slot = 0).doWork())
        // L'autre créneau observe déjà les médias suivants…
        assertTrue(infos(WorkSyncScheduler.newFileName(jobId, 1)).single().state == WorkInfo.State.ENQUEUED)
        // … et ceux qui ont déclenché ce passage seront pris par un rattrapage.
        assertTrue(infos(WorkSyncScheduler.catchUpName(jobId)).single().state == WorkInfo.State.ENQUEUED)
        // Le rattrapage lui-même réessaie tant que le job tourne.
        assertEquals(ListenableWorker.Result.retry(), worker(RunTrigger.NewFile, slot = SyncWorker.CATCH_UP_SLOT).doWork())
    }
}
