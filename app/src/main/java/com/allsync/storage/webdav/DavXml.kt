package com.allsync.storage.webdav

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.InputStream
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.xml.parsers.SAXParserFactory

/** Une `<d:response>` d'une réponse 207 Multi-Status, avec les seules propriétés rendues en 2xx. */
internal data class DavResource(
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
)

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

    fun parseMultiStatus(input: InputStream): List<DavResource> {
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
        val handler = Handler()
        factory.newSAXParser().parse(InputSource(input), handler)
        return handler.result
    }

    private class Handler : DefaultHandler() {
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
            when {
                name == "response" -> {
                    href = null; status = null; accepted = DavResource(""); propStatus.clear()
                }
                name == "propstat" -> {
                    psStatus = null; psCollection = false; psValues.clear(); psNames.clear()
                }
                name == "collection" && stack.getOrNull(stack.size - 2) == "resourcetype" -> psCollection = true
                inProp -> psNames += name
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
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
                name == "response" -> href?.let {
                    result += accepted.copy(href = it, status = status, propStatus = propStatus.toMap())
                }
            }
            text.setLength(0)
        }
    }
}
