package com.allsync.storage

import kotlinx.coroutines.Job
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Surveille un appel bloquant qui attend le serveur sans délai, où l'arrêt demandé par l'utilisateur ne ferait rien :
 *
 * - SFTP (opération ou flux de lecture) : jsch attend les réponses pour toujours, même celles d'un serveur dont le démon
 *   SSH répond encore aux keep-alive mais dont le processus SFTP est figé (disque en panne) ;
 * - envoi FTP : une écriture attend sans limite un serveur qui ne lit plus.
 *
 * [kill] coupe alors la connexion depuis un autre fil, ce qui débloque l'appel.
 *
 * Seul le temps passé à attendre **le serveur, sans aucun progrès** compte : [idle] pendant qu'un envoi lit sa source
 * (fichier local lent, pause), [waiting] à chaque progrès.
 */
internal class ServerWatch(
    private val job: Job?,
    private val limitMs: Long,
    private val stopGraceMs: Long,
    private val kill: () -> Unit,
) : AutoCloseable {
    enum class Cut { Timeout, Stopped }

    /** Pourquoi la connexion a été coupée par la surveillance ; null si elle ne l'a pas été. */
    @Volatile var cut: Cut? = null
        private set

    /** Échéance (nanoTime) de l'attente en cours ; sans objet si [armed] est faux. */
    @Volatile private var deadline = 0L
    @Volatile private var armed = false
    private var stopDeadline: Long? = null

    private val ticker: ScheduledFuture<*> =
        minOf(TICK_MS, limitMs, stopGraceMs).coerceAtLeast(1).let { timer.scheduleWithFixedDelay(::check, it, it, TimeUnit.MILLISECONDS) }

    /** On attend le serveur à partir de maintenant ; [factor] : plus longtemps quand plusieurs Mio sont encore en vol. */
    fun waiting(factor: Int = 1) {
        deadline = System.nanoTime() + limitMs * factor * 1_000_000
        armed = true
    }

    /** On n'attend plus le serveur. */
    fun idle() {
        armed = false
    }

    /** L'arrêt a été demandé : inutile de se reconnecter pour rejouer l'opération. */
    val stopped: Boolean get() = job?.isCancelled == true

    private fun check() {
        val now = System.nanoTime()
        // `isCancelled` et non `!isActive` : un flux peut survivre à la coroutine, terminée normalement, qui l'a ouvert.
        // Sous NonCancellable (remise en place d'un fichier), jamais vrai : ces opérations-là vont au bout.
        val stop = stopDeadline ?: if (stopped) (now + stopGraceMs * 1_000_000).also { stopDeadline = it } else null
        if (!armed) return
        val reason = when {
            stop != null && now - stop >= 0 -> Cut.Stopped
            now - deadline >= 0 -> Cut.Timeout
            else -> return
        }
        cut = reason
        armed = false
        ticker.cancel(false)
        // Sur un fil à part : fermer une session peut elle-même attendre le réseau.
        thread(isDaemon = true, name = "allsync-coupure") { runCatching(kill) }
    }

    override fun close() {
        armed = false
        ticker.cancel(false)
    }

    private companion object {
        const val TICK_MS = 1_000L

        /** Un seul fil pour toutes les connexions, au repos quand rien n'est en cours. */
        val timer = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "allsync-veille").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }
    }
}
