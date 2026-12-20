package com.allsync.sync

import com.allsync.data.db.AllSyncDatabase
import com.allsync.storage.StorageClientFactory
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException

/**
 * Le moteur de l'app (lot C, docs/spec/etape2.md §5). Signature du constructeur figée (AppContainer).
 *
 * @param db jobs, stockages, état de la dernière synchro, exécutions, conflits.
 * @param clients ouvre un client par côté (deux clients distincts même si les deux côtés sont le même stockage).
 * @param clock heure courante en ms epoch (figée dans les tests).
 */
class DefaultSyncEngine(
    private val db: AllSyncDatabase,
    private val clients: StorageClientFactory,
    private val clock: () -> Long = System::currentTimeMillis,
) : SyncEngine {
    override suspend fun analyze(jobId: Long, listener: SyncListener): SyncPlan =
        throw StorageException(StorageError.Unsupported("moteur : lot C"))

    override suspend fun run(request: SyncRequest, control: RunControl, listener: SyncListener): SyncOutcome =
        throw StorageException(StorageError.Unsupported("moteur : lot C"))
}
