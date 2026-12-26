package com.allsync.data.config

import androidx.room3.withWriteTransaction
import com.allsync.data.AppSettings
import com.allsync.data.MobileDataUse
import com.allsync.data.SettingsRepository
import com.allsync.data.ThemeMode
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.db.JobEntity
import com.allsync.data.db.LegacyJobs
import com.allsync.data.db.StorageEntity
import com.allsync.data.model.ConflictPolicy
import com.allsync.data.model.NotifyWhen
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.data.model.SyncInterval
import com.allsync.data.model.JobInvalidReason
import com.allsync.data.model.SyncMethod
import com.allsync.data.model.Triggers
import com.allsync.storage.StoragePaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Export / import JSON (format docs/spec/etape2.md §10.2). Signature du constructeur figée (AppContainer).
 *
 * L'export ne contient jamais de mot de passe, de clé, d'empreinte épinglée, d'historique ni d'état de synchro.
 * L'import ajoute (rien n'est remplacé ni supprimé) : un nom déjà pris reçoit « (2) », « (3) »…, la référence
 * `phone` désigne le Téléphone de cet appareil, et les stockages qui demandent un mot de passe ou une clé sont listés
 * dans [ImportResult.storagesNeedingSecret]. Les réglages du fichier remplacent ceux de l'app.
 *
 * Un fichier peut venir de n'importe qui : rien ne part tout seul après un import. Chaque job arrive en pause (à activer
 * après l'avoir vérifié), et le fichier peut couper la synchronisation en arrière-plan ou restreindre les données
 * mobiles, jamais les activer ni les élargir.
 *
 * Version 2 : un job a un dossier distant (`remote`) et un dossier local (`local`, toujours `phone`) et une `method`
 * ([SyncMethod]). Un export version 1 (v0.1 : `source` / `destination` + `mode`) est converti comme la migration de la
 * base ([LegacyJobs]) ; un job qui n'y rentre pas (deux dossiers du téléphone, ou deux stockages distants) est importé
 * désactivé, à recréer.
 */
class JsonConfigTransfer(
    private val db: AllSyncDatabase,
    private val settings: SettingsRepository,
    private val now: () -> Instant = Instant::now,
) : ConfigTransfer {

    override suspend fun export(): String = withContext(Dispatchers.IO) {
        val s = settings.settings.first()
        val storages = db.storages().all().sortedBy { it.position }
        val refs = storages.associate { it.id to if (it.type == StorageType.PHONE.name) PHONE_REF else "s${it.id}" }
        val jobs = db.jobs().all().sortedBy { it.position }
        JSONObject()
            .put("format", FORMAT)
            .put("version", if (jobs.any { it.encrypt }) VERSION else PLAIN_VERSION)
            .put("exportedAt", now().truncatedTo(ChronoUnit.SECONDS).toString())
            .put("settings", settingsJson(s))
            .put("storages", JSONArray(storages.filter { it.type != StorageType.PHONE.name }.map { storageJson(it, refs.getValue(it.id)) }))
            .put("jobs", JSONArray(jobs.mapNotNull { j -> jobJson(j, refs) }))
            .toString(2)
    }

    override suspend fun import(json: String): ImportResult = withContext(Dispatchers.IO) {
        // Tout est lu et vérifié avant la première écriture : un fichier invalide ne laisse rien à moitié importé.
        val plan = parse(json)
        // Stockages et jobs ensemble ou pas du tout ; les réglages, déjà vérifiés, ensuite.
        val (jobs, needingSecret) = db.withWriteTransaction {
            val storageDao = db.storages()
            val jobDao = db.jobs()
            val existingStorages = storageDao.all()
            val phoneId = existingStorages.firstOrNull { it.type == StorageType.PHONE.name }?.id
            val takenStorageNames = existingStorages.map { it.name }.toMutableList()
            val takenJobNames = jobDao.all().map { it.name }.toMutableList()
            val nowMs = now().toEpochMilli()

            val ids = mutableMapOf<String, Long>()
            phoneId?.let { ids[PHONE_REF] = it }
            val needingSecret = mutableListOf<Long>()
            var position = storageDao.nextPosition()
            for ((ref, entity) in plan.storages) {
                val name = uniqueName(entity.name, takenStorageNames).also(takenStorageNames::add)
                val id = storageDao.insert(entity.copy(id = 0, name = name, position = position++, createdAt = nowMs))
                ids[ref] = id
                if (entity.auth != StorageAuth.None.name) needingSecret += id
            }

            var jobs = 0
            var jobPosition = jobDao.nextPosition()
            for (j in plan.jobs) {
                val remote = ids[j.remoteRef] ?: continue
                val local = ids[j.localRef] ?: continue
                val name = uniqueName(j.entity.name, takenJobNames).also(takenJobNames::add)
                jobDao.insert(
                    j.entity.copy(
                        id = 0, name = name, remoteStorageId = remote, localStorageId = local,
                        position = jobPosition++, createdAt = nowMs,
                    ),
                )
                jobs++
            }
            jobs to needingSecret
        }
        plan.settings?.let { applySettings(it) }
        ImportResult(storages = plan.storages.size, jobs = jobs, storagesNeedingSecret = needingSecret, jobsNeedingPassword = plan.jobs.count { it.entity.encrypt })
    }

    // ---- Export -----------------------------------------------------------------------------------------------------

    private fun settingsJson(s: AppSettings) = JSONObject()
        .put("theme", s.theme.name)
        .put("dynamicColor", s.dynamicColor)
        .put("backgroundSync", s.backgroundSync)
        .put("mobileData", s.mobileData.name)
        .put("notifyIssues", s.notifyIssues)

    private fun storageJson(e: StorageEntity, ref: String) = JSONObject()
        .put("ref", ref)
        .put("type", e.type)
        .put("name", e.name)
        .put("host", e.host ?: JSONObject.NULL)
        .put("port", e.port ?: JSONObject.NULL)
        .put("username", e.username ?: JSONObject.NULL)
        .put("share", e.share ?: JSONObject.NULL)
        .put("domain", e.domain ?: JSONObject.NULL)
        .put("secure", e.secure)
        .put("implicitTls", e.implicitTls)
        .put("passiveMode", e.passiveMode)
        .put("auth", e.auth)

    private fun jobJson(j: JobEntity, refs: Map<Long, String>): JSONObject? {
        val remote = refs[j.remoteStorageId] ?: return null
        val local = refs[j.localStorageId] ?: return null
        return JSONObject()
            .put("name", j.name)
            .put("remote", JSONObject().put("storage", remote).put("path", j.remotePath))
            .put("local", JSONObject().put("storage", local).put("path", j.localPath))
            .put("method", j.method)
            .put("enabled", j.enabled)
            .put(
                "triggers",
                JSONObject()
                    .put("scheduled", j.scheduled)
                    .put("intervalMinutes", j.intervalMinutes)
                    .put("dailyAt", j.dailyAt ?: JSONObject.NULL)
                    .put("wifiOnly", j.wifiOnly)
                    .put("chargingOnly", j.chargingOnly)
                    .put("onNewFile", j.onNewFile),
            )
            .put(
                "filters",
                JSONObject()
                    .put("include", JSONArray(lines(j.includeGlobs)))
                    .put("exclude", JSONArray(lines(j.excludeGlobs))),
            )
            .put(
                "options",
                JSONObject()
                    .put("conflictPolicy", j.conflictPolicy)
                    .put("keepVersions", j.keepVersions)
                    .put("compareByHash", j.compareByHash)
                    .put("encrypt", j.encrypt)
                    .put("notify", j.notifyWhen),
            )
    }

    // ---- Import -----------------------------------------------------------------------------------------------------

    private class PlannedJob(val entity: JobEntity, val remoteRef: String, val localRef: String)

    /** Réglages lus et vérifiés dans [parse] ; null = absent du fichier, laissé tel quel. */
    private class ImportedSettings(
        val theme: ThemeMode?,
        val dynamicColor: Boolean?,
        val backgroundSync: Boolean?,
        val mobileData: MobileDataUse?,
        val notifyIssues: Boolean?,
    )

    private class Plan(
        val settings: ImportedSettings?,
        val storages: List<Pair<String, StorageEntity>>,
        val jobs: List<PlannedJob>,
    )

    private fun parse(json: String): Plan = try {
        val root = try {
            JSONObject(json.trimStart('\uFEFF'))
        } catch (e: StackOverflowError) {
            // La lecture JSON d'Android est récursive : un fichier aux imbrications démesurées n'est pas un export.
            throw ConfigFormatException("JSON invalide")
        }
        if (root.optString("format") != FORMAT) throw ConfigFormatException("Ce fichier n'est pas un export AllSync")
        val version = root.optInt("version", -1)
        if (version < 1) throw ConfigFormatException("Version manquante")
        if (version > VERSION) throw ConfigFormatException("Export d'une version plus récente d'AllSync ($version)")

        val storages = mutableListOf<Pair<String, StorageEntity>>()
        val refs = mutableSetOf(PHONE_REF)
        root.optJSONArray("storages")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val ref = o.getString("ref")
                if (!refs.add(ref)) throw ConfigFormatException("Référence de stockage en double : $ref")
                storages += ref to storageEntity(o)
            }
        }
        val jobs = mutableListOf<PlannedJob>()
        root.optJSONArray("jobs")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                jobs += if (version == 1) legacyJob(o, refs) else job(o, refs)
            }
        }
        Plan(root.optJSONObject("settings")?.let(::importedSettings), storages, jobs)
    } catch (e: JSONException) {
        throw ConfigFormatException("JSON invalide", e)
    } catch (e: IllegalArgumentException) {
        throw ConfigFormatException(e.message ?: "Valeur invalide", e)
    }

    private fun storageEntity(o: JSONObject): StorageEntity {
        val type = enumValue<StorageType>(o.getString("type"))
        require(type != StorageType.PHONE) { "Le téléphone ne s'importe pas" }
        val auth = o.optStringOrNull("auth")?.let { enumValue<StorageAuth>(it) }
            ?: if (o.optStringOrNull("username") != null) StorageAuth.Password else StorageAuth.None
        val port = if (o.isNull("port")) type.defaultPort else o.getInt("port")
        require(port == null || port in 1..65535) { "Port invalide : $port" }
        return StorageEntity(
            type = type.name,
            name = name(o),
            host = o.optStringOrNull("host"),
            port = port,
            username = o.optStringOrNull("username"),
            share = o.optStringOrNull("share"),
            domain = o.optStringOrNull("domain"),
            secure = o.optBoolean("secure", false),
            implicitTls = o.optBoolean("implicitTls", false),
            passiveMode = o.optBoolean("passiveMode", true),
            auth = auth.name,
        )
    }

    /** Un job version 2 : `remote`, `local`, `method`. */
    private fun job(o: JSONObject, refs: Set<String>): PlannedJob {
        val remote = o.getJSONObject("remote")
        val local = o.getJSONObject("local")
        val remoteRef = remote.getString("storage")
        val localRef = local.getString("storage")
        if (remoteRef !in refs || localRef !in refs) throw ConfigFormatException("Job « ${o.optString("name")} » : stockage inconnu")
        val method = enumValue<SyncMethod>(o.getString("method"))
        val invalid = when {
            remoteRef == PHONE_REF && localRef == PHONE_REF -> JobInvalidReason.BothOnPhone
            remoteRef != PHONE_REF && localRef != PHONE_REF -> JobInvalidReason.BothRemote
            remoteRef == PHONE_REF -> JobInvalidReason.BothRemote // distant et local inversés : à recréer aussi
            else -> null
        }
        val options = o.optJSONObject("options") ?: JSONObject()
        val policy = enumValue<ConflictPolicy>(options.optString("conflictPolicy", ConflictPolicy.Ask.name)).name
        return PlannedJob(jobEntity(o, path(remote), path(local), method.name, policy, invalid), remoteRef, localRef)
    }

    /** Un job version 1 (v0.1) : `source`, `destination`, `mode`, converti comme la migration de la base. */
    private fun legacyJob(o: JSONObject, refs: Set<String>): PlannedJob {
        val src = o.getJSONObject("source")
        val dst = o.getJSONObject("destination")
        val srcRef = src.getString("storage")
        val dstRef = dst.getString("storage")
        if (srcRef !in refs || dstRef !in refs) throw ConfigFormatException("Job « ${o.optString("name")} » : stockage inconnu")
        val mode = o.getString("mode")
        require(mode in LEGACY_MODES) { "Valeur inconnue : $mode" }
        val c = LegacyJobs.convert(mode, sourceIsPhone = srcRef == PHONE_REF, destinationIsPhone = dstRef == PHONE_REF)
        val oldPolicy = (o.optJSONObject("options") ?: JSONObject()).optString("conflictPolicy", "Ask")
        require(oldPolicy in LEGACY_POLICIES) { "Valeur inconnue : $oldPolicy" }
        val policy = LegacyJobs.policy(oldPolicy, c.swapped)
        val (remotePath, localPath) = if (c.swapped) path(src) to path(dst) else path(dst) to path(src)
        val (remoteRef, localRef) = if (c.swapped) srcRef to dstRef else dstRef to srcRef
        return PlannedJob(jobEntity(o, remotePath, localPath, c.method.name, policy, c.invalid), remoteRef, localRef)
    }

    private fun jobEntity(
        o: JSONObject,
        remotePath: String,
        localPath: String,
        method: String,
        policy: String,
        invalid: JobInvalidReason?,
    ): JobEntity {
        val t = o.optJSONObject("triggers") ?: JSONObject()
        val f = o.optJSONObject("filters") ?: JSONObject()
        val opt = o.optJSONObject("options") ?: JSONObject()
        val interval = t.optLong("intervalMinutes", SyncInterval.Hourly.minutes)
        // Les choix rapides des formats v1 et v2, ou un intervalle personnalisé (en minutes) depuis la v0.2.
        require(SyncInterval.orNull(interval) != null) { "Intervalle invalide : $interval" }
        val dailyAt = if (t.isNull("dailyAt")) null else t.getInt("dailyAt")
        require(dailyAt == null || dailyAt in Triggers.DAY_MINUTES) { "Heure invalide : $dailyAt" }
        val sendsFromPhone = enumValue<SyncMethod>(method).sendsFromPhone
        return JobEntity(
            name = name(o),
            remoteStorageId = 0,
            remotePath = remotePath,
            localStorageId = 0,
            localPath = localPath,
            method = method,
            enabled = false, // « enabled » du fichier est ignoré : voir la classe
            scheduled = t.optBoolean("scheduled", true),
            intervalMinutes = interval,
            dailyAt = dailyAt,
            wifiOnly = t.optBoolean("wifiOnly", true),
            chargingOnly = t.optBoolean("chargingOnly", false),
            // « Nouveau fichier » n'observe que le téléphone : seulement pour une méthode qui en envoie.
            onNewFile = t.optBoolean("onNewFile", false) && sendsFromPhone,
            includeGlobs = strings(f.optJSONArray("include")).joinToString("\n"),
            excludeGlobs = strings(f.optJSONArray("exclude")).joinToString("\n"),
            conflictPolicy = policy,
            keepVersions = opt.optInt("keepVersions", 5).coerceIn(0, 10),
            compareByHash = opt.optBoolean("compareByHash", false),
            encrypt = opt.optBoolean("encrypt", false),
            notifyWhen = enumValue<NotifyWhen>(opt.optString("notify", NotifyWhen.OnError.name)).name,
            invalidReason = invalid?.name,
        )
    }

    private fun importedSettings(o: JSONObject): ImportedSettings {
        fun bool(key: String): Boolean? = if (!o.has(key) || o.isNull(key)) null else o.getBoolean(key)
        return ImportedSettings(
            theme = o.optStringOrNull("theme")?.let { v -> ThemeMode.entries.firstOrNull { it.name == v } },
            dynamicColor = bool("dynamicColor"),
            backgroundSync = bool("backgroundSync"),
            mobileData = o.optStringOrNull("mobileData")?.let(MobileDataUse::named),
            notifyIssues = bool("notifyIssues"),
        )
    }

    private suspend fun applySettings(o: ImportedSettings) {
        o.theme?.let { settings.setTheme(it) }
        o.dynamicColor?.let { settings.setDynamicColor(it) }
        if (o.backgroundSync == false) settings.setBackgroundSync(false)
        o.mobileData?.let { if (it < settings.settings.first().mobileData) settings.setMobileData(it) }
        o.notifyIssues?.let { settings.setNotifyIssues(it) }
    }

    private fun name(o: JSONObject): String =
        o.getString("name").trim().also { require(it.isNotEmpty()) { "Nom vide" } }

    private fun path(o: JSONObject): String {
        val p = o.getString("path").trim()
        require(p.startsWith("/") && "\u0000" !in p) { "Chemin invalide : $p" }
        // « .. » refusé ici, comme par le moteur, plutôt qu'à chaque synchro.
        return StoragePaths.normalize(p)
    }

    private fun strings(arr: JSONArray?): List<String> =
        if (arr == null) emptyList() else (0 until arr.length()).map { arr.getString(it).trim() }.filter { it.isNotEmpty() }

    private fun lines(text: String): List<String> = text.lines().map { it.trim() }.filter { it.isNotEmpty() }

    private inline fun <reified E : Enum<E>> enumValue(name: String): E =
        enumValues<E>().firstOrNull { it.name == name } ?: throw IllegalArgumentException("Valeur inconnue : $name")

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (!has(key) || isNull(key)) null else getString(key).trim().ifEmpty { null }

    companion object {
        const val FORMAT = "allsync-config"
        /** Version écrite ; la version 1 (v0.1) se lit encore et est convertie. */
        /** 3 : un job au moins est chiffré. Une app plus ancienne refuse ce fichier, au lieu d'écrire en clair dans son dossier. */
        const val VERSION = 3
        const val PLAIN_VERSION = 2
        const val PHONE_REF = "phone"

        private val LEGACY_MODES = setOf("Miroir", "Bidirectionnel", "Sauvegarde")
        private val LEGACY_POLICIES = setOf("Ask", "NewestWins", "SourceWins", "DestinationWins", "KeepBoth")

        /** « NAS », puis « NAS (2) », « NAS (3) »… si le nom est déjà pris (sans tenir compte de la casse). */
        internal fun uniqueName(name: String, taken: Collection<String>): String {
            fun free(n: String) = taken.none { it.equals(n, ignoreCase = true) }
            if (free(name)) return name
            var i = 2
            while (!free("$name ($i)")) i++
            return "$name ($i)"
        }
    }
}
