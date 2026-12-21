package com.allsync.storage.webdav

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.XMLReader
import org.xml.sax.ext.LexicalHandler
import org.xml.sax.helpers.DefaultHandler
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.xml.parsers.SAXParserFactory

/** Une `<d:response>` d'une réponse 207 Multi-Status, avec les seules propriétés rendues en 2xx. */
internal data class DavResource(
    /** Adresse de l'élément, vide si le serveur n'en a pas donné. */
    val href: String,
    /** Statut global de la réponse (`<d:status>` hors propstat), null s'il n'y en a pas. */
    val status: Int? = null,
    val isCollection: Boolean = false,
    val contentLength: Long? = null,
    val lastModified: Long? = null,
    val etag: String? = null,
    val quotaAvailable: Long? = null,
    val quotaUsed: Long? = null,
    /** Statut de chaque propriété (nom local DAV), pour PROPPATCH. */
    val propStatus: Map<String, Int> = emptyMap(),
) {
    /**
     * Faux si on ne sait pas si c'est un dossier : `resourcetype` refusé ou absent. Un dossier pris pour un fichier vide
     * ferait passer tout son contenu pour supprimé. Un fichier sans `resourcetype` (404) se reconnaît à sa taille.
     */
    val kindKnown: Boolean
        get() = when (propStatus["resourcetype"]) {
            in 200..299 -> true
            null, 404 -> contentLength != null && !href.endsWith('/')
            else -> false
        }
}

/** Lecture et écriture du XML WebDAV (RFC 4918), espace de noms `DAV:` seulement. */
internal object DavXml {
    private const val DAV = "DAV:"

    const val PROPFIND_ENTRIES = """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/><d:getetag/></d:prop></d:propfind>"""

    const val PROPFIND_QUOTA = """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:quota-available-bytes/><d:quota-used-bytes/></d:prop></d:propfind>"""

    /** PROPPATCH d'une propriété `DAV:` ([name]) à la valeur [value] (texte déjà sûr : nombre ou date HTTP). */
    fun propPatch(name: String, value: String) = """<?xml version="1.0" encoding="utf-8"?>
<d:propertyupdate xmlns:d="DAV:"><d:set><d:prop><d:$name>$value</d:$name></d:prop></d:set></d:propertyupdate>"""

    /** Date HTTP (RFC 1123, « Sun, 06 Nov 1994 08:49:37 GMT ») en ms epoch, null si illisible. */
    fun parseHttpDate(s: String?): Long? {
        val t = s?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return try {
            ZonedDateTime.parse(t, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        } catch (_: Exception) {
            try {
                ZonedDateTime.parse(t).toInstant().toEpochMilli() // ISO 8601, vu chez quelques serveurs
            } catch (_: Exception) {
                null
            }
        }
    }

    fun formatHttpDate(ms: Long): String =
        DateTimeFormatter.RFC_1123_DATE_TIME.format(java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneOffset.UTC))

    /** « HTTP/1.1 200 OK » → 200. */
    private fun statusCode(line: String): Int? = line.trim().split(' ').getOrNull(1)?.toIntOrNull()

    /** Taille maximale d'une réponse, une fois décompressée : de quoi lister plus de 100 000 fichiers par dossier. */
    private const val MAX_BYTES = 64L * 1024 * 1024
    private const val MAX_RESPONSES = 200_000
    private const val MAX_TEXT = 64 * 1024
    private const val MAX_PROPS = 1_000
    private const val MAX_DEPTH = 100

    /**
     * Lit une réponse 207. Un serveur hostile ne doit pas pouvoir épuiser la mémoire : taille, nombre d'éléments et
     * longueur des textes sont bornés, et toute DTD est refusée (donc aussi les entités qui se déploient).
     */
    fun parseMultiStatus(input: InputStream, maxBytes: Long = MAX_BYTES, reader: XMLReader = newReader()): List<DavResource> {
        val handler = Handler()
        reader.contentHandler = handler
        reader.errorHandler = handler
        reader.entityResolver = handler
        // L'analyseur d'Android ignore `disallow-doctype-decl` : c'est `startDTD` qui refuse la DTD.
        reader.setProperty("http://xml.org/sax/properties/lexical-handler", handler)
        reader.parse(InputSource(LimitedInputStream(input, maxBytes)))
        return handler.result
    }

    private fun newReader(): XMLReader {
        val factory = SAXParserFactory.newInstance().apply { isNamespaceAware = true }
        // Pas de DTD ni d'entités externes (XXE).
        for ((feature, value) in listOf(
            "http://apache.org/xml/features/disallow-doctype-decl" to true,
            "http://xml.org/sax/features/external-general-entities" to false,
            "http://xml.org/sax/features/external-parameter-entities" to false,
        )) {
            try {
                factory.setFeature(feature, value)
            } catch (_: Exception) {
            }
        }
        return factory.newSAXParser().xmlReader
    }

    private class LimitedInputStream(input: InputStream, private var left: Long) : FilterInputStream(input) {
        private fun count(n: Int): Int {
            if (n > 0) left -= n
            if (left < 0) throw IOException("Réponse WebDAV trop longue")
            return n
        }

        override fun read(): Int = super.read().also { if (it >= 0) count(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int = count(super.read(b, off, len))
    }

    private class Handler : DefaultHandler(), LexicalHandler {
        val result = mutableListOf<DavResource>()
        private val text = StringBuilder()
        private val stack = ArrayDeque<String>()

        // Réponse en cours.
        private var href: String? = null
        private var status: Int? = null
        private var accepted = DavResource("")
        private val propStatus = mutableMapOf<String, Int>()

        // Propstat en cours.
        private var psStatus: Int? = null
        private var psCollection = false
        private val psValues = mutableMapOf<String, String>()
        private val psNames = mutableListOf<String>()

        override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
            val name = if (uri == DAV) localName.orEmpty() else "{${uri.orEmpty()}}${localName.orEmpty()}"
            text.setLength(0)
            val inProp = stack.lastOrNull() == "prop"
            stack.addLast(name)
            if (stack.size > MAX_DEPTH) throw SAXException("trop de niveaux")
            when {
                name == "response" -> {
                    href = null; status = null; accepted = DavResource(""); propStatus.clear()
                }
                name == "propstat" -> {
                    psStatus = null; psCollection = false; psValues.clear(); psNames.clear()
                }
                name == "collection" && stack.getOrNull(stack.size - 2) == "resourcetype" -> psCollection = true
                inProp -> {
                    psNames += name
                    if (psNames.size + propStatus.size > MAX_PROPS) throw SAXException("trop de propriétés")
                }
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (text.length + length > MAX_TEXT) throw SAXException("texte trop long")
            text.appendRange(ch, start, start + length)
        }

        override fun endElement(uri: String?, localName: String?, qName: String?) {
            val name = stack.removeLastOrNull() ?: return
            val parent = stack.lastOrNull()
            val value = text.toString().trim()
            when {
                name == "href" && parent == "response" -> href = value
                name == "status" && parent == "response" -> status = statusCode(value)
                name == "status" && parent == "propstat" -> psStatus = statusCode(value)
                parent == "prop" -> psValues[name] = value
                name == "propstat" -> {
                    val code = psStatus ?: 200
                    psNames.forEach { propStatus[it] = code }
                    if (code in 200..299) {
                        accepted = accepted.copy(
                            isCollection = accepted.isCollection || psCollection,
                            contentLength = psValues["getcontentlength"]?.toLongOrNull() ?: accepted.contentLength,
                            lastModified = parseHttpDate(psValues["getlastmodified"]) ?: accepted.lastModified,
                            etag = psValues["getetag"]?.takeIf { it.isNotEmpty() } ?: accepted.etag,
                            quotaAvailable = psValues["quota-available-bytes"]?.toLongOrNull() ?: accepted.quotaAvailable,
                            quotaUsed = psValues["quota-used-bytes"]?.toLongOrNull() ?: accepted.quotaUsed,
                        )
                    }
                }
                name == "response" -> {
                    if (result.size >= MAX_RESPONSES) throw SAXException("trop d'éléments")
                    // Sans `<href>` : gardé avec une adresse vide, pour que la liste ne passe pas pour complète.
                    result += accepted.copy(href = href.orEmpty(), status = status, propStatus = propStatus.toMap())
                }
            }
            text.setLength(0)
        }

        override fun startDTD(name: String?, publicId: String?, systemId: String?) = throw SAXException("DTD refusée")
        override fun endDTD() {}
        override fun startEntity(name: String?) {}
        override fun endEntity(name: String?) {}
        override fun startCDATA() {}
        override fun endCDATA() {}
        override fun comment(ch: CharArray?, start: Int, length: Int) {}
    }
}
