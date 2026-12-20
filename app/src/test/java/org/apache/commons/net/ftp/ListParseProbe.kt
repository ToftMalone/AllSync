package org.apache.commons.net.ftp

import org.apache.commons.net.ftp.parser.UnixFTPEntryParser

/**
 * Tests seulement : analyse un listage LIST comme le fait [FTPClient] avec la configuration du client AllSync
 * (lignes illisibles gardées), par le constructeur de [FTPListParseEngine] réservé au paquet.
 */
internal fun parseUnixListing(lines: List<String>, config: FTPClientConfig): Array<FTPFile?> {
    val engine = FTPListParseEngine(UnixFTPEntryParser(), config)
    engine.readServerList(lines.joinToString("\r\n").byteInputStream(), "UTF-8")
    return engine.files
}
