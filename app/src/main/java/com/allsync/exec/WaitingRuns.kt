package com.allsync.exec

import android.content.Context

/**
 * Les synchros demandées par « Tout lancer » et pas encore finies (id du job → heure de la demande), écrites sur le
 * téléphone : la file ne vit qu'en mémoire et dans un job JobScheduler qu'un redémarrage efface, et une synchro jamais
 * commencée n'a aucune exécution en base. Une synchro en sort une fois finie, arrêtée ou confiée à WorkManager.
 */
internal class WaitingRuns(context: Context) {
    private val prefs = context.getSharedPreferences("allsync_waiting_runs", Context.MODE_PRIVATE)

    fun all(): Map<Long, Long> = prefs.all.entries.mapNotNull { (id, at) ->
        (id.toLongOrNull() ?: return@mapNotNull null) to (at as? Long ?: return@mapNotNull null)
    }.toMap()

    fun add(jobIds: List<Long>, at: Long) = prefs.edit().apply { jobIds.forEach { putLong(it.toString(), at) } }.apply()

    fun remove(jobId: Long) {
        val key = jobId.toString()
        if (prefs.contains(key)) prefs.edit().remove(key).apply()
    }
}
