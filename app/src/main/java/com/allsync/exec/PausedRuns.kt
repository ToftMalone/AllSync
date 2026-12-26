package com.allsync.exec

import android.content.Context

/** Les jobs dont l'utilisateur a mis la synchro en pause : [RunRegistry] les relit au démarrage du processus. */
interface PausedJobs {
    fun all(): Set<Long>
    fun add(jobId: Long)
    fun remove(jobId: Long)

    /** Rien n'est gardé d'un processus à l'autre (tests). */
    object InMemory : PausedJobs {
        override fun all(): Set<Long> = emptySet()
        override fun add(jobId: Long) {}
        override fun remove(jobId: Long) {}
    }
}

/** Écrits sur le téléphone : la pause doit tenir quand Android arrête l'app ou que le téléphone redémarre. */
internal class PausedRuns(context: Context) : PausedJobs {
    private val prefs = context.getSharedPreferences("allsync_paused_runs", Context.MODE_PRIVATE)

    override fun all(): Set<Long> = prefs.all.keys.mapNotNull { it.toLongOrNull() }.toSet()

    override fun add(jobId: Long) = prefs.edit().putBoolean(jobId.toString(), true).apply()

    override fun remove(jobId: Long) = prefs.edit().remove(jobId.toString()).apply()
}
