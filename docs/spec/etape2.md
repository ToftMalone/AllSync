# AllSync — SPEC étape 2 (app opérationnelle : stockages réels, moteur, arrière-plan, tableau de bord)

> 20/12/2026. Thomas a validé toutes les recommandations des sections 10.A et 10.B de `etape1.md`, toutes celles de
> `questions-etape1.md`, et les maquettes `docs/design/A2/` (tableau de bord = onglet Accueil, onglet Jobs à part, dock
> Accueil · Jobs · Historique · Stockages). Objectif : à la fin de l'étape, l'app est **pleinement fonctionnelle**.
> Les contrats (interfaces, schéma Room, API du moteur) sont déjà dans le code et compilent ; cinq lots (A à E) les
> implémentent en parallèle (§11).

Règle d'or : **la sécurité des données passe avant tout.** On ne supprime ni n'écrase jamais une donnée de l'utilisateur
sauf quand le mode l'exige explicitement ; on écrit sous un nom temporaire puis on renomme ; on garde les anciennes
versions selon la règle validée (0 à 10 dans `.allsync/`). Dans le doute, on ne fait rien et on le signale.

---

## 1. Décisions qui s'appliquent

| Sujet | Décision (source) |
|---|---|
| Protocoles | SMB, SFTP, WebDAV (dont Nextcloud), FTP et FTPS, + stockage interne « Téléphone ». Ni cloud propriétaire, ni clé USB, ni carte SD (CLAUDE.md). |
| Bibliothèques (Q25) | jsch 2.28.9 (mwiede), OkHttp 5.5.1 + WebDAV écrit à la main, smbj 0.15.0 + BouncyCastle 1.87, commons-net 3.13.0, Room 3.0.3 + KSP 2.3.16, DataStore 1.3.0, WorkManager 2.12.0, Tink 1.24.0 + Android Keystore. Versions revérifiées sur Maven Central / Google Maven le 20/12/2026 (dernières stables). |
| Exécution (Q26) | « Synchroniser » = job UIDT (Android 14+), repli service au premier plan `dataSync` ; planifié = WorkManager périodique (≥ 15 min), reprise fichier par fichier. |
| Modes (Q27) | Miroir avertit (bandeau ; sans ancienne version gardée, il dit que rien ne pourra être récupéré) ; Sauvegarde ne supprime jamais rien ; « Garder les anciennes versions » visible partout (Q37). |
| Conflits (Q28) | Me demander / Le plus récent gagne / Téléphone gagne (source) / Stockage gagne (destination) / Garder les deux ; « Les deux » = `nom (conflit AAAA-MM-JJ HHmm).ext`. |
| Analyse (Q29) | « Synchroniser N fichiers » actif même avec des conflits non tranchés (ils restent « À trancher »). Ce que fera la synchro est dit par quatre tuiles, toujours là même à 0 : à envoyer, à recevoir, à supprimer du distant, à supprimer du téléphone, conflits tranchés compris (validé par Thomas le 01/01/2027, à la place des tuiles et des puces de filtre de la maquette ; détail : etape1.md, question 29). Analyse de plus de 10 min au moment de synchroniser : rien n'est lancé, elle est refaite et à relire. |
| Planification (Q30) | 15 min / 1 h / 6 h / 1 jour, ou « Personnalisé… » (nombre entier en minutes, heures ou jours, de 15 min à 30 jours ; validé par Thomas le 20/12/2026), ou « Chaque jour à une heure précise » (v0.8, §6.3) ; « À chaque nouveau fichier » (« nouvelle photo » pour DCIM). |
| Filtres (Q31) | glob, `/` final = dossier, inclusion vide = tout. |
| Versions (Q32) | 0–10, dossier `.allsync/` côté destination. |
| Notifier (Q33) | Jamais / En cas d'erreur / Toujours. |
| AjoutStockage (Q35, B58) | SMB : partage + domaine facultatif ; SFTP : mot de passe ou clé (+ phrase secrète), empreinte d'hôte confirmée au premier contact ; WebDAV : URL complète ; FTP : explicite/implicite, passif ; enregistrer sans tester possible. Une adresse collée (`smb://nas/photos`, `\\NAS\photos`, `nas:445`) est rangée dans ses champs, `ftps://` garde le FTP chiffré, `https://` est ajouté s’il manque (jamais échangé avec `http://`), une adresse illisible est dite sous le champ, et SFTP demande un utilisateur. Le retour avec une saisie en cours demande « Abandonner ce stockage ? » (« Abandonner les modifications ? » en modification), premier lancement compris. |
| Stockages (Q36, B57) | Test de joignabilité à l'ouverture de l'onglet ; suppression bloquée si un job l'utilise. |
| Historique (Q37, B51) | 90 jours ; export CSV `;` UTF-8 BOM, filtre en cours. Réussie avec des fichiers non copiés = « Incomplète » (orange), dans le filtre « Erreurs » et plus dans « Réussies ». |
| Mise à jour (Q39) | flux ART complet (bannière, dialogue, téléchargement vérifié SHA-256, installation). |
| Config (Q40) | export/import JSON **sans** secrets. |
| Tableau de bord (A2) | alertes : conflits, choix à appliquer, échecs, fichiers non copiés, stockage injoignable > 24 h ou dont un job a besoin, autorisation retirée, espace libre < 5 %, synchro planifiée manquée 2 fois et depuis 24 h ; disparition automatique ; « Ignorer » seulement pour un stockage hors ligne. |

---

## 2. Architecture

### 2.1 Paquets (`com.allsync`, module unique `:app`)

```
AllSyncApplication.kt      container: AppContainer (DefaultAppContainer), appScope
di/AppContainer.kt         interface + DefaultAppContainer (une ligne par lot à remplacer)
data/
  AllSyncRepository.kt     API vue par l'interface (étendue, §2.3)
  RealRepository.kt        Room + moteur + lanceur + planificateur (l'app)
  fake/                    FakeRepository + FakeData (banc de captures, aperçus)
  model/                   modèles de l'interface (Storage, Job, Runs, Dashboard…)
  db/                      Room : Entities, Daos, AllSyncDatabase, Mappers
  config/                  ConfigTransfer (JSON sans secrets)
  HistoryCsv.kt            export CSV
  SettingsRepository.kt    DataStore « settings » (inchangé)
storage/                   contrat StorageClient + erreurs + chemins + fabrique
  smb/ sftp/ webdav/ ftp/ local/   un client par protocole
secrets/                   SecretStore (Tink + Keystore)
sync/                      API du moteur (SyncApi.kt) + DefaultSyncEngine + planification, filtres
exec/                      RunRegistry, SyncRunner, SyncLauncher, SyncScheduler (+ services, workers, récepteurs)
discovery/                 DeviceDiscovery (mDNS, sous-réseau, NetBIOS)
alerts/                    AlertRules (fonction pure)
system/                    SystemStatus (autorisations)
update/                    AppUpdater (releases GitHub)
ui/                        écrans (lot E)
```

### 2.2 Injection : `AppContainer`

Pas de bibliothèque d'injection. `AllSyncApplication.container` (paresseux) est un `DefaultAppContainer(context, appScope)`
qui expose : `settings`, `repository`, `database`, `secrets`, `storageClients`, `engine`, `registry`, `runner`,
`launcher`, `scheduler`, `notifier`, `discovery`, `systemStatus`, `updater`, `configTransfer`.
Les services, workers et récepteurs y accèdent par `(applicationContext as AllSyncApplication).container`.
Le banc de captures (`BenchApplication`) remplace `repository` par `FakeRepository` ; les tests construisent leurs
objets à la main (`RealRepositoryTest`). Les implémentations provisoires (coffre en mémoire, lanceur sans service,
planificateur vide, découverte vide, pas de mise à jour) sont remplacées **une ligne par lot** dans `DefaultAppContainer`.

### 2.3 Flux de données

```
UI ──StateFlow──▶ AllSyncRepository (RealRepository)
                    │  storages/jobs/history ◀── Room (Flow)
                    │  runs/finishedRuns     ◀── RunRegistry (en mémoire, processus)
                    │  dashboard/alerts      ◀── AlertRules(jobs, storages, history, permissions, runs, tic 1 min)
                    │  analyze()             ──▶ SyncEngine.analyze ──▶ StorageClient ×2
                    │  startSync()           ──▶ SyncLauncher ──▶ (UIDT | FGS | in-process) ──▶ SyncRunner ──▶ SyncEngine.run
                    │  saveJob()             ──▶ Room + SyncScheduler.schedule(job)
                    └  listFolder/test       ──▶ StorageClientFactory ──▶ StorageClient
WorkManager/Boot/ContentTrigger ──▶ SyncWorker ──▶ SyncRunner ──▶ SyncEngine.run
```

Règles : les `StateFlow` se lisent depuis le fil principal ; toute entrée/sortie se fait sur `Dispatchers.IO` ; les
fonctions non suspendues du dépôt ne bloquent jamais (elles lancent dans `appScope`). `saveStorage`, `deleteStorage`,
`saveJob`, `deleteJob`, `setJobEnabled`, `testStorage`, `listFolder`, `createFolder`, `fileErrors`, `exportConfig`,
`importConfig` sont `suspend`.

---

## 3. Base Room (v2, `allsync.db`)

Conventions : dates en **ms epoch UTC** (Long), énumérations en TEXT (nom Kotlin, relu avec repli prudent `enumOr`),
chemins de stockage absolus (`/DCIM`) dans `storages`/`jobs`, chemins **relatifs à la racine du job** (`2026/IMG.jpg`,
sans `/` initial) dans `job_file_state`, `run_items`, `conflicts`. Code : `data/db/Entities.kt`, `Daos.kt`,
`AllSyncDatabase.kt`, `Mappers.kt` ; schémas exportés : `app/schemas/com.allsync.data.db.AllSyncDatabase/1.json` (v0.1) et `2.json` (actuel).

### 3.1 `storages`
`id` PK auto, `type` (StorageType), `name`, `host`, `port`, `username`, `share` (partage SMB ou chemin de base WebDAV),
`domain`, `secure` (FTPS/HTTPS), `implicit_tls`, `passive_mode`, `auth` (None/Password/SshKey), `pinned_fingerprint`,
`free_bytes`, `total_bytes`, `status` (Online/Offline/Unknown/AuthError), `last_seen_at`, `last_check_at`,
`offline_since`, `last_error`, `alert_ignored_at`, `position`, `created_at`. **Aucun secret.**
Le stockage « Téléphone » est créé au premier lancement par `RealRepository` et ne se supprime pas.

### 3.2 `jobs`
Un job a **un dossier distant** (SMB, SFTP, WebDAV, FTP — jamais le téléphone) et **un dossier local** (toujours le
téléphone), et une **méthode** parmi 7 (§5.3).
`id`, `name`, `remote_storage_id`/`local_storage_id` (FK **RESTRICT** → un stockage utilisé ne se supprime
pas), `remote_path`, `local_path`, `method` (`SyncMethod` : TwoWay, SendOnly, SendThenDelete, SendMirror,
ReceiveOnly, ReceiveThenDelete, ReceiveMirror ; défaut d'un nouveau job : SendOnly), `invalid_reason` (null, ou
`JobInvalidReason` BothOnPhone / BothRemote : job v0.1 aux deux dossiers du même genre, gardé mais **désactivé**, à
recréer ; le moteur refuse de l'exécuter, `RunFailure.Unexpected("job-invalid")`), `enabled`, `scheduled`, `interval_minutes` (n'importe quelle valeur de 15 à 43 200 : `SyncInterval`, choix rapides ou personnalisée ; colonne inchangée depuis le schéma v1), `wifi_only`,
`charging_only`, `on_new_file`, `include_globs`/`exclude_globs` (un motif par ligne), `conflict_policy`,
`keep_versions` (0–10), `compare_by_hash`, `notify_when`, `position`, `created_at`, `last_run_id`, `last_run_at`,
`last_success_at`, `next_run_at` (écrit par le planificateur). Changer le dossier distant ou local d'un job **vide son
état** (`job_file_state`), ses conflits et `last_success_at` (`RealRepository.saveJob` ; pareil quand un de ses stockages
change de serveur) : la synchro suivante est un premier passage, qui peut créer le dossier qui reçoit. Changer seulement la
méthode garde l'état (il est rangé par côté local / distant, pas par sens) ; en passant à une autre
méthode qui supprime (miroir, double sens, « … puis supprimer »), un job qui a déjà tourné prend `last_success_at` = 0 (`DELETIONS_TO_REVIEW`, §5.3) jusqu'à
sa prochaine synchro complète. `saveJob` recalcule `invalid_reason` d'après le type des deux stockages
et un job invalide ne se réactive pas (`setJobEnabled`).

### 3.3 `job_file_state` — l'état de la dernière synchro réussie
PK (`job_id`, `key`), FK job CASCADE. `key` = `StoragePaths.matchKey(relatif, insensibleCasse)` (NFC, minuscules si un
des deux côtés est insensible à la casse), `path` (casse d'origine), `is_directory`, `src_size`, `src_modified`,
`src_hash`, `src_etag`, `dst_size`, `dst_modified`, `dst_hash`, `dst_etag`, `synced_at`. Depuis la v2, **`src_*` =
côté local (téléphone) et `dst_*` = côté distant**, quelle que soit la méthode.
Écrite **chemin par chemin**, seulement quand les deux côtés sont identiques après l'action (copie vérifiée, ou
`RecordState`). C'est la base « avant » de la comparaison à trois points. Un chemin oublié (disparu des deux côtés, ou
écarté par les filtres du job) ne perd que sa propre ligne : un dossier filtré n'efface pas l'état des fichiers encore
synchronisés qu'il contient.

### 3.4 `runs` — historique et point de reprise
`id`, `job_id` (FK CASCADE), `trigger` (Manual/Scheduled/NewFile/Retry/Resume), `state` (`RunState` : Running, Paused,
Interrupted, Cancelled, Success, Partial, Conflicts, Failed), `phase`, `started_at`, `ended_at`, compteurs
(`total_files`, `done_files`, `total_bytes`, `done_bytes`, `sent`, `sent_bytes`, `received`, `received_bytes`,
`deleted`, `conflicts`, `errors`, `unchanged`, `ignored`, `source_files`, `source_bytes`, `destination_bytes`),
`failure_kind`/`failure_storage_id`/`failure_detail` (`RunFailure` ↔ `toColumns()`/`runFailureOf()`),
`main_error_kind`, `retry_at`, `next_run_at`, `resume_of`.
L'**Historique** = états Success, Partial, Conflicts, Failed (Partial s'affiche « Incomplète » ; Cancelled
et Interrupted n'y figurent pas). Conservation : 90 jours (`RunDao.deleteEndedBefore`, appelé par le lot D une fois par
jour depuis le worker de maintenance).

### 3.5 `run_items` — plan et reprise fichier par fichier
`id`, `run_id` (FK CASCADE), `seq`, `path`, `action` (`ActionType`), `status` (Pending/Done/Failed/Skipped), `size`,
`bytes_done`, `temp_path`, `expected_modified`, `error_kind` (`FileErrorKind`), `error_message`, `updated_at`.
Le plan complet est écrit (Pending) **avant** le premier transfert. À la fin d'une exécution, `pruneItems` ne garde que
les Failed (détail « 12 fichiers non copiés »).

### 3.6 `conflicts`
`id`, `job_id` (FK CASCADE), `key` (unique par job), `path`, `reason` (ConflictReason), tailles/dates des deux côtés
(`src_*` = local, `dst_*` = distant), `choice` (null = « À trancher », sinon `ConflictChoice` Local / Remote / Both), `detected_at`, `run_id`. Un conflit vit jusqu'à ce qu'il soit appliqué (supprimé par
le moteur) ou que sa cause disparaisse (les deux côtés redeviennent identiques).

### 3.7 Pas de table d'alertes
Les alertes sont **calculées** (`AlertRules`), donc elles disparaissent seules. Le seul état persistant est
`storages.alert_ignored_at` (« Ignorer »), remis à null par `StorageDao.markOnline`.

### 3.8 Migrations
`exportSchema = true` dans `app/schemas` (plugin `androidx.room3`). **Jamais** de `fallbackToDestructiveMigration`.
Toute évolution = `version + 1`, `Migration` écrite à la main ajoutée à `AllSyncDatabase.MIGRATIONS`, test de migration.
La v0.1 est publiée avec le schéma v1 : ses bases doivent passer en v2 sans rien perdre.

**v1 → v2** (`data/db/Migration1To2.kt`, testée par `Migration1To2Test` avec `MigrationTestHelper` de
`androidx.room3:room3-testing`, qui lit les schémas dans les assets de la variante debug). Aucune table n'est recréée
(un `DROP TABLE jobs` viderait en cascade état, historique et conflits) : `ALTER TABLE … RENAME COLUMN` / `ADD COLUMN`
puis des `UPDATE`. Conversion des jobs (même règle, `LegacyJobs`, pour l'import d'un export JSON version 1) :

| v1 (source → destination) | v2 |
|---|---|
| Bidirectionnel | À double sens (TwoWay) |
| Sauvegarde téléphone → distant | Envoyer uniquement (SendOnly) |
| Sauvegarde distant → téléphone | Réception uniquement (ReceiveOnly), « échangé » |
| Miroir téléphone → distant | Envoi miroir (SendMirror) |
| Miroir distant → téléphone | Réception miroir (ReceiveMirror), « échangé » |
| téléphone ↔ téléphone / distant ↔ distant | gardé, `invalid_reason` BothOnPhone / BothRemote, `enabled = 0`, `next_run_at = NULL` |

1. `jobs` : `source_*` → `local_*`, `destination_*` → `remote_*`, `mode` → `method` ; pour un job « échangé » (source v1 =
   le distant), local et distant sont permutés ; `SourceWins` / `DestinationWins` → `LocalWins` / `RemoteWins` selon le
   côté qui gagnait ; index `index_jobs_remote_storage_id` / `index_jobs_local_storage_id`.
2. `job_file_state` : **gardé** (pas de recopie au premier passage v2) ; pour un job échangé, `src_*` ↔ `dst_*`.
3. `conflicts` : tailles/dates permutées pour un job échangé ; choix `Source` / `Destination` → `Local` / `Remote`.
4. `runs` : `sent`/`received`, `sent_bytes`/`received_bytes`, `source_bytes`/`destination_bytes` permutés pour un job
   échangé (historique juste). Les exécutions non finies (Running/Paused/Interrupted) passent en Cancelled : leur plan
   suit l'ancien sens ; leurs `run_items` sont supprimés sauf les Failed. Les fichiers déjà copiés et leur état restent.

---

## 4. Stockages : `StorageClient`

Code : `storage/StorageClient.kt`, `StorageError.kt`, `StoragePaths.kt`, `StorageClientFactory.kt`,
`DefaultStorageClientFactory.kt`. Double de test : `app/src/test/.../testing/MemoryStorage.kt`.

### 4.1 Contrat

```kotlin
interface StorageClient : Closeable {
    val capabilities: StorageCapabilities
    suspend fun testConnection(): ConnectionInfo                 // connexion + identification + espace
    suspend fun stat(path: String): RemoteEntry?                 // null si absent
    suspend fun list(path: String): List<RemoteEntry>            // enfants directs ; NotFound / NotADirectory
    suspend fun openRead(path: String, offset: Long = 0): InputStream
    suspend fun upload(path: String, source: InputStream, length: Long = -1, append: Boolean = false, onProgress: (Long) -> Unit = {})
    suspend fun mkdirs(path: String)
    suspend fun delete(path: String)                             // fichier ou dossier VIDE ; absent = OK
    suspend fun rename(from: String, to: String, replace: Boolean = false)
    suspend fun setModified(path: String, modifiedAt: Long): Boolean
    suspend fun space(path: String = "/"): SpaceInfo?
    override fun close()
}
data class RemoteEntry(path, isDirectory, size = 0, modifiedAt: Long? = null, etag: String? = null)
data class SpaceInfo(freeBytes, totalBytes?)
data class ConnectionInfo(space?, fingerprint?, serverInfo?)
data class StorageCapabilities(mtimeToleranceMs = 1000, setModified = true, atomicReplace = false,
    resumeRead = true, resumeWrite = false, caseInsensitive = false, maxNameBytes = 255, forbiddenNameChars = "")
interface StorageClientFactory { suspend fun create(storage: Storage, secret: StorageSecret? = null): StorageClient }
sealed interface StorageSecret { class Password(CharArray); class SshKey(ByteArray, CharArray?) }
```

- **Chemins** : absolus dans le stockage, `/` = racine (racine du partage SMB ; URL de base WebDAV `share` ; dossier
  de connexion FTP/SFTP ; `/storage/emulated/0` pour le téléphone). Construits avec `StoragePaths` (`normalize`, `join`,
  `parent`, `name`, `relativize`, `matchKey`). `..` refusé.
- **Dates** : ms epoch UTC ; null si inconnues. Les clients convertissent (FTP MLSD = UTC ; `LIST` = heure locale du
  serveur, précision minute → tolérance 60 s).
- **Fils** : chaque fonction bascule elle-même sur `Dispatchers.IO`.
- **Connexion** paresseuse, rétablie une fois si perdue ; un client par côté et par coroutine de transfert.
- **Pas de magie** : `upload` écrit exactement le chemin donné ; `rename` n'écrase jamais sans `replace = true` ET
  `atomicReplace` ; `delete` refuse un dossier non vide. Toute la logique de sûreté (temporaire, versions, échange) est
  dans le moteur (§5.7), une seule fois pour tous les protocoles.
- `close()` idempotent, ne lance rien.

### 4.2 Capacités par protocole (valeurs à mettre dans chaque client)

| | mtimeTolerance | setModified | atomicReplace | resumeRead | resumeWrite | caseInsensitive | forbidden |
|---|---|---|---|---|---|---|---|
| Téléphone | 2 000 (FAT/exFAT/sdcardfs arrondissent) | oui (`File.setLastModified`) | oui (`Files.move ATOMIC_MOVE, REPLACE_EXISTING`) | oui | oui | **oui** (sdcardfs/FUSE émulé) | `/` `\0` |
| SMB (smbj) | 2 000 | oui (`FileBasicInformation`) | oui (`FileRenameInformation replaceIfExists`) | oui | oui (offset d'écriture) | **oui** | `\ / : * ? " < > |` |
| SFTP (jsch) | 1 000 | oui (`setMtime`, secondes) | oui si `posix-rename@openssh.com`, sinon non | oui (`get(path, skip)`) | oui (`ChannelSftp.APPEND`/`RESUME`) | non | `/` |
| WebDAV | 1 000 (Nextcloud : `X-OC-Mtime`), sinon 2 000 | Nextcloud/ownCloud oui (`X-OC-Mtime` / `PROPPATCH`), sinon non | oui (`MOVE` + `Overwrite: T`) | oui (`Range`) | non (sauf chunking Nextcloud, hors étape 2) | non | `/` |
| FTP/FTPS | 2 000 avec MLSD/MDTM, **60 000** sinon | oui si `MFMT` (FEAT), sinon non | non (RNTO sur existant pas fiable) | oui (`REST`) | oui (`APPE`) | non | `/` |

### 4.3 Erreurs (`StorageError`, une seule exception `StorageException`)

Toute erreur sort en `StorageException(error, cause)`. `connectionLevel` = toute la synchro s'arrête ; `transient` =
réessayer plus tard peut marcher. Correspondances à appliquer :

| StorageError | conn. | trans. | SMB (smbj) | SFTP (jsch) | WebDAV (OkHttp) | FTP (commons-net) | Téléphone |
|---|---|---|---|---|---|---|---|
| `Unreachable(detail)` | ✔ | ✔ | `TransportException`, `SocketTimeout`, `ConnectException` | `JSchException` « timeout/Connection refused », socket | `IOException` de connexion, `SocketTimeout` | `ConnectException`, `FTPConnectionClosedException` | — |
| `LocalNetworkDenied` | ✔ | | `SocketException` EPERM sur IP locale (Android 17) | idem | idem | idem | — |
| `AuthFailed` | ✔ | | `STATUS_LOGON_FAILURE`, `STATUS_ACCESS_DENIED` à l'auth | « Auth fail » | 401 (après Basic/Digest) | 530 au login | — |
| `SecretMissing` | ✔ | | secret null alors que `auth != None` | idem | idem | idem | — |
| `KeyUnusable(reason)` | ✔ | | — | après un refus : fichier qui n'est pas une clé privée, phrase secrète absente ou fausse | — | — | — |
| `FingerprintUnknown(fp)` | ✔ | | — | clé d'hôte non épinglée | certificat non reconnu par le système et non épinglé | idem (FTPS) | — |
| `FingerprintChanged(exp, act)` | ✔ | | — | clé ≠ épinglée | certificat ≠ épinglé | idem | — |
| `TlsError` | ✔ | | — | — | `SSLHandshakeException` autre ; `names` = adresses d'un certificat valide mais fait pour d'autres | idem ; `UNSUPPORTED` si `AUTH TLS` est refusé | — |
| `ShareNotFound(share)` | ✔ | | `STATUS_BAD_NETWORK_NAME` | — | 404 sur l'URL de base | — | — |
| `AllFilesAccessMissing` | ✔ | | — | — | — | — | `!isExternalStorageManager()` |
| `NotFound(path)` | | | `STATUS_OBJECT_NAME/PATH_NOT_FOUND` | `SSH_FX_NO_SUCH_FILE` | 404 | 550 sur un fichier absent (vérifier par stat) | `FileNotFoundException`/`!exists()` |
| `AlreadyExists(path)` | | | `STATUS_OBJECT_NAME_COLLISION` | `SSH_FX_FAILURE` + cible existe | 412 (`Overwrite: F`) | 553/550 + cible existe | cible existe |
| `AccessDenied(path)` | | | `STATUS_ACCESS_DENIED` | `SSH_FX_PERMISSION_DENIED` | 403 | 550 « Permission denied » | `AccessDeniedException`/EACCES |
| `NoSpace` | | | `STATUS_DISK_FULL` | `SSH_FX_FAILURE` « No space »/quota | 507 | 452/552 (aussi lu après la coupure des données), « No space left on device » | ENOSPC |
| `TooLarge(path)` | | | — | — | 413 | — | — |
| `NotADirectory` / `IsADirectory` | | | `STATUS_NOT_A_DIRECTORY` / `FILE_IS_A_DIRECTORY` | — | 409 / ressource collection | — | — |
| `DirectoryNotEmpty(path)` | | | `STATUS_DIRECTORY_NOT_EMPTY` | `SSH_FX_FAILURE` sur rmdir | 409 / refus local | 550 sur RMD | `DirectoryNotEmptyException` |
| `NameNotAllowed(path)` | | | `STATUS_OBJECT_NAME_INVALID` | — | 400 | 553 | `InvalidPathException`, ENAMETOOLONG |
| `Busy(path)` | | ✔ | `STATUS_SHARING_VIOLATION` | — | 423 | 450 | — |
| `Unsupported(op)` | | | — | — | 405/501 | 502/504 | — |
| `Protocol(detail)` | | ✔ | autre `SMBApiException` | autre `SftpException` | autre statut ≥ 400 | autre code | — |
| `Io(detail)` | | ✔ | autre `IOException` | autre | autre | autre | autre |

### 4.4 Spécificités par client (constructeurs figés, appelés par `DefaultStorageClientFactory`)

- **Nom à plusieurs adresses** (IPv6 et IPv4) : toutes sont essayées, dans l'ordre du système. OkHttp le fait pour
  WebDAV, `HostConnect` pour les trois autres : 30 s s'il n'y a qu'une adresse, sinon 10 s chacune, et le reste des 30 s
  pour la dernière.
- `SmbStorageClient(storage, secret)` — smbj, `SmbConfig` avec `BCSecurityProvider()` (pas de `Security.addProvider`),
  dialectes 3.1.1→2.1, chiffrement demandé avec repli, signature non exigée, délais 30 s / 60 s. `storage.share` =
  partage (obligatoire), `domain` facultatif, `auth = None` → `AuthenticationContext.guest()`. Espace : `DiskShare.getShareInformation()`.
- `SftpStorageClient(storage, secret)` — jsch, `HostKeyRepository` maison : épinglage TOFU sur
  `storage.pinnedFingerprint` (`SHA256:base64`, format OpenSSH) ; jamais `StrictHostKeyChecking=no`. Mot de passe ou
  clé (`JSch.addIdentity(name, bytes, null, passphrase)`). Espace : extension `statvfs@openssh.com` si présente.
  BouncyCastle présent → Ed25519/X25519/ChaCha disponibles.
- `WebDavStorageClient(storage, secret)` — OkHttp ; URL = `http(s)://host:port` + `share` + chemin (segments encodés).
  PROPFIND Depth 0/1 (parse `XmlPullParser`, espace de noms `DAV:`), GET (+`Range`), PUT en flux (`RequestBody` qui lit
  l'`InputStream`), MKCOL, DELETE, MOVE (`Destination`, `Overwrite: F/T`), `X-OC-Mtime` à l'envoi et PROPPATCH en
  repli, `quota-available-bytes`/`quota-used-bytes`. Auth Basic + Digest. TLS : confiance système, sinon épinglage
  SHA-256 du certificat feuille (`storage.pinnedFingerprint`, hex `AA:BB:…`) via un `X509TrustManager` dédié ;
  **jamais** de « tout accepter ». Un PUT répondu 502 ou 504 par un proxy est relu (attentes de 1, 5 puis 15 s) : fichier
  entier et daté d'après l'envoi → réussi ; serveur qui répond mais fichier absent ou incomplet → échec de ce fichier
  seul, sans nouvel essai ; serveur muet → `Unreachable`. Un MOVE répondu 504 est relu aussi, jamais redemandé.
- `FtpStorageClient(storage, secret)` — commons-net. `secure` faux → `FTPClient` ; vrai → `FTPSClient(implicit =
  storage.implicitTls)`, `execPBSZ(0)`, `execPROT("P")`, même épinglage TLS que WebDAV. Passif par défaut
  (`passiveMode`), binaire, UTF-8 (`OPTS UTF8 ON`), `MLSD`/`MLST` si FEAT, sinon `LIST` (tolérance 60 s),
  `MFMT` pour setModified, `REST` + `APPE` pour la reprise. **Un seul canal** : `openRead` renvoie un flux dont
  `close()` appelle `completePendingCommand()` ; aucune autre opération sur ce client tant qu'il est ouvert.
- `LocalStorageClient(root, hasAllFilesAccess)` — `java.io.File`/`java.nio.file` sous `root`
  (`Environment.getExternalStorageDirectory()`). Vérifie `hasAllFilesAccess()` à chaque opération. Ne suit pas les
  liens symboliques de dossiers. Espace : `StatFs`.

### 4.5 Empreintes (premier contact)
`testConnection()` lève `FingerprintUnknown(fp)` quand rien n'est épinglé et que le système ne fait pas confiance
(SFTP : toujours au premier contact ; HTTPS/FTPS : seulement si le certificat n'est pas reconnu par le système). Le
dépôt traduit en `StorageTestResult.ConfirmFingerprint(fp, changed)` ; l'interface affiche l'empreinte, et si
l'utilisateur accepte, enregistre `storage.copy(pinnedFingerprint = fp)` puis reteste. `FingerprintChanged` en
synchro = échec `RunFailure.IdentityChanged`, **aucun transfert**. `FingerprintUnknown` en synchro (stockage importé ou
enregistré sans « Tester ») = `RunFailure.IdentityUnknown`, aucun transfert non plus ; le stockage passe en
`StorageStatus.IdentityUnknown` (joignable, à vérifier avec « Tester »), pas en « Hors ligne » ; de même quand l'identité
a changé ou que le certificat est fait pour une autre adresse. Ce dernier cas est l'échec
`RunFailure.CertificateMismatch` (même texte que « Tester »), pas `IdentityChanged`.

SFTP : l'empreinte acceptée est gardée quand seul l'hôte change (`Storage.keepingPin`) : un autre serveur à la nouvelle
adresse montre l'avertissement rouge, pas un premier contact.

### 4.6 Chiffrement sur le stockage (option « Chiffrer sur le stockage » d'un job, v0.8)

**Format** : exactement celui de `rclone crypt` avec `filename_encryption = standard`,
`directory_name_encryption = true`, noms en base32, sans `password2` (sel par défaut de rclone). Clés : scrypt N=16384,
r=8, p=1, 80 octets (32 contenu, 32 noms, 16 tweak). Contenu : `RCLONE\0\0`, nonce de 24 octets, puis blocs de 64 Kio
XSalsa20-Poly1305 (16 octets de plus par bloc), nonce + 1 par bloc. Noms : segment par segment, PKCS#7 puis
EME-AES-256, base32hex minuscule sans `=`. Un fichier de *n* octets en fait 32 + *n* + 16 par bloc. Paquet
`storage/crypt` ; BouncyCastle seul. Débit mesuré sur la machine de compilation, un cœur : environ 190 Mio/s à l'envoi,
210 à 280 à la lecture ; clés en 47 ms (non mesuré sur un téléphone).

**Où** : `CryptStorageClient`, un décorateur de `StorageClient` dont la racine est le dossier distant du job. Tout ce qui
est dessous est chiffré (`.allsync`, versions et temporaires compris), rien n'est lu ni écrit ailleurs. Le moteur
n'ouvre ses clients que par `JobClients.open(job, stockage)` : **aucun autre chemin**, un transfert de plus en parallèle
compris, sinon un fichier partirait en clair. Le navigateur de dossiers, « Tester » et la place libre voient le stockage tel
quel. Le job, l'Analyse, les conflits, l'historique et les notifications ne connaissent que les noms en clair.

**Capacités** : tailles en clair ; `maxNameBytes` 143 pour 255 (au-delà : `NameNotAllowed` pour ce fichier) ; plus de
caractères interdits ni de noms réécrits ; `resumeWrite = false` (un envoi coupé repart du début avec un nonce neuf, un nonce
ne sert jamais deux fois) ; la réception, elle, reprend au bon bloc.

**Rien n'est cru sans preuve** : chaque bloc est authentifié avant d'être rendu. Fichier modifié, coupé ou en clair :
`Undecryptable`, erreur de ce fichier (`FileErrorKind.Undecryptable`), jamais une fin de fichier plus courte. Le format ne
protège pas de deux choses : une coupure pile entre deux blocs (la vérification de taille du moteur la voit pendant une
copie), et un serveur qui échange deux fichiers entiers.

**À l'ouverture**, avant toute lecture ou écriture (`checkFolder`) :
| Dossier distant | Synchro et analyse |
|---|---|
| absent ou vide (`.DS_Store`, `@eaDir`, `$RECYCLE.BIN`… ne comptent pas) | normales |
| au moins un nom se déchiffre | normales ; les noms illisibles sont signalés, jamais pris pour absents, ni supprimés, ni copiés |
| des éléments, aucun ne se déchiffre | échec `ENCRYPTED_FOLDER_UNREADABLE`, rien n'est touché |
| mot de passe absent du coffre | échec `ENCRYPTION_PASSWORD_MISSING`, rien n'est touché |

**Job non chiffré sur un dossier chiffré** (option oubliée après une réinstallation) : tant qu'il n'a ni état ni synchro
réussie, si tous les noms à la racine sont de ceux que donne le chiffrement et que le premier fichier trouvé dessous (20
dossiers ouverts au plus) commence par `RCLONE\0\0`, échec `FOLDER_ENCRYPTED`, rien n'est touché ; il mène aux options.
Un dossier où du clair est déjà mêlé, ou un job qui a déjà synchronisé, n'est pas arrêté. Conséquence voulue : copier tel
quel un dossier chiffré par rclone avec un job neuf sans l'option n'est pas possible.

**Mot de passe** : 8 caractères au moins, tapé deux fois, pris tel quel (espaces compris). Dans le coffre (§8), par job ;
jamais dans Room, un export, un journal ou l'état sauvegardé d'Android (la feuille le perd à une rotation). Le coffre le
refuse : rien n'est enregistré, le job reste comme avant. « Dupliquer » le copie, « Supprimer » l'oublie et le
dit. Un job importé
arrive en pause sans lui : `Job.encryptionPasswordMissing`, bandeau sur le Détail, « Mot de passe à saisir » dans ses
options ; il se retape alors sans longueur minimale.

**Changer le chiffrement d'un job enregistré** revient à changer de dossier : synchro arrêtée, état, conflits et exécution à
reprendre oubliés. Règle du dossier, tenue par le dépôt (`EncryptedFolderChangeException`) et dite par l'assistant avec
« Choisir un dossier » ; « autre » veut dire ni le même, ni dedans, ni autour :
| Changement | Autre dossier distant |
|---|---|
| désactiver | toujours : les fichiers chiffrés arriveraient tels quels sur le téléphone |
| activer, ou changer un mot de passe connu | si le job a déjà synchronisé ici |
| retaper un mot de passe absent du coffre, ou corriger un faux qui n'a rien copié | non : faux, le dossier est refusé à l'ouverture |
| retaper le même | non, et rien n'est oublié |

Un mot de passe connu n'est remplacé, dans le même dossier, qu'après avoir relu ce dossier avec lui : l'état du job ne suffit
pas (une adresse ou un dossier local changé l'efface, « … puis supprimer » n'en garde pas), et le coffre a la seule copie.
Un nom se déchiffre, ou la synchro tourne : autre dossier exigé. Stockage injoignable, ou dossier absent ou vide alors
qu'une synchro a pu y écrire : refusé aussi (`unverified`), en proposant de réessayer.

---

## 5. Moteur de synchro (lot C)

API figée : `sync/SyncApi.kt` (`SyncEngine`, `SyncRequest`, `SyncPlan`, `PlannedAction`, `ActionType`, `ItemStatus`,
`SyncPhase`, `RunState`, `SyncProgress`, `SyncOutcome`, `SyncListener`, `RunControl`, `StopReason`).
Implémentation : `sync/DefaultSyncEngine(db, clients, clock)`.

**Orientation fixe** : le moteur range toujours le dossier **local** (téléphone) en « source » (S, `src`) et le dossier
**distant** en « destination » (D, `dst`), pour les 7 méthodes. `CopyToDestination` = envoyer, `CopyToSource` =
recevoir, `MoveToDestination` / `MoveToSource` = envoyer / recevoir puis supprimer chez l'expéditeur. Les méthodes de
réception sont décidées **en miroir** (`Decisions.decide`) : on retourne la situation (S ↔ D), la politique
(« Téléphone gagne » ↔ « Stockage gagne »), le choix et le côté le plus récent, on décide comme la méthode d'envoi
équivalente, puis on retourne l'action. Un job invalide (`invalid_reason`, dossier local hors téléphone ou distant sur
le téléphone) est refusé sans créer d'exécution.

### 5.1 Étapes d'une exécution

1. **Reprise ?** `runs.unfinishedForJob(jobId)` : s'il y a une exécution Running/Paused/Interrupted de moins de 24 h et
   la même `jobSignature`, on la reprend (§5.9) ; sinon on la passe en Cancelled et on repart.
2. **Connecting** : ouvre un client par côté (`clients.create`), `testConnection()` des deux ; met à jour
   `storages` (`markOnline` avec l'espace / `markFailed`). Erreur de connexion → `Failed` avec `RunFailure` (§5.10).
3. Vérifie que les **racines** existent des deux côtés. Racine du côté qui envoie (le téléphone pour À double sens et
   les envois, le distant pour les réceptions) absente → `FolderMissing` (jamais créer un côté vide puis tout supprimer
   en face). Racine de l'autre côté absente → créée seulement au premier passage (état du job vide ; pour « … puis
   supprimer », dont l'état est vide après chaque passage : aucune synchro réussie encore) ; sinon `FolderMissing` (le
   dossier a disparu : on n'en recrée pas un vide qui ferait tout recopier ou, en À double sens, tout supprimer).
4. **Scanning** : parcours récursif des deux côtés avec `list` (largeur d'abord, 4 dossiers listés en parallèle au plus
   par client sauf FTP : 1), en sautant `.allsync/`, les `…allsync-part` et les dossiers exclus par les filtres
   (§5.4). Un élément rendu avec `RemoteEntry.skipped` (lien vers un dossier, lien cassé, nom illisible…) est **inconnu,
   pas absent** : lui et tout ce qui est dessous sont laissés de côté des deux côtés, l'état est gardé, et un dossier qui
   en contient un n'est jamais supprimé ; seul un nom illisible est signalé (`NameNotAllowed`). Un sous-dossier qui ne se
   lit pas (après les nouveaux essais du §5.8) est inconnu de la même façon, et signalé avec sa vraie raison (`kindOf`) ;
   supprimé pendant le parcours (introuvable, et son parent ne le montre plus), il est inconnu sans être signalé ; si la
   racine du job a disparu aussi, la synchro échoue (`FolderMissing`). Inconnus sans être signalés non plus, sur le téléphone
   seulement : `/Android/data` et `/Android/obb`, qu'Android 11 et plus ferme à toutes les apps ; un
   job sur la racine du téléphone ne les sauvegarde pas et n'y touche pas en face. Chaque entrée : clé
   `matchKey(relatif, caseInsensitive = src.caseInsensitive || dst.caseInsensitive)`.
   Deux noms d'un même côté qui ont la même clé (« Photo.jpg » et « photo.jpg » sur un NAS sous Linux) : un seul est
   synchronisé, l'autre est signalé. C'est d'abord celui qui a encore la taille et la date de l'état, puis celui qui a le nom
   de l'état, puis celui d'en face, sinon le premier dans l'ordre des noms : un nouveau venu ne remplace jamais en face le
   fichier déjà synchronisé.
5. **Comparing** : charge `job_file_state` et les `conflicts`, classe chaque clé (§5.2), applique le mode (§5.3) et la
   politique de conflit (§5.5), ordonne le plan (§5.6). L'analyse s'arrête ici et renvoie le `SyncPlan`.
6. Écrit la ligne `runs` (Running) puis **tout le plan** dans `run_items` (Pending), dans une transaction.
7. **Transferring** : exécute les actions dans l'ordre (§5.7), en mettant à jour `run_items`, les compteurs et
   `job_file_state` **après chaque action**. `control.checkpoint()` entre deux actions et tous les 1 Mio dans une copie.
   Les copies se font à plusieurs (§5.1 bis), tout le reste une action à la fois.
8. **Finalizing** : purge des versions au-delà de `keepVersions` et de plus de 30 jours (§5.7), `pruneItems`, état final (§5.10), `jobs.setLastRun`,
   `runs` terminé, retour `SyncOutcome`.

   Parcours borné (100 dossiers imbriqués, 4096 caractères de chemin, 1 000 000 d'éléments par côté) : au-delà, la synchro
   échoue sans rien toucher, jamais une liste incomplète.

Une exécution du plan de l'Analyse signale les mêmes éléments laissés de côté (`SyncPlan.notes` : dossiers illisibles,
doublons de casse, noms illisibles) que si elle avait fait le parcours elle-même.

### 5.1 bis Plusieurs fichiers à la fois (26/12/2026)

- **Trois fichiers** se copient en même temps (`MAX_TRANSFERS`), un seul si un côté est en FTP. Seulement les copies simples et
  « … puis supprimer » qui se suivent dans le plan (`TransferGroups`) ; dossier, renommage, « Les deux » et suppression sont
  des barrières. Deux chemins qui pourraient désigner le même fichier ne vont jamais ensemble.
- **Connexions** : chaque copie de plus a sa propre paire de clients, ouverte par le même chemin que la première
  (`openSession` : épinglage, chiffrement…), seulement s'il y a au moins deux fichiers. Refusée ou trop lente : on continue avec
  moins, sans erreur et sans marquer le stockage.
- **Serveur qui coupe l'ancienne connexion quand une autre s'ouvre** : après une connexion perdue pendant des copies en
  parallèle, la synchro suivante vers ce stockage copie un fichier à la fois ; après deux pertes, pendant 24 h (retenu en
  mémoire seulement).
- **Erreur qui arrête tout** (connexion perdue, réglages changés, stockage plein) : la première compte ; les autres copies ne
  commencent plus rien, s'arrêtent au bloc suivant et ont 5 s pour finir une mise en place et noter leur état, puis sont
  annulées. La synchro ne rend la main qu'une fois toutes arrêtées. Chaque temporaire reste noté, donc repris.
- **Place** : sur le téléphone, ce que les copies en cours vont encore écrire est compté ; un fichier qui ne tient pas à cause
  d'elles attend la fin des autres, seul. Un « plus de place » reçu pendant que d'autres copiaient ne compte pas : ce fichier
  est refait seul, et on reste à un fichier à la fois jusqu'à ce que l'un passe. Trois échecs de suite arrêtent la synchro.
- **Avancement** : somme de toutes les copies en cours ; ne recule jamais (nouvel essai compris) et ne dépasse pas le total.
- **État partagé** : le code de l'exécution tourne sur un seul fil à la fois, seuls les clients travaillent en parallèle ;
  la ligne `runs`, la pause, la place et la création de dossiers ont chacune leur verrou.
- **Mesure** (`TransferBench`, 100 fichiers de 50 Ko, 20 ms d'aller-retour, serveurs de test locaux), 1 puis 3 à la fois :
  SFTP 24,7 → 8,5 s en envoi et 24,2 → 8,5 s en réception ; WebDAV 20,6 → 6,8 s et 5,4 → 2,0 s ; SMB 29,4 → 10,2 s et
  16,0 → 5,8 s. Un gros fichier limité par le débit du réseau ne va pas plus vite.

### 5.2 Classement d'un chemin (comparaison à trois points)

Pour chaque clé : `S` = entrée source, `D` = entrée destination, `B` = état de base (`job_file_state`).
« Changé » se mesure **par rapport à B** :

- `S changé` ⇔ `B == null` ou taille ≠ `B.srcSize` ou |mtime − `B.srcModified`| > tolérance (ou, avec
  `compareByHash`, empreinte ≠ `B.srcHash` quand la taille et la date ne suffisent pas à conclure) ; idem `D`.
- `S ≡ D` (identiques) ⇔ mêmes tailles et |mtime_S − mtime_D| ≤ tolérance (tolérance = max des deux côtés) ; avec
  `compareByHash`, mêmes tailles et même SHA-256 (calculé en lisant le fichier ; mis en cache dans l'état via
  `src_hash`/`dst_hash` tant que taille et date n'ont pas bougé). Dossiers : identiques s'ils existent des deux côtés.

| B | S | D | Situation |
|---|---|---|---|
| – | ✔ | – | nouveau côté source |
| – | – | ✔ | nouveau côté destination |
| – | ✔ | ✔ | S ≡ D → identique (RecordState) ; sinon **conflit** `ModifiedBothSides` (créé des deux côtés) |
| ✔ | ✔ | ✔ | ni S ni D changés → identique ; S seul changé → S modifié ; D seul changé → D modifié ; les deux changés → S ≡ D ? RecordState : **conflit** `ModifiedBothSides` |
| ✔ | – | ✔ | D inchangé → supprimé côté source ; D changé → **conflit** `DeletedOnOneSide` |
| ✔ | ✔ | – | S inchangé → supprimé côté destination ; S changé → **conflit** `DeletedOnOneSide` |
| ✔ | – | – | disparu des deux côtés → ForgetState |

Fichier d'un côté et dossier de l'autre sous la même clé → conflit `ModifiedBothSides`, jamais résolu automatiquement
sauf choix explicite. La raison de conflit `RenamedOnDestination` n'est pas utilisée : un renommage n'est jamais un conflit.

**Fichiers renommés ou déplacés** (26/12/2026, `sync/Renames.kt`) : en À double sens (dans les deux sens), Envoi miroir et
Réception miroir, un fichier renommé d'un côté est renommé de l'autre au lieu d'y être recopié puis supprimé. Un dossier
renommé = chacun de ses fichiers renommé, puis l'ancien dossier retiré comme tout dossier supprimé. Au moindre doute :
copie et suppression, comme avant.
- *Paire* : l'ancien est disparu d'un côté et **inchangé** en face ; le nouveau est absent de l'état et d'en face. Preuve :
  même taille (> 0) et même date que l'état, du côté où il a été renommé, à la tolérance de ce côté ; jamais avec une date
  inconnue ou une tolérance de 60 s ou plus (un fichier renommé **sur** un FTP sans MLSD est donc recopié ; renommé sur le
  téléphone, il est bien renommé en FTP). Avec « Comparer par empreinte », le contenu du nouveau est lu et doit avoir
  l'empreinte notée dans l'état.
- *Plusieurs possibles* (rafale, copie d'un fichier toujours là) : seul un nom de fichier identique et unique les départage.
- *Rien n'est renommé* quand deux fichiers échangent leurs noms (ce sont deux fichiers modifiés), quand seule la casse
  change sur un côté qui l'ignore (même clé), ou quand un nom est filtré.
- *Renommé pareil des deux côtés* : seul l'état change (`RecordState` et `ForgetState`, dans une même transaction). C'est
  aussi ainsi qu'une synchro coupée entre le renommage et l'écriture de l'état se retrouve.
- *Exécution* (`renameFile`) : nouveau fichier et ancien nom revérifiés, noms refusés et dossiers réels traités comme pour
  une copie, renommage **sans remplacement**, réponse perdue reconnue, état ancien → nouveau en une transaction. Si le
  renommage ne se peut pas (refusé par le stockage, fichier changé ou nom pris entre-temps), le nouveau est copié (§5.7),
  puis l'ancien supprimé **seulement une fois la copie faite**, avec les vérifications d'une suppression. Nom interdit en
  face : fichier en erreur, l'ancien reste.
- *Affichage* : « N fichiers à renommer » dans l'Analyse, avec le côté et la liste « ancien → nouveau » ; « renommés » au bilan, dans l'historique, la
  notification de fin et le CSV (`runs.renamed`). Ni envoyés, ni reçus, ni supprimés, et sans octets.

### 5.3 Table de décision par méthode

Les 7 méthodes (`SyncMethod`, libellés exacts de l'interface) :

| Méthode | Sens | Supprime ? |
|---|---|---|
| À double sens (TwoWay) | téléphone ↔ distant | oui, dans les deux sens (version gardée) |
| Envoyer uniquement (SendOnly, défaut) | téléphone → distant | jamais ; une modification faite seulement sur le distant n'est pas écrasée |
| Envoyer puis supprimer (SendThenDelete) | téléphone → distant | sur le téléphone, après copie vérifiée |
| Envoi miroir (SendMirror) | téléphone → distant, le distant devient identique | sur le distant (version gardée) |
| Réception uniquement (ReceiveOnly) | distant → téléphone | jamais |
| Réception puis suppression (ReceiveThenDelete) | distant → téléphone | sur le distant, après copie vérifiée |
| Réception miroir (ReceiveMirror) | distant → téléphone, le téléphone devient identique | sur le téléphone (version gardée) |

Méthodes d'envoi (S = téléphone envoie, D = distant reçoit), politique « Me demander ». Les réceptions sont exactement la
colonne d'envoi correspondante lue en miroir (S ↔ D, `CopyToDestination` ↔ `CopyToSource`, etc. ; test
`DecisionsTest` « une méthode de réception est exactement sa méthode d'envoi retournée »).

| Situation | Envoi miroir | À double sens | Envoyer uniquement | Envoyer puis supprimer |
|---|---|---|---|---|
| nouveau / modifié côté S | CopyToDestination | CopyToDestination | CopyToDestination | MoveToDestination |
| nouveau côté D | DeleteOnDestination (version gardée) | CopyToSource | rien (pas compté « identique » : il n'est que d'un côté) | rien |
| modifié côté D, S inchangé | CopyToDestination (D réécrit, version gardée) | CopyToSource | rien | **conflit** (politique) |
| supprimé côté S | DeleteOnDestination (version gardée) | DeleteOnDestination (version gardée) | rien ; état oublié | rien ; état oublié |
| supprimé côté D | CopyToDestination | DeleteOnSource (version gardée côté S) | CopyToDestination | MoveToDestination |
| `ModifiedBothSides` (dont créé des deux côtés, différent) | pas de conflit : S gagne | politique (§5.5) | politique, « Stockage gagne » = rien | politique (rien n'est supprimé sans arbitrage) |
| `DeletedOnOneSide` (S supprimé, D modifié) | DeleteOnDestination | politique | rien | rien |
| `DeletedOnOneSide` (D supprimé, S modifié) | CopyToDestination | politique | CopyToDestination | MoveToDestination |
| dossier nouveau côté S | MkdirOnDestination | MkdirOnDestination | MkdirOnDestination | MkdirOnDestination |
| dossier nouveau côté D | DeleteOnDestination (après son contenu) | MkdirOnSource | rien | rien |
| identique / convergé | RecordState | RecordState | RecordState | fichier : MoveToDestination (vérifier puis supprimer seulement) ; dossier : rien |
| fichier contre dossier | conflit | conflit | conflit | conflit |

**« … puis supprimer » / « … puis suppression »** (`DefaultSyncEngine.moveAction`) :
- copie sûre (§5.7), puis **revérification** du fichier reçu (taille ; SHA-256 des deux côtés avec « Comparer par
  empreinte ») avant de supprimer chez l'expéditeur ; l'expéditeur est restatté juste avant : modifié pendant l'envoi →
  gardé, conflit à la synchro suivante ;
- le receveur a **déjà une autre version** (créée ou modifiée de son côté) → conflit, **rien n'est supprimé** ; « Téléphone
  gagne » / « Stockage gagne » / « Garder les deux » s'appliquent comme en Envoyer uniquement (la version écartée chez
  le receveur part dans `.allsync/versions`) ;
- déjà présent et identique (même taille et date, même empreinte avec l'option) → vérification puis suppression seule,
  sans recopie (non compté « envoyé ») ;
- pas d'état gardé : après la suppression, l'état du fichier est oublié (le receveur garde le fichier, la suite le voit
  « nouveau côté D » = rien) ;
- **coupure** entre la copie et la suppression : l'état est écrit avant la suppression ; à la reprise (même plan) ou à
  la synchro suivante (fichier « identique »), on vérifie puis on supprime, sans recopier ;
- les sous-dossiers vidés par les suppressions sont retirés en fin d'exécution (les plus profonds d'abord, seulement
  s'ils sont vides) ; **jamais la racine du job**, ni `.allsync/` ; un dossier déjà vide avant n'est pas touché.

Garde-fous **obligatoires** (refus de l'exécution → `Failed` avec `Unexpected("garde-fou …")`, rien n'est touché,
l'utilisateur relance après vérification) :
- **Suppression massive** (À double sens et miroirs) : si le plan supprime > 50 % des fichiers connus d'un côté **et**
  > 100 fichiers (ou tout un côté), on ne l'exécute pas sans confirmation explicite (« Synchroniser N fichiers » depuis
  l'Analyse vaut confirmation ; une synchro automatique, elle, s'arrête). Message : « … sur le stockage distant » ou
  « … sur le téléphone ». Les suppressions après transfert de « … puis supprimer » n'y sont **pas** soumises (elles
  suivent une copie vérifiée) ; le garde-fou « côté vidé » non plus (un téléphone vidé par la méthode est normal).
- **Première suppression après un changement de méthode** : un job « … uniquement » laisse du côté qui reçoit des fichiers
  que l'autre n'a plus, et « … puis supprimer » les y a tous rangés. En miroir, ou en À double sens quand l'état les connaît encore (dossier vidé entre-temps), ils
  seraient supprimés d'un coup. Avec `last_success_at` = 0 (§3.2), la moindre suppression arrête la synchro comme une
  suppression massive (même échec, même passage par l'Analyse). Levé par une synchro confirmée depuis une Analyse qui
  montrait des suppressions, ou finie sans suppression et sans rien d'illisible ou d'inconnu (`SyncPlan.incomplete`) ;
  ensuite, les suppressions sont ordinaires. Tant que la synchro
  confirmée n'est pas finie, `last_success_at` = 1 (`DELETIONS_APPROVED`) : coupée par le système, elle se reprend sans
  redemander (celles montrées seulement, voir plus bas) ; arrêtée par l'utilisateur, même après une reprise, la revue revient. Un changement d'adresse ou de dossier
  garde la revue à faire.
- **Confirmation gardée jusqu'à la fin** (décidé le 26/12/2026) : les suppressions (et les côtés vidés) confirmées depuis
  l'Analyse sont notées dans `noBackupFilesDir/confirmed-deletions/<job>.bin` (`ConfirmedDeletions`). Une synchro coupée par
  le système ou par le réseau les finit à la reprise sans les redemander. Seulement celles-là : même côté, même nom, même
  taille et même date ; les garde-fous comptent tout le reste comme si elles étaient déjà faites, et la première suppression
  non montrée après un changement de méthode arrête de nouveau la synchro. La confirmation ne passe qu'à l'exécution qui
  reprend la coupée ; elle tombe avec un arrêt par l'utilisateur, un autre échec, 24 h, des réglages ou une adresse de
  stockage changés.
- **Côté vidé** (décidé le 22/12/2026) : liste vide d'un côté, lue sans erreur, alors que l'état en connaît > 0 fichiers.
  « Envoyer uniquement » avec un téléphone vidé : rien n'est copié ni supprimé, la synchro réussit et l'état est gardé. Dans
  tous les autres cas (autre méthode, côté qui reçoit, les deux) : `FolderEmptied`, rien n'est touché ; l'Analyse montre
  ce qui serait fait (`SyncPlan.emptiedSides`) et « Synchroniser » depuis cet écran le confirme. Les deux dossiers sont
  alors relus : revenu entre-temps → synchro normale ; une suppression qui n'était pas montrée → de nouveau refusé.
  Racine absente, refusée ou injoignable → échec comme avant, jamais « vide » ; ce qui ne se lit pas est inconnu.
- Chaque suppression est revérifiée à l'exécution contre la méthode (`allowed`) : `DeleteOnDestination` seulement en
  À double sens / Envoi miroir, `DeleteOnSource` seulement en À double sens / Réception miroir, `RenameOnDestination` et
  `RenameOnSource` aux mêmes conditions, `MoveTo*` seulement pour
  la méthode « … puis supprimer » du même sens. Envoyer / Réception uniquement : aucune suppression ni déplacement
  (assertion, `DecisionsTest`).
- Un **renommage** n'est pas une suppression : ces garde-fous ne le comptent pas. Les vraies suppressions du même plan sont
  comptées comme avant.
- Jamais d'écriture ni de suppression hors de la racine du job, jamais dans `.allsync/` sauf la gestion des versions.

**Dossier partagé par deux jobs** (décidé le 26/12/2026, `data/model/JobOverlap.kt`). À l'enregistrement d'un job depuis
l'assistant, si un de ses dossiers est le même qu'un dossier d'un autre job, dedans, ou le contient, et que l'un peut y
supprimer des fichiers de l'autre, un dialogue nomme l'autre job, le dossier et le risque : « Enregistrer quand même » ou
« Modifier » (rien n'est enregistré).
- Même endroit : même stockage, ou même type, hôte et port, le partage ou le dossier de base comptant dans le chemin (pas
  le compte) ; casse ignorée sur le téléphone et en SMB, comme le moteur.
- Peut supprimer du côté partagé : un miroir qui y reçoit et « … puis supprimer » qui y prend ses fichiers, toujours ; « À
  double sens », sauf si l'autre job ne fait qu'y lire (« … uniquement ») : il ne reporte que des suppressions voulues.
- Pas de question si le job du dossier du dessus exclut l'autre dossier par ses filtres, ni face à un job à recréer.
- Demandé pour un nouveau job, un job recréé, un dossier ou une méthode qui changent ; pour une autre modification,
  seulement si le partage est nouveau (un filtre retiré). « Dupliquer » ne demande rien : la question vient en changeant le dossier ou la méthode de la copie. Ni l'import d'une configuration ni un changement d'adresse de stockage ne posent la question.

### 5.4 Filtres glob

Motifs relatifs à la racine du job, séparateur `/`, insensibles à la casse si un côté l'est. `*` = tout sauf `/` ;
`**` = n'importe quel nombre de dossiers ; `?` = un caractère sauf `/` ; `[abc]` classes (vide ou à l'envers, comme
`[2019-05]` : prise comme du texte). Tout motif non vide compte, `#recycle/` compris : pas de syntaxe de commentaire. Un motif **sans `/`**
s'applique au nom à n'importe quelle profondeur (`*.tmp`) ; avec `/` il s'ancre à la racine (`Photos/2025/**`). `/` final
= dossier seulement (`.thumbnails/`, `cache/`). Inclusion vide = tout ; un fichier passe s'il correspond à au moins une
inclusion (un dossier est parcouru s'il peut contenir une inclusion) et à aucune exclusion ; l'exclusion gagne. Toujours
exclus, sans tenir compte de la casse : `.allsync` (dossier ou fichier), `*.allsync-part`, `.allsync-swap-*`, et, des deux
côtés, les noms qu'Android donne à la corbeille de la galerie et aux fichiers en cours d'écriture
(`.trashed-<échéance>-…`, `.pending-<échéance>-…`). Les fichiers filtrés sont comptés « Ignorés » et **jamais**
supprimés, même en Miroir. Code : `sync/Glob.kt` (lot C), testé.

### 5.5 Politique de conflit (validée Q28)

Choix par conflit (`conflicts.choice`, écran Analyse) prioritaire ; sinon la politique du job :

| Politique | Effet |
|---|---|
| Ask (« Me demander ») | `Conflict` : rien n'est touché, le conflit reste « À trancher » (Analyse, alerte tableau de bord). |
| NewestWins | la date la plus récente gagne ; égalité → Ask. Une suppression n'est jamais « plus récente » : `DeletedOnOneSide` → Ask. |
| LocalWins (« Téléphone gagne ») | la version du téléphone part vers le distant (ou suppression côté distant si supprimée sur le téléphone), version gardée ; en Réception uniquement / puis suppression : rien. |
| RemoteWins (« Stockage gagne ») | la version du distant vient sur le téléphone (ou suppression côté téléphone) en À double sens et en réception ; en Envoyer uniquement / puis supprimer : rien. |
| KeepBoth (« Garder les deux ») | `KeepBoth` : la version D est renommée `nom (conflit AAAA-MM-JJ HHmm).ext` (date de la version D, heure locale, suffixe ` 2`, ` 3`… si pris) ; puis S → D sous le nom d'origine ; en À double sens, la copie renommée est aussi copiée côté S. En réception, c'est la version du téléphone qui est renommée (miroir). Avec « … puis supprimer », l'original est ensuite supprimé chez l'expéditeur. Supprimé d'un côté → on recopie la version restante (pas de perte). |

Choix explicites : `Local` = LocalWins, `Remote` = RemoteWins (même en Envoyer / Réception uniquement : c'est
l'utilisateur qui décide, la copie dans l'autre sens est alors autorisée), `Both` = KeepBoth. Les miroirs n'ont pas de
conflit (sauf fichier contre dossier). Un conflit appliqué est supprimé de la table ; un conflit dont les deux
côtés sont redevenus identiques aussi.

Un choix ne vaut que pour ce qui était affiché : si la raison du conflit ou la taille / la date / l'existence d'une des
deux versions a changé depuis, il est oublié et le conflit revient « À trancher » (ou à la politique du job).

### 5.6 Ordre du plan
1. `MkdirOn*` (parents d'abord), puis `RenameOn*` ; 2. `KeepBoth` ; 3. copies `CopyTo*` (petits fichiers d'abord ? non : ordre des
chemins, pour un journal lisible) ; 4. `Delete*` de fichiers ; 5. `Delete*` de dossiers (enfants d'abord) ;
6. `RecordState`/`ForgetState` (écrits pendant la phase Comparing directement, sans run_item).

### 5.7 Écriture sûre (une seule implémentation, dans le moteur)

Copie de `rel` de X vers Y :
1. Revérifier X (`stat`) : taille/date ≠ celles du plan (`expected_modified`) → l'action est replanifiée à la prochaine
   exécution (Skipped, pas d'erreur) ; revérifier Y : changé depuis l'analyse → Skipped + conflit. Sur un nouvel essai, Y
   peut aussi être ce que l'essai précédent y a mis (réponse du renommage perdue : même taille et date que notre
   temporaire, qui n'existe plus) → fait.
2. `mkdirs(parent)` côté Y. Le dossier garde le nom qu'il a déjà côté Y s'il n'en diffère que par la casse ou la forme
   Unicode. Vers le téléphone, un fichier de plus de 16 Mio qui ne tient pas (avec 16 Mio de marge) est refusé
   (`NoSpace`) sans rien écrire et sans compter dans les trois `NoSpace` de suite du §5.8.
3. Temporaire `parent/.<nom>.<marque>.allsync-part` (`<marque>` = 8 chiffres hexadécimaux tirés de l'installation et du
   job, toujours les mêmes ; nom tronqué si > `maxNameBytes`) ; `upload(temp, X.openRead(path, offset),
   append = offset > 0)` ; checkpoint `run_items.temp_path`/`bytes_done` toutes les 4 Mio.
   Plus de place → le temporaire partiel est supprimé.
   Un nom refusé par Y (caractère interdit, trop long), du fichier ou d'un de ses dossiers → erreur NameNotAllowed sans
   rien envoyer ; un fichier absent de Y pour cette raison n'est jamais supprimé de X.
   SMB seulement, aussi refusés : un élément du chemin qui finit par « . » ou une espace, et les noms d'appareils DOS que
   Samba 4.19 traite pareil (AUX, CON, NUL, PRN, COM1 à 4, LPT1 à 4, avec ou sans extension). Samba les accepte mais les
   montre sous un autre nom (« CSHOFG~F ») : le client redemande alors le vrai nom (`RemoteEntry.alias`), et ce qu'une
   version 0.4 a déjà envoyé est reconnu. Si elle l'a aussi recopié en face sous ce faux nom, aucun des deux n'est copié
   ni supprimé tant que cette copie n'est pas renommée ; elle est signalée.
4. Vérifier : taille du temporaire = taille source ; avec `compareByHash`, SHA-256 calculé pendant la lecture =
   relecture du temporaire (sinon on se fie à la taille).
5. `setModified(temp, X.modifiedAt)` (si `capabilities.setModified`) ; sinon on mémorisera la date relue.
   Y créé ou modifié par quelqu'un d'autre pendant l'envoi → temporaire supprimé, Skipped + conflit, rien n'est écrasé
   (sauf en Miroir, où l'autre version est remplacée et gardée comme au point 6).
6. Si Y existe et `keepVersions > 0` : `rename(Y, .allsync/versions/<rel>/<nom>.<AAAAMMJJ-HHmmss>.<ext>)` (dossiers
   créés au besoin) ; si `keepVersions = 0` : rien n'est gardé (c'est le choix de l'utilisateur).
7. Remplacement : `rename(temp, final, replace = true)` si `atomicReplace` (ou si le final n'existe plus) ; sinon
   échange en trois temps : `rename(final, .allsync-swap-<marque>.<rand>-<nom>)` → `rename(temp, final)` → `delete(swap)` (en cas
   d'échec au 2ᵉ temps, on remet `swap` à sa place). Si ce nom dépasse `maxNameBytes`, l'original garde le sien dans un
   dossier `.allsync-swap-<marque>.<rand>/` : son nom n'est jamais raccourci.
8. `stat(final)` ; écrire `job_file_state` avec les deux côtés (date relue côté Y si setModified a échoué).

Suppression de `rel` côté Y : revérifier Y (inchangé depuis le plan, sinon Skipped + conflit) ; `keepVersions > 0` →
déplacer vers `.allsync/versions/…` ; sinon `delete`. Dossier : seulement s'il est vide après ses enfants (sinon
Skipped, rien de forcé). Puis `deleteTree` de l'état.

Versions : `.allsync/versions/<rel>/` à la racine **du côté écrit** ; on en garde au plus `keepVersions` par fichier
(les plus anciennes supprimées en Finalizing) ; elles ne sont jamais synchronisées (exclues des deux côtés).
Celles de plus de 30 jours sont supprimées, fichiers disparus compris, même avec `keepVersions = 0` : une fois par jour
au plus, à la première synchro du jour (UTC) réussie sans erreur ni conflit. L'âge vient de l'horodatage du nom, jamais de
la date du fichier ; seul un nom de version exact, dans le dossier du fichier d'origine, est supprimé. Un nom trop long est
raccourci en gardant l'horodatage (avant le 22/12/2026 il pouvait le perdre : ces versions-là restent).

Restes (`…allsync-part`, `.allsync-swap-*`) : ceux de ce job (même marque) sont nettoyés ou remis en place tout de suite.
Ceux d'un autre job, d'un autre téléphone ou d'une version 0.4 sont peut-être en cours d'écriture : un temporaire n'est
supprimé que s'il est plus vieux de 7 jours que le fichier le plus récent du même stockage et n'a pas bougé pendant l'exécution ;
un original mis de côté n'est remis que s'il manque encore après 5 s. Un original qui n'a pas pu être remis est traité
comme inconnu, jamais comme supprimé. Une version 0.4 raccourcissait les noms trop longs : l'original n'est remis que
si un fichier connu (état ou autre côté) redonne exactement ce nom ; sinon il reste en place, il est signalé, et les
fichiers du dossier qui commencent pareil sont inconnus (ni copie ni suppression, d'aucun côté). « … puis supprimer » : un temporaire dont le fichier n'est plus d'aucun côté est
peut-être la dernière copie (coupure de courant) ; il est gardé, et signalé s'il est de ce job.

### 5.8 Erreurs pendant la synchro
- Erreur `connectionLevel` → arrêt, `Failed`. Stockage injoignable : les copies commencées
  restent notées avec leur temporaire, et la synchro suivante (nouvelle exécution, nouvelle analyse ; mêmes réglages,
  moins de 24 h) les continue. L'échec nomme toujours le stockage distant, qu'il soit lu ou écrit.
- Erreur de fichier (NotFound, AccessDenied, NoSpace sur un fichier, NameNotAllowed, Busy…) → `run_items.Failed`
  avec `FileErrorKind`, `errors++`, on continue. `NoSpace` 3 fois de suite → arrêt `Failed(NoSpace)`.
- Erreur transitoire (`Io`, `Protocol`, `Busy`) : 2 nouveaux essais (1 s puis 5 s) avant Failed ; pareil pour la liste d'un
  dossier pendant le parcours (20 nouveaux essais au plus par côté).
- Nom refusé côté Y (`forbiddenNameChars`, longueur) : détecté au plan → Failed `NameNotAllowed` sans tentative.

### 5.9 Reprise, pause, annulation
- **Pause** : `RunControl.checkpoint()` suspend ; `runs.state = Paused`. La pause ne libère pas le job UIDT (simple).
  Au milieu d'un fichier, au bout de 20 s, le transfert est fermé (le serveur finirait par le couper) ; à la reprise, la
  copie continue le temporaire si les deux côtés le permettent, sinon recommence, sans compter comme une erreur.
- **Pause et arrêt par le système** (décidé le 26/12/2026) : la pause est écrite sur le téléphone (`PausedRuns`, tenu par
  `RunRegistry`). Service arrêté, processus tué, téléphone redémarré : la synchro reste en pause, montrée comme telle là où
  elle en était (`SyncRun.atRest`), et rien ne la relance : `tryStart` refuse le job, donc ni reprise, ni planification, ni
  nouveau fichier, ni « Tout lancer ». « Reprendre », « Synchroniser » ou une Analyse confirmée lèvent la pause ;
  « Arrêter » abandonne l'exécution comme un arrêt utilisateur (`SyncEngine.abandon`). Changer la méthode, les filtres, les
  dossiers ou l'adresse du stockage arrête la synchro en pause comme une synchro qui tourne ; supprimer le job aussi ;
  renommer ou désactiver le job ne la touche pas. La pause n'expire pas : après 24 h, elle attend toujours, et « Reprendre »
  fait une synchro normale (nouvelle comparaison) au lieu de continuer l'ancienne.
- **Arrêt utilisateur** : l'exécutant appelle `registry.requestStop(jobId, User)` puis annule la coroutine ; le moteur,
  dans `finally` / `withContext(NonCancellable)`, passe la ligne en `Cancelled`, garde les fichiers déjà copiés et leur
  état, laisse le `.allsync-part` (supprimé au prochain passage).
- **Arrêt système** (`onStopJob`, `onTimeout`, worker arrêté, contraintes perdues) : `requestStop(System)` → `Interrupted`.
- **Processus tué** : la ligne reste `Running` ; au démarrage suivant elle est traitée comme `Interrupted`.
- **Reprise** (`SyncEngine.run` voit une exécution non finie du job) : même `run_id`, état `Running`, trigger d'origine
  conservé ; reconnexion, puis on ne rejoue que les `run_items` Pending (chacun revérifié au 5.7-1) ; un `temp_path`
  avec `bytes_done > 0` reprend en ajout si `resumeRead` (X) et `resumeWrite` (Y) et que ses 16
  derniers Mio sont ceux de la source, sinon recommence. Un plan confirmé depuis l'Analyse remplace l'exécution
  interrompue (Cancelled), dont il reprend les temporaires. Les Done ne sont
  pas refaits (l'état est déjà écrit). Pas de rescan complet à la reprise (gain de temps) ; le prochain passage normal
  rattrapera ce qui a changé entre-temps.

### 5.10 Bilan
`Success` (errors = 0, plus aucun conflit Ask), `Partial` (errors > 0), `Conflicts` (conflits « À trancher » restants,
prioritaire sur Partial), `Failed` (connexion, garde-fou, racine absente…). `RunFailure` : `StorageUnreachable`,
`AuthRejected`, `IdentityChanged`, `CertificateMismatch`, `FolderMissing`, `NoSpace`, `AllFilesAccessMissing`, `LocalNetworkDenied`,
`Interrupted`, `Unexpected`. `mainErrorKind` = `FileErrorKind` la plus fréquente. `jobs.setLastRun(…, successAt)` avec
`successAt` non nul sauf Failed. Avancement émis au plus toutes les 250 ms et à chaque fichier fini (`SyncProgress`,
`recent` = 20 derniers `ActivityItem`).

### 5.11 SHA-256 (option « Comparer par empreinte »)
Calculé en flux (`MessageDigest`, tampon 256 Kio) pendant la lecture d'une copie ; au scan, seulement pour les paires
de même taille dont les dates diffèrent au-delà de la tolérance ou dont l'état n'a pas d'empreinte à jour. Très
coûteux sur un serveur distant : l'option le dit déjà dans Nouveau job 3.

---

## 6. Exécution en arrière-plan (lot D)

Contrats : `exec/RunRegistry` (fait), `exec/SyncRunner` (fait), `exec/SyncLauncher` + `InProcessSyncLauncher` (fait),
`exec/SyncScheduler` (interface), `exec/SyncNotifier` (interface).

### 6.1 « Synchroniser » (lancée par l'utilisateur) — `AndroidSyncLauncher : SyncLauncher`
- **Android 14+ (API 34)** : job **UIDT** : `JobInfo.Builder(id, SyncTransferJobService).setUserInitiated(true)
  .setRequiredNetwork(NetworkRequest sans NET_CAPABILITY_INTERNET/VALIDATED — un NAS sans Internet doit marcher)
  .setEstimatedNetworkBytes(…)`, `RUN_USER_INITIATED_JOBS`. `onStartJob` → `setNotification(…,
  JOB_END_NOTIFICATION_POLICY_DETACH)` puis `runner.run(jobId, trigger, plan)` dans la portée du service ;
  `onStopJob` → `requestStop(System)` + annuler, renvoie `true` (reprogrammer). Le plan d'analyse est transmis par une
  table en mémoire (id → plan), pas par l'extras.
- Si le job UIDT est refusé (app pas au premier plan, `RESULT_FAILURE`) ou API < 34 (minSdk 31) : **service au premier
  plan** `SyncForegroundService` type `dataSync`, notification de progression, `onTimeout(startId, type)` (API 35+,
  limite 6 h / 24 h) → `requestStop(System)` puis `stopSelf()` dans les secondes qui suivent ; reprise planifiée en
  WorkManager (one-time, contraintes réseau) avec `RunTrigger.Resume`.
- Une synchro **lancée par l'utilisateur** et interrompue par le système est reprise même si la synchronisation en
  arrière-plan est coupée ou le job en pause (décision du 22/12/2026) ; une synchro automatique, non. Dans ces deux cas,
  seulement si la dernière activité connue de l'exécution a moins de 24 h : plus vieille, elle est fermée (échec
  `Interrupted`, visible dans l'historique, sans alerte ni notification) et rien ne part (`ManualResume`). Un arrêt par
  l'utilisateur n'est jamais repris.
- « Tout lancer » : file séquentielle dans le même job/service. La file est aussi écrite sur le téléphone (`WaitingRuns`) :
  après un redémarrage ou un processus tué, les jobs qui attendaient encore partent par WorkManager au prochain démarrage
  de l'app, si la demande a moins de 24 h et si le job n'est pas en pause. « Synchroniser » un job qui attend le sort de
  la file et le lance tout de suite, une seule fois.
- **Lancée à la main en données mobiles** (décision du 26/12/2026) : si « Wi-Fi uniquement » du job ou Réglages › Données
  mobiles la réserverait au Wi-Fi (`SyncConstraints.of`), « Tu es en données mobiles » demande avant de lancer
  (« Synchroniser » / « Annuler »), depuis le Détail, l'Analyse et « Tout lancer » (une seule fois pour tous ; refusé, rien
  ne part). Un seul endroit : `rememberManualStart`. Un Wi-Fi facturé à l'usage (partage de connexion) pose la même
  question avec son propre titre ; rien n'est demandé hors ligne, sur un réseau libre, ni pour un VPN sans données mobiles
  dessous. Accepté, tout se passe comme avant. « Reprendre » ne le
  demande que si Android avait arrêté la synchro pendant sa pause (elle est relancée).
- `pause/resume/stop` → `RunRegistry` (+ annulation de la coroutine pour stop).
- Écran Synchro en cours : une synchro arrêtée depuis la notification ou interrompue par le système n'a pas de
  résultat ; la page se ferme après 1,5 s avec « Synchro arrêtée » ou « Synchro interrompue » (`runs.state`).

### 6.2 Notification de progression (canal « Synchro en cours », priorité basse)
Titre = nom du job, texte = « 62 % · 12,4 Mo/s · 3 min restantes », barre de progression, actions « Pause »/« Reprendre »
et « Arrêter » (PendingIntent → récepteur → registry). Tap → ouvre Synchro en cours. Mise à jour au plus 1/s.
Le pourcentage et la barre sont les mêmes partout (notification, Synchro en cours, carte du job, Accueil) : en volume
copié, plus 512 Kio par action, pour que les suppressions et les renommages comptent aussi : 100 % n'arrive qu'une fois
tout fait (décision de Thomas, 01/01/2027).
Affichée pour **toute** synchro, automatique et courte comprise, dès qu'elle commence et jusqu'à sa fin. Sans premier plan
(synchro automatique courte, ou premier plan refusé par Android), c'est une notification ordinaire : elle s'efface
d'elle-même après 15 min sans mise à jour (processus tué), ou au démarrage suivant de l'app.
Fin (« Notifier à la fin ») : canal « Résultats » ; `NotifyWhen.Always` → toujours, `OnError` → Failed/Partial/Conflicts,
`Never` → rien ; et seulement si Réglages › « Conflits et erreurs » est actif pour les erreurs.

### 6.3 Synchros automatiques — `WorkSyncScheduler : SyncScheduler`
- Par job actif avec `scheduled` : `PeriodicWorkRequest<SyncWorker>(interval)` unique (`"sync-<jobId>"`,
  `UPDATE`), contraintes : réseau `UNMETERED` si `wifiOnly` (sinon `CONNECTED`, et Réglages › Données mobiles :
  Jamais = toujours UNMETERED), `setRequiresCharging(chargingOnly)`, `setRequiresBatteryNotLow(true)`. Écrit
  `jobs.next_run_at` (= dernière exécution + intervalle, arrondi). Réglage global « Synchronisation en arrière-plan »
  coupé → tout est annulé.
- **« Chaque jour à une heure précise »** (v0.8 ; `jobs.daily_at`, minutes depuis minuit, heure du téléphone) : WorkManager
  seul attendrait des heures la nuit (Doze). Une alarme (`DailyAlarms`) confie à l'heure dite une synchro unique à
  WorkManager (`"daily-<jobId>"`, `RunTrigger.Scheduled`), avec les contraintes habituelles du job : elle part dès qu'elles
  sont remplies.
  - Alarme exacte (`setExactAndAllowWhileIdle`) si `canScheduleExactAlarms()` : vrai sans autorisation quand l'app est
    exemptée d'optimisation de batterie. Sinon `setAndAllowWhileIdle`, à peu près à l'heure. Pas de
    `SCHEDULE_EXACT_ALARM` ni `USE_EXACT_ALARM`.
  - Le prochain passage et le dernier déjà parti sont écrits sur le téléphone (`DailySlots`). Alarme reposée au démarrage
    du téléphone et de l'app, au retour dans l'app, après une mise à jour, un changement d'heure ou de fuseau, et par
    l'entretien quotidien. Un passage manqué (téléphone éteint, app arrêtée de force) part une fois, quel que soit le
    nombre de jours ; un passage qui attend encore ses contraintes le lendemain vaut pour les deux
    (il part même si celui de la veille a été fini entre-temps).
  - Un seul passage par date : à 02:30, 03:30 le jour où l'heure saute, la première des deux quand elle se répète.
  - Une synchro manuelle ne remplace pas celle du jour ; si elle tourne encore à l'heure dite, celle du jour réessaie
    ensuite (5, 10, 20 min…). Coupée par Android puis finie par une reprise, celle du jour ne repart pas.
  - `jobs.next_run_at` = l'heure du passage qui attend, sinon le prochain ; « Prochaine synchro » n'affiche jamais une heure
    passée. Autre heure, intervalle, job désactivé ou supprimé, arrière-plan coupé : ni alarme ni synchro en attente ne
    restent (passer d'un intervalle à une heure fixe ne perd pas une synchro en cours : une reprise la finit).
- `SyncWorker` : `runner.run(jobId, Scheduled)` ; long → `setForeground(ForegroundInfo(…, FOREGROUND_SERVICE_TYPE_DATA_SYNC))`
  quand le plan dépasse ~50 Mo ou 200 fichiers ; `onStopped`/`stopReason` → `requestStop(System)` (reprise). Échec
  transitoire (`shouldRetry`) → `Result.retry()` (backoff exponentiel 5 min) et `runs.retry_at`.
- « À chaque nouveau fichier » : source = Téléphone → `ContentUriTriggers` sur `MediaStore.*.EXTERNAL_CONTENT_URI`
  (DCIM/Images/Vidéos) via un `OneTimeWorkRequest` avec `addContentUriTrigger(…, true)`,
  `setTriggerContentUpdateDelay(30 s)`, `setTriggerContentMaxDelay(2 min)`, réenfilé à chaque passage ; un média
  supprimé ne lance la synchro que si la méthode reporte les suppressions du téléphone (double sens, envoi miroir).
  « Wi-Fi », « en charge » ou données mobiles changés : ce qui attend prend les nouvelles contraintes sur place
  (`updateWork`), un passage en cours finit avec les siennes, sans être coupé. Autres
  dossiers : `FileObserver` seulement tant que l'app vit (limite connue, notée). Source distante : non proposé
  (l'interface masque l'option).
- Un job mis en pause pendant sa synchro (§5.9) ne part pas : le passage se termine sans rien faire, la planification et
  les déclencheurs restent en place.
- **Stockage corrigé** (décidé le 26/12/2026) : après l'enregistrement d'un mot de passe, d'une clé, d'une identité ou d'une
  adresse, chaque job actif dont la dernière synchro a échoué à cause de ce stockage (`AuthRejected`, `IdentityChanged`,
  `IdentityUnknown`, `CertificateMismatch` ; `StorageUnreachable` seulement si l'adresse change) part une fois
  (`"fixed-<jobId>"`, `RunTrigger.Retry`), avec ses contraintes et si la synchronisation en arrière-plan est active. Rien
  pour un job en pause, désactivé ou en cours, ni si le secret manque ou n'a pas pu être écrit. Plusieurs enregistrements
  pendant l'attente ne donnent qu'une synchro ; elle ne part plus si une autre a réussi entre-temps.
- `BootReceiver` (`BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`) → `rescheduleAll()` (WorkManager uniquement : pas de FGS
  dataSync depuis le démarrage) ; `TIME_SET`, `TIMEZONE_CHANGED` → `rearmDaily()` (heure fixe).
- **Tuile « Synchro auto »** des réglages rapides (`QuickTileService`, v0.8) : le même réglage que Réglages › En arrière-plan,
  « Activée » / « Désactivée », utilisable écran verrouillé ; un appui long ouvre les Réglages de l'app. Réglages ›
  « Ajouter la tuile » (Android 13+) la propose ; la ligne dit « Déjà dans les réglages rapides » une fois ajoutée.
- Worker de maintenance quotidien : purge de l'historique > 90 jours, `.allsync-part` orphelins laissés tels quels
  (le moteur les nettoie), reprise des exécutions Interrupted (one-time `RunTrigger.Resume`).
- Au démarrage de l'app : `rescheduleAll()` + exécutions non finies → reprise (WorkManager one-time).

### 6.4 Manifeste (lot D)
Déjà déclarées : `RUN_USER_INITIATED_JOBS`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`,
`RECEIVE_BOOT_COMPLETED`, `REQUEST_INSTALL_PACKAGES`, et `networkSecurityConfig` (clair autorisé : NAS en http/FTP ;
jamais de confiance aveugle TLS). Le lot D ajoute les composants : `SyncTransferJobService`
(`BIND_JOB_SERVICE`), `SyncForegroundService` (`foregroundServiceType="dataSync"`), récepteurs (boot, actions de
notification), `FileProvider` pour l'APK de mise à jour, et le `SystemJobService` de WorkManager s'il faut le surcharger.

---

## 7. Tableau de bord (onglet Accueil, maquettes A2, minimaliste depuis le 20/12/2026)

`AlertRules.summary(now, jobs, storages, history, permissions, running)` → `DashboardSummary(jobsTotal,
alerts, state, lastSyncAt)`. Alertes (`data/model/Dashboard.kt`), triées par priorité ; chacune a une gravité
(`AlertRules.severity`) :

| Alerte | Règle | Gravité | Action UI |
|---|---|---|---|
| `PermissionRevoked(AllFilesAccess)` | autorisation absente et ≥ 1 job actif qui en a besoin | **problème** | Réglages système |
| `PermissionRevoked(LocalNetwork / Notifications)` | idem | souci | Réglages système |
| `Conflicts(jobId, n)` | conflits « À trancher » | souci | « Trancher » → Analyse |
| `ChoicesToApply(jobId, n)` | tous les conflits du job tranchés, mais pas encore appliqués par une synchro | souci | « N choix à appliquer » → Analyse (« Synchroniser ») ; la carte du job le dit aussi, en orange |
| `JobInvalid(jobId, reason)` | job v0.1 à recréer | souci | « Recréer » → Nouveau job 1 |
| `RunFailed(jobId, …)` | dernière exécution Failed (sauf si déjà dite par l'alerte du stockage, même ignorée ; empreinte changée comprise) | **problème** | → Détail du job ; Analyse pour des suppressions ou un dossier vidé à confirmer ; page du stockage pour une identité jamais vérifiée ou changée |
| `FilesNotCopied(jobId, n, kind)` | dernière exécution réussie mais avec `errors > 0` | souci | → Détail (liste `fileErrors(runId)`) |
| `StorageUnreachable(storageId, lastSeen, jobs)` | Offline et (depuis > 24 h et utilisé par un job, ou la dernière synchro d'un job actif a échoué à cause de lui), et pas ignorée | **problème** | dialogue : Réessayer, Modifier, **« Ignorer »** (jusqu'à son retour ; ignore aussi les échecs de synchro dus à lui) |
| `StorageAuth(storageId)` | AuthError et utilisé | **problème** | → modifier le stockage |
| `LowSpace(storageId)` | libre < 5 % du total, utilisé par un job | **problème** | → Stockages |
| `MissedSchedule(jobId, n)` | ≥ 2 intervalles écoulés (30 min de marge) **et** ≥ 24 h depuis l'heure attendue = le plus tard de `next_run_at` et dernière exécution + intervalle (1 jour à heure fixe) ; un job « Wi-Fi uniquement » ou « en charge » est signalé aussi, après ce délai | souci | → Détail du job (+ conseil batterie) |

État d'ensemble (`AlertRules.state`) : rouge (problème) s'il y a au moins un problème, sinon orange (léger souci) s'il
y a au moins une alerte, sinon vert.

L'écran (validé par Thomas le 20/12/2026) : l'en-tête « AllSync » / « Bonsoir ! 3 jobs sur 4 à jour » avec Réglages,
puis au centre une grande étoile (184 dp, rotation lente arrêtée sans animations) : coche verte, `warning` orange
(couleur `warning` harmonisée au primaire) ou `error` rouge. Dessous : « Tout est à jour », « N point(s) à vérifier »
(orange) ou « N problème(s) » (rouge), toutes les alertes comptées ; « Dernière synchro il y a 8 min ». Une synchro en
cours : pastille « Documents se synchronise · 62 % » (→ Synchro en cours ; plusieurs : « 2 synchros en cours » →
Jobs). Orange ou rouge : « Voir » ouvre la feuille « À vérifier » (toutes les alertes, problèmes d'abord, chacune avec
son action). Plus de bande des stockages, d'activité récente ni de prochaine synchro sur l'Accueil.

« X jobs sur Y à jour » = jobs dont la dernière exécution n'est pas Failed et qui n'ont aucune alerte de job.
Recalcul à chaque changement + toutes les minutes. Autorisations relues par `SystemStatus.refresh()` à chaque `onResume`.

---

## 8. Secrets (lot D, `TinkSecretStore : SecretStore`)

- Clé Tink AES-256-GCM (`AndroidKeysetManager`, keyset dans des SharedPreferences dédiées `allsync_keyset`, clé
  maîtresse `android-keystore://allsync_master`, non exportable, **sans** authentification utilisateur — sinon pas de
  synchro en arrière-plan).
- Un fichier chiffré par stockage dans `noBackupFilesDir/secrets/<id>.bin` (AEAD, données associées =
  `"allsync-secret:<id>"` pour empêcher l'échange de fichiers), contenu = type + valeur. Écriture atomique (tmp + rename).
- Mot de passe de chiffrement d'un job (§4.6) : `secrets/job-<id>.bin`, données associées `"allsync-job-password:<id>"`.
- Déchiffrement impossible (`GeneralSecurityException`, clé perdue après restauration) → `get` renvoie null →
  `SecretMissing` → l'interface redemande le mot de passe.
- Écriture impossible (Keystore en panne, mémoire pleine) : le stockage est gardé et `saveStorage` lève
  `SecretNotSavedException` avec son id. Le formulaire reste ouvert, le dit, et « Enregistrer » reprend ce même stockage.
- Un secret n'est jamais donné à un autre serveur (`Storage.needsSecretAgain` : autre type, autre hôte, ou connexion
  chiffrée devenue claire) : sans nouveau secret tapé, « Tester » renvoie `StorageTestResult.RetypeSecret` sans rien
  envoyer, et « Enregistrer » efface l'ancien avant d'écrire la nouvelle adresse.
- Exclusions de sauvegarde : déjà toutes (`data_extraction_rules.xml`). Jamais de secret dans un export, un journal,
  un `toString` (`StorageSecret` masqué), une notification.
- `CharArray` effacés (`fill('\u0000')`) après usage quand c'est possible.

## 9. Découverte réseau (lot D, `LanDiscovery : DeviceDiscovery`)

- `NsdManager` (API 34+ : `registerServiceInfoCallback`, sinon `resolveService` sérialisé comme ART `LanScan.kt`
  l.157-206) sur `_smb._tcp` → SMB, `_sftp-ssh._tcp` et `_ssh._tcp` → SFTP, `_webdav._tcp` → WebDAV http,
  `_webdavs._tcp` → WebDAV https (TXT `path=` → `DiscoveredDevice.path`), `_ftp._tcp` → FTP. `MulticastLock` pendant la
  recherche.
- Sondage borné du sous-réseau Wi-Fi/Ethernet (/24 au plus, même si le masque est plus large) : connexions TCP 445,
  22, 21, 80, 443 avec délai 300 ms, 64 en parallèle, 8 s au total ; 80/443 ne donnent WebDAV que si `OPTIONS /`
  renvoie un en-tête `DAV:` (ou `/remote.php/dav` répond 401/207 → Nextcloud). Nom : NetBIOS NBSTAT sur UDP 137
  (port ART `LanScan.kt` l.363-382), sinon nom mDNS, sinon reverse DNS, sinon IP.
- `ACCESS_LOCAL_NETWORK` (Android 17) : si refusée, émettre `emptyList()` et finir (l'interface montre la carte
  d'autorisation). Fin ≈ 10 s ; dédoublonnage par (hôte, type).

## 10. Mise à jour, export, CSV

### 10.1 Mise à jour (lot D)
Portage de `ART/update/AppUpdater.kt` vers `update/GitHubAppUpdater : AppUpdater` : API
`https://api.github.com/repos/ToftMalone/AllSync/releases/latest`, comparaison `isNewerVersion`, APK
`*.apk` de la release, SHA-256 (`digest` de l'asset) vérifié, `PackageInstaller` session, `REQUEST_INSTALL_PACKAGES`.
Notes : section `<!-- fr …-->` ou corps. Aucune publication de release sans le « oui » de Thomas (CLAUDE.md).

### 10.2 Export / import JSON (lot E, `JsonConfigTransfer`)
```json
{ "format": "allsync-config", "version": 2, "exportedAt": "2026-12-20T21:30:00Z",
  "settings": { "theme": "System", "dynamicColor": true, "backgroundSync": true, "mobileData": "Never", "notifyIssues": true },
  "storages": [ { "ref": "s1", "type": "SMB", "name": "NAS", "host": "nas.local", "port": 445, "username": "thomas",
                  "share": "photos", "domain": null, "secure": false, "implicitTls": false, "passiveMode": true, "auth": "Password" } ],
  "jobs": [ { "name": "Photos", "remote": { "storage": "s1", "path": "/Photos" }, "local": { "storage": "phone", "path": "/DCIM" },
              "method": "SendOnly", "enabled": true, "triggers": { … }, "filters": { "include": [], "exclude": [] }, "options": { … } } ] }
```
Jamais : mot de passe, clé, empreinte épinglée, historique, état de synchro. Import : ajoute (ne remplace pas), noms en
double suffixés « (2) », « phone » = stockage Téléphone local, stockages importés sans secret → listés dans
`ImportResult.storagesNeedingSecret`, jobs chiffrés (`options.encrypt`) comptés dans `jobsNeedingPassword`. Un fichier avec un job chiffré est en
**version 3** (2 sinon) : les apps d'avant la 0.8, qui écriraient en clair dans le dossier chiffré, le refusent. Un export **version 1** (v0.1 : `source`, `destination`, `mode`) est accepté et
converti comme la migration de la base (§3.8, `LegacyJobs`) ; un job aux deux dossiers du même genre est importé
désactivé, à recréer. **Rien ne part tout seul après un import** : tous les jobs arrivent en pause (`enabled` du fichier
est ignoré) et doivent être activés à la main ; le fichier ne peut ni activer la synchronisation en arrière-plan, ni élargir
les données mobiles. « Nouveau fichier » n'est gardé que pour une méthode qui envoie depuis le téléphone. Sélecteurs système `ACTION_CREATE_DOCUMENT` / `ACTION_OPEN_DOCUMENT`.

### 10.3 CSV (fait, `data/HistoryCsv.kt`)
Colonnes Q51 (puis « Fichiers supprimés » et « Fichiers renommés » en dernier), `;`, UTF-8 avec BOM, CRLF ; « Enregistrer sous » (`ACTION_CREATE_DOCUMENT`, `text/csv`).

---

## 11. Lots de travail (en parallèle)

Règles communes : ne modifier **que** ses fichiers ; les contrats ci-dessus sont figés (un changement nécessaire = note
dans « Questions » du lot, pas de modification unilatérale) ; ajouter des requêtes DAO est permis, pas de colonnes ;
textes dans des fichiers de ressources **propres au lot** (`res/values/strings_<lot>.xml`) ; tests JVM autonomes
(serveurs embarqués) ; compiler avec le verrou ; commits petits en français.

### Lot A — SMB + SFTP
Fichiers : `storage/smb/**`, `storage/sftp/**`, `test/.../storage/smb/**`, `test/.../storage/sftp/**`.
Implémente `SmbStorageClient(storage, secret)` et `SftpStorageClient(storage, secret)` (remplacer l'héritage de
`UnimplementedStorageClient` par `StorageClient`). Capacités §4.2, erreurs §4.3, empreinte SFTP §4.5.
Tests : SFTP contre **Apache MINA SSHD** embarqué (`sshd-core`/`sshd-sftp` 2.21.0, `SftpSubsystemFactory`,
`VirtualFileSystemFactory` sur un dossier temporaire, mot de passe et clé) ; SMB : pas de serveur JVM → tests de
traduction d'erreurs et de chemins en JVM, plus un test manuel contre Samba (`apt-get update && apt-get install -y
samba`, partage dans `/etc/samba/smb.conf`, `smbpasswd -a`) marqué `@Ignore` sauf propriété `-Dallsync.smb.host`.

### Lot B — WebDAV + FTP/FTPS + Téléphone
Fichiers : `storage/webdav/**`, `storage/ftp/**`, `storage/local/**`, `storage/tls/**` (épinglage TLS partagé
WebDAV/FTPS : `PinningTrustManager`, empreinte SHA-256 du certificat feuille), tests associés.
Tests : WebDAV avec **MockWebServer** (`mockwebserver3`) pour PROPFIND/MOVE/erreurs, et à la main contre
`wsgidav` (`pip install wsgidav cheroot`, `wsgidav --host 127.0.0.1 --port 8080 --root /tmp/dav --auth anonymous`) ;
FTP/FTPS contre **Apache FtpServer** 1.2.1 embarqué (FTPS explicite et implicite avec un keystore de test généré),
et à la main `pyftpdlib`. Téléphone : `LocalStorageClient(tempDir)` en JVM.

### Lot C — moteur
Fichiers : `sync/**` (sauf `SyncApi.kt`, figé), `test/.../sync/**`. Implémente `DefaultSyncEngine` (§5) : scan,
classement trois points, table des modes, politiques, filtres (`sync/Glob.kt`), plan, écriture sûre, versions,
reprise, pause/annulation, garde-fous, bilan, mises à jour de `storages` (markOnline/markFailed), `conflicts`,
`job_file_state`, `runs`, `run_items`, `jobs.setLastRun`. Tests : `MemoryStorage` (test/testing) + Room en mémoire
(Robolectric, `AllSyncDatabase.inMemory`), un test par ligne des tables §5.2/§5.3, garde-fous, reprise après
annulation, KeepBoth, versions, tolérance de dates, casse.

### Lot D — arrière-plan, notifications, secrets, découverte, mise à jour
Fichiers : `exec/**` (sauf `RunRegistry.kt`, `SyncRunner.kt`, `SyncLauncher.kt` figés — on peut y ajouter, pas en
changer les signatures), `secrets/TinkSecretStore.kt`, `discovery/**`, `update/**` (sauf l'interface), `notify/**`,
`AndroidManifest.xml`, `res/xml/*` du lot, `res/values/strings_exec.xml`, et **les lignes du lot D** dans
`di/AppContainer.kt`. §6, §8, §9, §10.1. Tests : `work-testing`, Robolectric pour les notifications, Tink en JVM.

### Lot E — interface
Fichiers : `ui/**`, `MainViewModel.kt`, `MainActivity.kt`, `nav/**`, `data/fake/**`, `data/config/JsonConfigTransfer.kt`,
`res/values/strings*.xml` existants (+ `strings_dashboard.xml`), `test/.../bench/**`, `test/.../ui/**`.
- Dock **Accueil (maison, onglet à part entière, libellé quand actif) · Jobs · Historique · Stockages** ; FAB
  « Nouveau job » seulement sur Jobs (A2). Nouvel écran racine `Screen.TableauDeBord` (Accueil) et l'actuel
  `AccueilScreen` devient l'onglet Jobs **sans sa carte « en cours »** ; `Tab` passe à 4 entrées.
- Tableau de bord selon `TableauDeBord-ok/attention` : hero « Tout est à jour » / « N choses à vérifier », carte de
  la synchro en cours, « À vérifier » (alertes, actions §7, « Ignorer »), Stockages (défilement horizontal, barre
  d'espace), Activité récente, Prochaine synchro.
- Brancher chaque écran sur les vraies données : `testStorage` (+ empreinte à confirmer), champs SMB partage/domaine,
  SFTP clé (import de fichier via `ACTION_OPEN_DOCUMENT`) + phrase secrète, FTP implicite/passif, saisie du mot de
  passe (jamais réaffiché), `refreshStorages()` à l'ouverture de Stockages, `createFolder`, états de Dossier
  (chargement / vide / injoignable + Réessayer), `analysisErrors`, `resolveAllConflicts` (`tune`), `setJobEnabled`
  (menu ⋮), `fileErrors`, détail des nouvelles `RunFailure`, `SystemStatus.refresh()` dans `onResume`, demandes
  d'autorisation (dont `ACCESS_LOCAL_NETWORK` sur Android 17 avant la découverte / le premier stockage LAN), export /
  import JSON (`JsonConfigTransfer`, sélecteurs système), CSV (`historyCsv` + `ACTION_CREATE_DOCUMENT`), mise à jour
  (`container.updater`). Masquer « À chaque nouveau fichier » si la source n'est pas le Téléphone.
- Garder `FakeRepository` à jour (valeurs A2 : 3 alertes de la maquette) pour le banc ; ajouter les captures A2.

### Intégration (après les 5 lots) — faite le 20/12/2026
`DefaultAppContainer` assemble les vraies implémentations (RealRepository, `DefaultStorageClientFactory` avec les
5 clients, `DefaultSyncEngine`, `SyncRunner`, `TinkSecretStore`, `AndroidSyncLauncher`, `WorkSyncScheduler`,
`AndroidSyncNotifier`, `LanDiscovery`, `GitHubAppUpdater`, `JsonConfigTransfer`) ; aucun chemin de production ne lit
`FakeRepository`, qui ne sert plus qu'au banc de captures et aux tests. `UnimplementedStorageClient` est supprimé.
Tests de bout en bout : §13.

---

## 12. Questions pour Thomas (choix prudents déjà appliqués, à confirmer)

1. **Supprimer un job supprime son historique** (FK CASCADE) — sinon il faudrait garder des lignes orphelines.
   *Reco : oui, avec la confirmation existante.*
2. **Garde-fou de suppression massive** (> 50 % et > 100 fichiers, ou côté vide) : une synchro automatique s'arrête
   en échec, une synchro lancée depuis l'Analyse passe. *Reco : oui.* Côté vidé : précisé le 22/12/2026 (§5.3).
3. **Racine de destination disparue** après une première synchro : échec « dossier introuvable » plutôt que de la
   recréer vide. *Reco : oui.*
4. **Sauvegarde et fichier modifié seulement côté destination** : on ne l'écrase pas tant que la source n'a pas changé.
   *Reco : oui (rien n'est perdu).*
5. **Miroir et modification côté destination** : la source gagne sans conflit (la destination est une copie exacte),
   l'ancienne version va dans `.allsync/`. *Reco : oui.*
6. **« À chaque nouveau fichier »** n'est fiable en arrière-plan que pour les médias du téléphone (DCIM, Images,
   Vidéos). Pour d'autres dossiers, seulement quand l'app tourne. *Reco : masquer l'option pour une source distante.*
7. **Renommages** : détectés depuis le 26/12/2026 (§5.2).
8. **Parallélisme** : trois fichiers à la fois depuis le 26/12/2026, un seul en FTP (§5.1 bis).
9. **`keepVersions = 0`** : aucune ancienne version, l'écrasement est définitif. *Reco : laisser 5 par défaut.*
   **Fait** (validé) : 5 par défaut pour un nouveau job (modèle, entité, assistant et import).
10. **Pause** : une synchro en pause garde son job UIDT ; au-delà de 30 min, faut-il l'interrompre (reprise plus tard) ?
    *Reco : non à l'étape 2.*

Questions ajoutées par les lots (le choix prudent est appliqué) :

11. **SMB sans chiffrement** (serveur qui le refuse, accès invité) : connexion en clair sans rien dire. *Reco : le
    signaler dans le détail du stockage, sans bloquer.* **Fait** (validé) : « Connexion non chiffrée » sous le
    formulaire du stockage pour SMB en clair (invité ou repli), FTP sans TLS et WebDAV en http ; l'enregistrement
    reste possible. Le repli SMB exige désormais la signature.
12. **Partage SMB interdit à ce compte** : traité comme identifiants refusés, la synchro s'arrête. *Reco : garder.*
13. **SFTP, dossier de base** : `/` = dossier de connexion ; pas de champ dédié. *Reco : pas de champ pour l'instant.*
    **Fait** (validé) : pas de champ ; une ligne d'aide le dit dans le formulaire SFTP, et le champ Partage SMB
    explique « Partage ou Partage/sous-dossier ».
14. **FTPS exigeant la réutilisation de session TLS** (vsftpd `require_ssl_reuse`, FileZilla Server) : non géré.
    *Reco : message d'erreur clair à l'étape 2, correctif plus tard.* **Fait** (validé) : le refus est reconnu
    (`StorageError.TlsError(SESSION_REUSE)`, `RunFailure.TLS_SESSION_REUSE`) et expliqué en français ; la
    réutilisation elle-même reste à faire.
15. **FTP sans MLSD ni MDTM** : tolérance de 60 s. *Reco : accepter.*
16. **« Les deux », nom déjà pris** : `a (conflit 2026-12-20 2130 2).txt`. *Reco : garder.*
17. **Vider volontairement la source** en Miroir ou Bidirectionnel : toujours refusé (« dossier introuvable »).
    *Reco : plus tard, un « Je confirme » dans l'Analyse.*
18. **Deux noms qui ne diffèrent que par la casse** vers un stockage insensible à la casse : un seul est synchronisé,
    l'autre est compté « Ignorés ». *Reco : l'afficher comme une erreur de fichier.* **Fait** (validé) : erreur de
    fichier « nom refusé », la synchro finit « partielle ».
19. **Sous-dossier illisible** : ignoré et compté « Ignorés ». *Reco : le signaler dans le bilan.* **Fait** (validé) :
    erreur de fichier dans le bilan, avec sa vraie raison (« accès refusé », « réseau »…), la synchro finit « partielle ».
20. **Fichier contre dossier du même nom** : reste « À trancher » même après un choix. *Reco : plus tard.*
21. **Fichier changé entre l'Analyse et la synchro** : sauté, puis conflit (sauf en Miroir). *Reco : oui.*
22. **Reprise quand « Synchronisation en arrière-plan » est coupée** : rien ne repart seul. *Reco : oui.*
23. **Première synchro planifiée d'un nouveau job** : un intervalle après l'enregistrement. *Reco : oui.*
24. **Nouveaux essais** : 3 au plus (5, 10, 20 min), puis la synchro planifiée suivante. *Reco : oui.*
25. **Import de configuration** : applique aussi les réglages du fichier (thème, arrière-plan…) ; stockages et jobs
    sont seulement ajoutés. *Reco : oui.*
26. **Enregistrer un stockage sans l'avoir testé** : permis ; l'empreinte SFTP/FTPS sera demandée au premier test.
    *Reco : garder.*

Validé aussi : domaine SMB, mode FTP passif/actif et phrase secrète de la clé rangés sous « Options avancées »,
repliées (ouvertes d'office si l'une a une valeur autre que celle par défaut). **Fait.**

---

## 13. Ce qui a été construit (bilan de l'étape 2)

Cette section décrit l'état réel du code là où il s'écarte des sections précédentes ou les précise.

### 13.1 Écarts et précisions par rapport à la spec
- **Reprise (§5.9)** : une exécution reprise refait le parcours des deux côtés (sans recopier les fichiers déjà faits ;
  une copie coupée reprend en ajout depuis la taille réelle du `.allsync-part` quand les deux protocoles le
  permettent). `run_items` ne garde pas l'état attendu du côté écrit, et sans parcours on ne pourrait pas vérifier
  qu'un fichier n'a pas changé entre-temps. `bytes_done` n'est pas écrit toutes les 4 Mio : la taille du fichier
  temporaire fait foi.
- **Empreinte des réglages d'une exécution en cours** : rangée dans `runs.failure_detail` tant que l'exécution n'est
  pas finie (pas de colonne prévue, schéma gelé), effacée à la fin. Une colonne `signature` est prévue en v2.
- **Fichier d'échange** : `.allsync-swap-<marque>.<8 hex>-<nom>` (§5.7), pour pouvoir remettre l'original en place après une coupure.
- **Garde-fou « toute la destination »** : appliqué au premier passage, ou quand rien ne remplace ce qui est supprimé
  (sinon renommer le seul fichier d'un dossier échouait en Miroir).
- **Racine de destination absente** : créée au premier passage, y compris quand on synchronise le plan de l'Analyse
  (corrigé pendant l'intégration : « Synchroniser N fichiers » échouait en « dossier introuvable » sur un job neuf).
- **Fichiers cachés** (`.nomedia`…) : synchronisés ; seuls les éléments internes d'AllSync (`.allsync/`,
  `*.allsync-part`, `.allsync-swap-*`) sont exclus.
- **FTP** : tolérance de date de 2 s dès que le serveur a MDTM (même sans MLSD), 60 s sinon ; quand MLSD masque les
  fichiers cachés, le client les récupère par `LIST -a`. Les capacités FTP ne sont exactes qu'après la connexion
  (FEAT) : le moteur les lit après `testConnection()`.
  Envoi : un serveur qui ne lit plus rien pendant 60 s est injoignable (une écriture attend sinon sans limite), et un
  arrêt demandé coupe en 5 s une écriture bloquée ; ni la lecture de la source ni la pause ne comptent.
- **SFTP** : `atomicReplace = false` (le moteur fait l'échange en trois renommages) ; `share` peut servir de dossier
  de base. `*`, `?` et `\` sont échappés avant chaque appel à jsch (qui les lit comme des motifs). **SMB** : `share`
  accepte `partage/sous/dossier` ; chiffrement demandé, repli sans chiffrement mais avec signature exigée, jamais
  pour une session invitée. Le repli est retenu dans `storages.last_error = 'Unencrypted'` (schéma gelé) et
  effacé à la connexion chiffrée suivante.
- **WebDAV** : `setModified` essaie PROPPATCH `lastmodified` (Nextcloud) puis `getlastmodified`, relit la date et
  renvoie `false` si le serveur l'a ignorée. Un nom qui n'est pas de l'UTF-8 (Apache montre les noms bruts du
  disque) est signalé comme en SFTP et FTP (`UndecodableName`), jamais pris pour un fichier absent.
- **Données mobiles « Fichiers de moins de 10 Mo »** : choix retiré le 26/12/2026, il n'avait aucun effet. La valeur
  gardée sur le téléphone ou lue dans un ancien export (`SmallFiles`) se lit « Jamais ».
- **Interface** : l'Analyse ouvre un dialogue « règle pour tous les conflits » et montre les suppressions de chaque
  côté ; les champs SMB domaine, FTP passif/actif et phrase secrète sont sous « Options avancées » ; l'icône des
  stockages FTP est `archive` (A2).

Corrections après la relecture contradictoire (fin de l'étape 2) :
- **`SyncApi.kt`** (figé) a reçu des champs à valeur par défaut, sans rien casser : `SyncPlan.pendingRecovery`,
  `deletionsConfirmed`, `destinationFiles`, `firstSync`, `toDeleteOnDestination`, `toDeleteOnSource` ; et
  `AllSyncRepository.startSync(jobId, fromAnalysis)`. Seule une synchro lancée depuis l'écran Analyse (qui montre les
  suppressions) reprend le plan de l'Analyse et lève le garde-fou de suppression massive ; « Synchroniser » ailleurs relit
  toujours les deux dossiers, sinon les fichiers ajoutés depuis l'analyse seraient oubliés.
- **Écriture sûre (§5.7)** : l'ancien fichier passe d'abord par l'échange, puis va dans `.allsync/versions/` ; un
  échange retrouvé au parcours suivant est remis en place (ou rangé dans les versions), et un plan qui en dépend
  n'est pas réutilisé. Les versions sont triées par horodatage.
- **Reprise d'un temporaire** : seulement si la source a la même taille et la même date qu'au moment de la coupure.
- **`StoragePaths`** : la barre oblique inverse est un caractère des noms, plus un séparateur.
- **Dates à la minute** (FTP `LIST`) : « Le plus récent gagne » ne tranche plus, c'est un conflit.
- **Réglages d'un job ou cible d'un stockage changés pendant une synchro** : la synchro s'arrête (le dépôt l'arrête
  et attend) et n'est pas relancée. Autres dossiers : l'état de synchro du job est effacé ; changer l'hôte, le port, le partage, le compte ou le type
  d'un stockage efface l'état de tous ses jobs.
- **Arrière-plan** : les synchros automatiques demandent un réseau explicite sans `INTERNET` ni `VALIDATED`, VPN
  compris (NAS d'un Wi-Fi sans Internet, Tailscale) ; le job UIDT aussi. « Nouveau fichier » alterne entre deux
  travaux (`newfile-<id>` et `newfile-<id>-b`) pour observer les médias pendant une synchro, avec un rattrapage
  (`newfile-catchup-<id>`) quand le job tournait déjà. Une reprise garde « Seulement en Wi-Fi » et « en charge » si
  la synchro interrompue était automatique, et réessaie si le job n'est pas encore libéré.
- **WebDAV** : en http, pas de repli de Digest vers Basic. **Coffre** : une clé Tink écrite en clair (Keystore
  indisponible) est effacée et refusée ; le mot de passe sera redemandé.

### 13.2 Release
R8 : règles dans `app/proguard-rules.pro` (jsch chargé par réflexion, mbassador/smbj, fournisseurs BouncyCastle,
analyseurs commons-net, slf4j-nop ; `-dontwarn` pour `javax.el` et `org.ietf.jgss`, absents d'Android). L'APK
release contient bien les algorithmes jsch, smbj, mbassador, les analyseurs FTP, `AllSyncDatabase_Impl`, les
workers, services et récepteurs. Les mentions de licence des bibliothèques sont dans `licences/LISEZMOI.md` et
Réglages › À propos.

### 13.3 Tests de bout en bout (`app/src/test/java/com/allsync/e2e/`)
Un vrai job « Téléphone » (dossier temporaire servi par `LocalStorageClient`) → serveur, à travers `RealRepository`,
Room, `DefaultSyncEngine`, `InProcessSyncLauncher` et le vrai client, avec le test de connexion et l'acceptation de
l'empreinte comme dans « Ajouter un stockage ». Mêmes huit scénarios pour chaque protocole :
1. À double sens : première synchro, changements des deux côtés, synchro sans rien à faire, conflit « À trancher »
   (rien d'écrasé), « Les deux » tranché puis synchronisé ;
2. Envoi miroir : suppression propagée, modification côté serveur remplacée, anciennes versions dans `.allsync/`;
3. Envoyer uniquement : rien n'est supprimé, une modification faite seulement côté serveur n'est pas écrasée ;
4. Envoyer puis supprimer : envoyé puis supprimé du téléphone, sous-dossier vidé retiré, racine gardée ; autre
   version déjà sur le serveur = conflit, rien de supprimé ;
5. Réception puis suppression : reçu puis supprimé du serveur, sous-dossier vidé retiré, racine gardée ;
6. Réception miroir : le téléphone redevient identique au serveur (suppressions et modifications du téléphone
   annulées, versions gardées sur le téléphone), le serveur n'est pas touché ;
7. Reprise : exécution arrêtée par le système après quelques fichiers (`Interrupted`), puis reprise sous le même
   run jusqu'à `Success`, sans reste `.allsync-part` ;
8. Analyse : n'écrit rien, puis « Synchroniser » réutilise son plan.

Serveurs : SFTP = Apache MINA SSHD embarqué ; FTP, FTPS explicite et implicite = Apache FtpServer embarqué ;
WebDAV = wsgidav (chemin `/remote.php/dav/files/thomas`, Digest), ignoré s'il n'est pas installé ; SMB = Samba réel
via `ALLSYNC_SMB_*`, ignoré sans. `LC_ALL=C.UTF-8` est fixé pour les tests dans `app/build.gradle.kts` (noms
accentués sur les serveurs embarqués).

### 13.4 Non vérifié à l'étape 2
Rien n'a tourné sur un téléphone ou un émulateur : job UIDT, service au premier plan, notifications, Android
Keystore, NsdManager, `MANAGE_EXTERNAL_STORAGE`, MediaStore (« nouvelle photo »), installation d'une mise à jour,
et l'APK release réduit par R8 (seulement inspecté). Pas d'essai contre un vrai Nextcloud, OpenSSH, vsftpd/FileZilla
Server ni un NAS du commerce.
