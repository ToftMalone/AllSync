package com.allsync.data

import com.allsync.R
import com.allsync.data.model.HistoryEntry
import com.allsync.data.model.Job
import com.allsync.data.model.RunOutcome
import com.allsync.util.S
import java.time.format.DateTimeFormatter

/**
 * L'export CSV de l'Historique (Q51) : une ligne par synchro du filtre en cours, séparateur `;`, UTF-8 avec BOM (pour
 * qu'Excel lise les accents), fins de ligne CRLF.
 */
object HistoryCsv {
    private val Date = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    private val Time = DateTimeFormatter.ofPattern("HH:mm:ss")

    fun build(entries: List<HistoryEntry>, jobs: Map<Long, Job>): String {
        val header = listOf(
            R.string.csv_date, R.string.csv_time, R.string.csv_job, R.string.csv_outcome,
            R.string.csv_sent_files, R.string.csv_sent_bytes, R.string.csv_received_files, R.string.csv_received_bytes,
            R.string.csv_conflicts, R.string.csv_errors, R.string.csv_unchanged, R.string.csv_duration,
            R.string.csv_automatic, R.string.csv_deleted_files, R.string.csv_renamed_files,
        ).map { S(it) }
        val rows = entries.map { e ->
            listOf(
                e.at.format(Date),
                e.at.format(Time),
                jobs[e.jobId]?.let { plainText(it.name) } ?: S(R.string.csv_deleted_job),
                S(
                    when (e.outcome) {
                        RunOutcome.Success -> if (e.incomplete) R.string.csv_outcome_incomplete else R.string.csv_outcome_success
                        RunOutcome.Conflicts -> R.string.csv_outcome_conflicts
                        RunOutcome.Failed -> R.string.csv_outcome_failed
                    },
                ),
                e.sent.toString(), e.sentBytes.toString(), e.received.toString(), e.receivedBytes.toString(),
                e.conflicts.toString(), e.errors.toString(), e.unchanged.toString(),
                e.duration.seconds.toString(),
                S(if (e.automatic) R.string.csv_yes else R.string.csv_no),
                // À la fin : les tableaux déjà faits sur les anciennes colonnes marchent encore.
                e.removed.toString(),
                e.renamed.toString(),
            )
        }
        return "\uFEFF" + (listOf(header) + rows).joinToString("\r\n", postfix = "\r\n") { row ->
            row.joinToString(";") { cell(it) }
        }
    }

    /** Un nom de job (qui peut venir d'un fichier importé) qu'un tableur prendrait pour une formule reste du texte. */
    private fun plainText(name: String): String =
        if (name.firstOrNull() in listOf('=', '+', '-', '@', '\t', '\r')) "'$name" else name

    /** Une cellule, entre guillemets si elle contient `;`, `"` ou un saut de ligne. */
    private fun cell(value: String): String =
        if (value.any { it == ';' || it == '"' || it == '\n' || it == '\r' }) "\"" + value.replace("\"", "\"\"") + "\""
        else value
}
