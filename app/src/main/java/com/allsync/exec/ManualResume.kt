package com.allsync.exec

import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.db.toColumns
import com.allsync.data.model.RunFailure
import com.allsync.sync.DefaultSyncEngine
import com.allsync.sync.RunState
import kotlin.math.abs

/**
 * Synchronisation en arrière-plan coupée ou job en pause : seule une synchro lancée par l'utilisateur est reprise, et
 * seulement si elle a été interrompue il y a moins de 24 h. Plus vieille, elle repartirait par surprise (peut-être un
 * miroir qui supprime) : elle est fermée sans rien lancer.
 */
internal object ManualResume {
    private const val WINDOW_MS = DefaultSyncEngine.RESUME_WINDOW_MS

    /** Une date dans le futur (horloge changée) ne prouve rien : au-delà de la même durée, elle ne compte pas non plus. */
    fun isRecent(at: Long, now: Long): Boolean = abs(now - at) < WINDOW_MS

    /**
     * Ferme les exécutions interrompues du job trop vieilles pour être reprises ; vrai s'il en reste une à reprendre.
     *
     * L'heure de l'interruption n'est pas enregistrée (le processus a pu être tué) : on prend la dernière activité connue,
     * début de l'exécution ou dernière action, jamais plus récente que l'interruption. L'exécution fermée apparaît à cette
     * date dans l'historique (« Interrompue par le système ») ; elle ne devient pas la dernière du job : ni alerte ni notification.
     */
    suspend fun closeStale(db: AllSyncDatabase, jobId: Long, now: Long): Boolean {
        var recent = false
        for (run in db.runs().unfinished().filter { it.jobId == jobId }) {
            val lastActivity = maxOf(run.startedAt, db.runs().items(run.id).maxOfOrNull { it.updatedAt } ?: 0)
            if (isRecent(lastActivity, now)) {
                recent = true
                continue
            }
            val (kind, storage, detail) = RunFailure.Interrupted.toColumns()
            db.runs().upsert(
                run.copy(
                    state = RunState.Failed.name, endedAt = lastActivity,
                    failureKind = kind, failureStorageId = storage, failureDetail = detail,
                ),
            )
            db.runs().pruneItems(run.id)
        }
        return recent
    }
}
