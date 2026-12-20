package com.allsync.sync

/**
 * Filtres glob d'un job (docs/spec/etape2.md §5.4). Motifs relatifs à la racine du job, séparateur `/` :
 *
 * - `*` = tout sauf `/` ; `**` = n'importe quel nombre de dossiers ; `?` = un caractère sauf `/` ; `[abc]`, `[a-z]`,
 *   `[!abc]` = classes ;
 * - un motif **sans `/`** s'applique au nom, à n'importe quelle profondeur (`*.tmp`) ; avec un `/` il s'ancre à la
 *   racine (`Photos/2025/` suivi de `**`, `/Notes`) ;
 * - `/` final = dossier seulement (`.thumbnails/`, `cache/`) ; un dossier retenu ou exclu entraîne tout son contenu.
 *
 * Un fichier passe s'il correspond à au moins une inclusion (liste vide = tout) et à aucune exclusion : l'exclusion
 * gagne. Les éléments internes d'AllSync ([isInternal]) sont toujours exclus, sans être comptés comme filtrés.
 */
class GlobFilter(
    include: List<String>,
    exclude: List<String>,
    caseInsensitive: Boolean,
) {
    private val includes = include.mapNotNull { GlobPattern.parse(it, caseInsensitive) }
    private val excludes = exclude.mapNotNull { GlobPattern.parse(it, caseInsensitive) }

    /** Vrai si aucun filtre n'est défini. */
    val isEmpty: Boolean get() = includes.isEmpty() && excludes.isEmpty()

    /** [rel] (ou un de ses dossiers parents) est exclu. */
    fun isExcluded(rel: String, isDirectory: Boolean): Boolean {
        if (excludes.isEmpty()) return false
        if (excludes.any { it.matches(rel, isDirectory) }) return true
        return ancestors(rel).any { a -> excludes.any { it.matches(a, true) } }
    }

    /** [rel] (ou un de ses dossiers parents) est retenu par une inclusion (toujours vrai sans inclusion). */
    fun isIncluded(rel: String, isDirectory: Boolean): Boolean {
        if (includes.isEmpty()) return true
        if (includes.any { it.matches(rel, isDirectory) }) return true
        return ancestors(rel).any { a -> includes.any { it.matches(a, true) } }
    }

    /** L'entrée fait partie de la synchro : retenue et non exclue. */
    fun accepts(rel: String, isDirectory: Boolean): Boolean =
        !isExcluded(rel, isDirectory) && isIncluded(rel, isDirectory)

    /**
     * Le dossier [rel] doit être parcouru : il n'est pas exclu et peut contenir quelque chose de retenu par une
     * inclusion.
     */
    fun shouldDescend(rel: String): Boolean {
        if (isExcluded(rel, true)) return false
        if (includes.isEmpty()) return true
        return includes.any { it.couldMatchUnder(rel) } || ancestors(rel).any { a -> includes.any { it.matches(a, true) } }
    }

    companion object {
        /** Nom du dossier interne d'AllSync (anciennes versions), à la racine du côté écrit. */
        const val INTERNAL_DIR = ".allsync"
        const val PART_SUFFIX = ".allsync-part"
        const val SWAP_PREFIX = ".allsync-swap-"

        /** Élément interne d'AllSync, jamais synchronisé : `.allsync/`, `*.allsync-part`, `.allsync-swap-*`. */
        fun isInternal(name: String, isDirectory: Boolean): Boolean =
            (isDirectory && name == INTERNAL_DIR) || name.endsWith(PART_SUFFIX) || name.startsWith(SWAP_PREFIX)

        /** Vrai si un des éléments de [rel] est le dossier interne `.allsync`. */
        fun isInsideInternal(rel: String): Boolean = rel.split('/').any { it == INTERNAL_DIR }

        /** `a/b/c` → `a`, `a/b`. */
        internal fun ancestors(rel: String): Sequence<String> = sequence {
            var i = rel.indexOf('/')
            while (i > 0) {
                yield(rel.substring(0, i))
                i = rel.indexOf('/', i + 1)
            }
        }
    }
}

/** Un motif compilé. */
internal class GlobPattern private constructor(
    private val dirOnly: Boolean,
    private val anchored: Boolean,
    private val regex: Regex,
    private val segments: List<String>,
    private val caseInsensitive: Boolean,
) {
    fun matches(rel: String, isDirectory: Boolean): Boolean {
        if (dirOnly && !isDirectory) return false
        val target = if (anchored) rel else rel.substringAfterLast('/')
        return regex.matches(target)
    }

    /** Le motif peut correspondre à quelque chose sous le dossier [dirRel] (ou au dossier lui-même). */
    fun couldMatchUnder(dirRel: String): Boolean {
        if (!anchored) return true
        val dir = dirRel.split('/').filter { it.isNotEmpty() }
        for (i in dir.indices) {
            if (i >= segments.size) return false
            val seg = segments[i]
            if (seg.contains("**")) return true
            if (!compile(seg, caseInsensitive).matches(dir[i])) return false
        }
        return true
    }

    companion object {
        fun parse(raw: String, caseInsensitive: Boolean): GlobPattern? {
            var p = raw.trim()
            if (p.isEmpty() || p.startsWith("#")) return null
            p = p.replace('\\', '/')
            val dirOnly = p.endsWith("/")
            p = p.trimEnd('/')
            val leadingSlash = p.startsWith("/")
            p = p.trimStart('/')
            if (p.isEmpty()) return null
            val anchored = leadingSlash || p.contains('/')
            val segments = p.split('/').filter { it.isNotEmpty() }
            return GlobPattern(dirOnly, anchored, compile(p, caseInsensitive), segments, caseInsensitive)
        }

        /** Traduit un glob en expression régulière. */
        fun compile(glob: String, caseInsensitive: Boolean): Regex {
            val sb = StringBuilder()
            var i = 0
            while (i < glob.length) {
                val c = glob[i]
                when {
                    c == '*' && glob.startsWith("**", i) -> {
                        val atStart = i == 0 || glob[i - 1] == '/'
                        val next = i + 2
                        when {
                            atStart && next < glob.length && glob[next] == '/' -> {
                                sb.append("(?:.*/)?"); i = next + 1; continue
                            }
                            next >= glob.length && i > 0 && glob[i - 1] == '/' -> {
                                // « dossier/» suivi de « ** » : le dossier lui-même et tout ce qu'il contient.
                                sb.setLength(sb.length - 1) // retire le « / » déjà écrit
                                sb.append("(?:/.*)?"); i = next; continue
                            }
                            else -> {
                                sb.append(".*"); i = next; continue
                            }
                        }
                    }
                    c == '*' -> sb.append("[^/]*")
                    c == '?' -> sb.append("[^/]")
                    c == '[' -> {
                        val end = glob.indexOf(']', i + 2)
                        if (end < 0) {
                            sb.append("\\[")
                        } else {
                            var body = glob.substring(i + 1, end)
                            val negate = body.startsWith("!") || body.startsWith("^")
                            if (negate) body = body.substring(1)
                            sb.append('[')
                            if (negate) sb.append('^')
                            body.forEach { ch ->
                                if (ch == '\\' || ch == '[' || ch == ']' || ch == '&' || ch == '^') sb.append('\\')
                                sb.append(ch)
                            }
                            sb.append(']')
                            i = end + 1
                            continue
                        }
                    }
                    "\\.^$+{}()|".indexOf(c) >= 0 -> sb.append('\\').append(c)
                    else -> sb.append(c)
                }
                i++
            }
            return if (caseInsensitive) Regex(sb.toString(), RegexOption.IGNORE_CASE) else Regex(sb.toString())
        }
    }
}
