package com.allsync.data

import com.allsync.data.model.Analysis
import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.DiscoveredDevice
import com.allsync.data.model.FinishedRun
import com.allsync.data.model.FolderEntry
import com.allsync.data.model.HistoryEntry
import com.allsync.data.model.Job
import com.allsync.data.model.Storage
import com.allsync.data.model.SyncRun
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Les données d'AllSync : stockages, jobs, historique, synchros en cours. À l'étape 1, seule l'implémentation
 * [com.allsync.data.fake.FakeRepository] existe (valeurs des maquettes) ; le vrai moteur la remplacera.
 */
interface AllSyncRepository {
    val storages: StateFlow<List<Storage>>
    val jobs: StateFlow<List<Job>>

    /** Historique, le plus récent en premier. */
    val history: StateFlow<List<HistoryEntry>>

    /** Nombre de synchros du mois en cours (« 126 synchros en décembre »). */
    val runsThisMonth: StateFlow<Int>

    /** Synchros en cours, par id de job. */
    val runs: StateFlow<Map<Long, SyncRun>>

    /** Émis quand une synchro se termine (la navigation remplace alors Synchro en cours par Synchro terminée). */
    val finishedRuns: SharedFlow<FinishedRun>

    /** Dernière analyse de chaque job, par id de job (voir [analyze]). */
    val analyses: StateFlow<Map<Long, Analysis>>

    fun storage(id: Long): Storage?
    fun job(id: Long): Job?
    fun historyEntry(runId: Long): HistoryEntry?

    /** Ajoute (id 0) ou remplace un stockage ; renvoie son id. */
    fun saveStorage(storage: Storage): Long
    fun deleteStorage(id: Long)

    /** Ajoute (id 0) ou remplace un job ; renvoie son id. */
    fun saveJob(job: Job): Long
    fun deleteJob(id: Long)

    /** Lance l'analyse du job ; le résultat arrive dans [analyses]. */
    fun analyze(jobId: Long)

    /** Tranche un conflit de l'analyse du job (null = « À trancher » à nouveau). */
    fun resolveConflict(jobId: Long, conflictId: Long, choice: ConflictChoice?)

    /** Lance une synchro (sans effet si elle tourne déjà) ; renvoie l'id de l'exécution. */
    fun startSync(jobId: Long): Long
    fun pauseSync(jobId: Long)
    fun resumeSync(jobId: Long)

    /** Arrête la synchro sans l'enregistrer comme terminée. */
    fun stopSync(jobId: Long)

    /** « Tout lancer » : lance tous les jobs qui ne tournent pas. */
    fun startAll()

    /** Contenu d'un dossier d'un stockage, dossiers d'abord, par ordre alphabétique. */
    suspend fun listFolder(storageId: Long, path: String): List<FolderEntry>

    /** Appareils trouvés sur le réseau local, au fil de la recherche. */
    fun discoverDevices(): Flow<List<DiscoveredDevice>>
}
