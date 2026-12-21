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

        /**
         * Élément interne d'AllSync, jamais synchronisé : `.allsync` (dossier ou fichier), `*.allsync-part`,
         * `.allsync-swap-*`. Sans tenir compte de la casse : pour le téléphone, `.AllSync` venu d'un serveur est le même
         * dossier que `.allsync`.
         */
        fun isInternal(name: String): Boolean = name.equals(INTERNAL_DIR, ignoreCase = true) ||
            name.endsWith(PART_SUFFIX, ignoreCase = true) || name.startsWith(SWAP_PREFIX, ignoreCase = true)

        /** Vrai si un des éléments de [rel] est le dossier interne `.allsync`. */
        fun isInsideInternal(rel: String): Boolean = rel.split('/').any { it.equals(INTERNAL_DIR, ignoreCase = true) }

        private val MEDIA_STORE = Regex("""\.(pending|trashed)-\d+-.+""", RegexOption.IGNORE_CASE)

        /**
         * Nom donné par Android à une photo mise à la corbeille de la galerie (`.trashed-<échéance>-IMG.jpg`) ou à un
         * fichier encore en cours d'écriture (`.pending-<échéance>-film.mp4`) : jamais synchronisé, d'aucun côté.
         */
        fun isMediaStoreHidden(name: String): Boolean = MEDIA_STORE.matches(name)

        /** Vrai si [rel] passe par un élément que le parcours saute toujours, quels que soient les filtres du job. */
        fun isAlwaysSkipped(rel: String): Boolean = rel.split('/').any { isInternal(it) || isMediaStoreHidden(it) }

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
    private val matcher: GlobMatcher,
    /** Un motif par dossier du chemin (motifs ancrés) ; null = « ** », qui peut couvrir n'importe quoi. */
    private val segments: List<GlobMatcher?>,
) {
    fun matches(rel: String, isDirectory: Boolean): Boolean {
        if (dirOnly && !isDirectory) return false
        val target = if (anchored) rel else rel.substringAfterLast('/')
        return matcher.matches(target)
    }

    /** Le motif peut correspondre à quelque chose sous le dossier [dirRel] (ou au dossier lui-même). */
    fun couldMatchUnder(dirRel: String): Boolean {
        if (!anchored) return true
        val dir = dirRel.split('/').filter { it.isNotEmpty() }
        for (i in dir.indices) {
            if (i >= segments.size) return false
            val seg = segments[i] ?: return true
            if (!seg.matches(dir[i])) return false
        }
        return true
    }

    companion object {
        /** null seulement pour un motif vide : tout autre motif filtre quelque chose, `#recycle/` compris. */
        fun parse(raw: String, caseInsensitive: Boolean): GlobPattern? {
            var p = raw.trim()
            if (p.isEmpty()) return null
            p = p.replace('\\', '/')
            val dirOnly = p.endsWith("/")
            p = p.trimEnd('/')
            val leadingSlash = p.startsWith("/")
            p = p.trimStart('/')
            if (p.isEmpty()) return null
            val anchored = leadingSlash || p.contains('/')
            val segments = p.split('/').filter { it.isNotEmpty() }
                .map { if (it.contains("**")) null else GlobMatcher(it, caseInsensitive) }
            return GlobPattern(dirOnly, anchored, GlobMatcher(p, caseInsensitive), segments)
        }
    }
}

/**
 * Compare un texte entier à un glob, sans expression régulière : tout motif saisi est valable, et le temps de calcul est
 * borné (longueur du motif × longueur du texte) quel que soit le nombre d'étoiles. Une classe vide (`[!]`) ou à
 * l'envers (`[2019-05]`, où `9-0` ne veut rien dire) est prise telle quelle, comme du texte : « Album [2019-05] »
 * désigne donc le dossier de ce nom.
 */
internal class GlobMatcher(glob: String, private val caseInsensitive: Boolean) {
    private sealed interface Token {
        class Literal(val char: Int) : Token
        class OneOf(val ranges: List<IntRange>, val negate: Boolean) : Token

        /** `?` */
        data object Any : Token

        /** `*` : une suite sans `/`. */
        data object Star : Token

        /** `**` accolé à autre chose : une suite quelconque. */
        data object Deep : Token

        /** `**` suivi de `/` en début de segment : aucun, un ou plusieurs dossiers. */
        data object Folders : Token

        /** `/` puis `**` en fin de motif : le dossier lui-même ou tout ce qu'il contient. */
        data object Below : Token
    }

    private val tokens: List<Token> = parse(glob)

    fun matches(text: String): Boolean {
        val s = text.codePoints().toArray()
        // reach[k] : le début du motif peut couvrir exactement les k premiers caractères.
        var reach = BooleanArray(s.size + 1).also { it[0] = true }
        for (t in tokens) {
            val next = BooleanArray(s.size + 1)
            var open = false
            var any = false
            for (k in 0..s.size) {
                when (t) {
                    is Token.Literal, is Token.OneOf, Token.Any -> next[k] = k > 0 && reach[k - 1] && accepts(t, s[k - 1])
                    Token.Star -> {
                        if (k > 0 && s[k - 1] == SLASH) open = false
                        open = open || reach[k]
                        next[k] = open
                    }
                    Token.Deep -> {
                        open = open || reach[k]
                        next[k] = open
                    }
                    Token.Folders -> {
                        next[k] = reach[k] || (open && s[k - 1] == SLASH)
                        open = open || reach[k]
                    }
                    Token.Below -> {
                        open = open || (k > 0 && reach[k - 1] && s[k - 1] == SLASH)
                        next[k] = reach[k] || open
                    }
                }
                any = any || next[k]
            }
            if (!any) return false
            reach = next
        }
        return reach[s.size]
    }

    private fun accepts(t: Token, c: Int): Boolean = when (t) {
        is Token.Literal -> t.char == c || (caseInsensitive && fold(t.char) == fold(c))
        is Token.OneOf -> t.negate != t.ranges.any { r ->
            c in r || (caseInsensitive && (Character.toLowerCase(c) in r || Character.toUpperCase(c) in r))
        }
        else -> c != SLASH
    }

    private fun fold(c: Int) = Character.toLowerCase(Character.toUpperCase(c))

    private fun parse(text: String): List<Token> {
        val g = text.codePoints().toArray()
        val out = ArrayList<Token>()
        var i = 0
        while (i < g.size) {
            val c = g[i]
            if (c == STAR && i + 1 < g.size && g[i + 1] == STAR) {
                val next = i + 2
                when {
                    (i == 0 || g[i - 1] == SLASH) && next < g.size && g[next] == SLASH -> {
                        out += Token.Folders
                        i = next + 1
                    }
                    next >= g.size && i > 0 && g[i - 1] == SLASH -> {
                        // Le « / » qui précède fait partie de ce qui est facultatif (il peut déjà être dans un « **/ »).
                        if ((out.lastOrNull() as? Token.Literal)?.char == SLASH) {
                            out.removeAt(out.lastIndex)
                            out += Token.Below
                        } else {
                            out += Token.Deep
                        }
                        i = next
                    }
                    else -> {
                        out += Token.Deep
                        i = next
                    }
                }
                continue
            }
            if (c == OPEN) {
                val end = (i + 2 until g.size).firstOrNull { g[it] == CLOSE }
                val body = end?.let { oneOf(g.copyOfRange(i + 1, it)) }
                if (body != null) {
                    out += body
                    i = end + 1
                    continue
                }
                if (end != null) {
                    // Classe qui ne veut rien dire : crochets et contenu pris comme du texte.
                    for (k in i..end) out += Token.Literal(g[k])
                    i = end + 1
                    continue
                }
            }
            out += when (c) {
                STAR -> Token.Star
                QUESTION -> Token.Any
                else -> Token.Literal(c)
            }
            i++
        }
        return out
    }

    /** Le contenu d'une classe `[…]`, ou null s'il est vide ou contient un intervalle à l'envers. */
    private fun oneOf(body: IntArray): Token.OneOf? {
        val negate = body.isNotEmpty() && (body[0] == '!'.code || body[0] == '^'.code)
        var i = if (negate) 1 else 0
        if (i >= body.size) return null
        val ranges = ArrayList<IntRange>()
        while (i < body.size) {
            if (i + 2 < body.size && body[i + 1] == '-'.code) {
                if (body[i] > body[i + 2]) return null
                ranges += body[i]..body[i + 2]
                i += 3
            } else {
                ranges += body[i]..body[i]
                i++
            }
        }
        return Token.OneOf(ranges, negate)
    }

    private companion object {
        const val SLASH = '/'.code
        const val STAR = '*'.code
        const val QUESTION = '?'.code
        const val OPEN = '['.code
        const val CLOSE = ']'.code
    }
}
