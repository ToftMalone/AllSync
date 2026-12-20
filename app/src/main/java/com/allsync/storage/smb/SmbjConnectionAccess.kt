// Dans le paquet de smbj pour lire les crédits SMB disponibles (champ paquet-privé dans smbj 0.15.0).
package com.hierynomus.smbj.connection

/** Accès d'AllSync aux crédits de la connexion ; voir SmbStorageClient. */
internal object AllSyncSmbjConnection {
    /**
     * Crédits accordés par le serveur et pas encore employés. Une requête de N octets en coûte 1 + (N − 1) / 65 536 ;
     * smbj la raccourcit s'il en manque, et attend 5 s puis échoue s'il n'en reste aucun.
     */
    fun availableCredits(connection: Connection): Int = connection.sequenceWindow.available()
}
