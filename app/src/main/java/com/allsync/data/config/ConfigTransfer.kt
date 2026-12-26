package com.allsync.data.config

/**
 * Export / import de la configuration en JSON (Réglages, Bienvenue « Importer une configuration ») : stockages sans
 * secret, jobs, réglages. Format dans docs/spec/etape2.md §10.2.
 */
interface ConfigTransfer {
    /** Le JSON complet (UTF-8), sans mot de passe, clé, empreinte ni historique. */
    suspend fun export(): String

    /**
     * Ajoute la configuration de [json] (les stockages et jobs existants sont gardés, les doublons de nom sont
     * suffixés). Les stockages importés demandent leur mot de passe avant la première synchro, et les jobs importés sont
     * tous en pause : à l'utilisateur de les activer.
     */
    suspend fun import(json: String): ImportResult
}

/**
 * Bilan d'un import. [storagesNeedingSecret] : ids des stockages dont il faut saisir le mot de passe ou la clé ;
 * [jobsNeedingPassword] : nombre de jobs chiffrés dont il faut saisir le mot de passe.
 */
data class ImportResult(
    val storages: Int,
    val jobs: Int,
    val storagesNeedingSecret: List<Long>,
    val jobsNeedingPassword: Int = 0,
)

/** Erreur de format (fichier qui n'est pas un export AllSync, version future). */
class ConfigFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)
