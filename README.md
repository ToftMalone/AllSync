# AllSync

AllSync synchronise des dossiers entre ton téléphone Android et tes propres serveurs : NAS, serveur SFTP, Nextcloud
ou autre WebDAV, serveur FTP ou FTPS. Pas de cloud tiers : les fichiers vont directement de ton téléphone à ta machine,
sur ton réseau ou à distance.

L'app est écrite en Kotlin avec Jetpack Compose et Material 3 Expressive. Son interface est en français.

## Ce que fait l'app

- **Stockages** : SMB (2.1 à 3.1.1, partage et domaine facultatifs, accès invité), SFTP (mot de passe ou clé
  privée, empreinte de l'hôte confirmée au premier contact), WebDAV et Nextcloud (Basic ou Digest), FTP et FTPS
  (explicite ou implicite, mode passif ou actif), plus le stockage du téléphone.
- **Recherche sur le réseau** : les NAS et serveurs du réseau local sont trouvés tout seuls (mDNS, sondage du
  sous-réseau, NetBIOS) et préremplissent le formulaire.
- **Jobs** : un dossier distant, un dossier du téléphone et une méthode parmi sept :
  - **À double sens** : les changements vont dans les deux sens ;
  - **Envoyer uniquement** ou **Réception uniquement** : copie seulement, rien n'est jamais supprimé ;
  - **Envoyer puis supprimer** ou **Réception puis suppression** : déplace les fichiers, une fois la copie vérifiée ;
  - **Envoi miroir** ou **Réception miroir** : l'autre côté devient une copie exacte, suppressions comprises.
- **Moteur** : il parcourt les deux côtés, compare avec l'état de la dernière synchro réussie (gardé dans la base),
  et classe chaque fichier : à copier, à supprimer, identique, filtré ou en conflit. Comparaison par date et taille,
  ou par empreinte SHA-256 en option. Filtres glob d'inclusion et d'exclusion.
  Un fichier ou un dossier renommé ou déplacé d'un côté est renommé de l'autre, sans le recopier (à double sens et miroirs).
  Trois fichiers sont copiés à la fois (un seul en FTP).
- **Sécurité des données** :
  - chaque fichier est écrit sous un nom temporaire, vérifié, puis renommé ;
  - un fichier remplacé ou supprimé est d'abord déplacé dans `.allsync/versions` (0 à 10 versions, 5 par défaut, 30 jours au plus) ;
  - une suppression massive, un côté vide ou un dossier disparu arrêtent la synchro au lieu de tout effacer ;
  - un conflit n'écrase jamais rien : il attend ta décision, ou suit la règle choisie pour le job (le plus récent,
    le téléphone, le stockage ou garder les deux).
- **Chiffrement** en option, job par job : noms et contenu des fichiers illisibles sur le stockage, en clair sur le
  téléphone (voir [Chiffrer sur le stockage](#chiffrer-sur-le-stockage)).
- **Analyse** : voir ce qui va se passer avant de synchroniser, et trancher les conflits.
- **Arrière-plan** : synchros planifiées (de toutes les 15 min à tous les 30 jours, ou chaque jour à une heure précise ;
  Wi-Fi seulement, en charge seulement), tuile « Synchro auto » dans les réglages rapides, « à chaque
  nouvelle photo » pour les dossiers du téléphone, reprise d'une synchro interrompue là où elle s'était arrêtée,
  notification de progression pendant chaque synchro, avec Pause et Arrêter, nouveaux essais après une coupure réseau.
- **Tableau de bord** : l'onglet Accueil dit si tout va bien ou ce qu'il faut vérifier (conflits, fichiers non
  copiés, stockage injoignable ou plein, identifiants refusés, autorisation retirée, synchros manquées), avec un
  bouton pour régler chaque point.
- **Historique** : 90 jours d'exécutions, détail des fichiers non copiés, export CSV.
- **Configuration** : export et import JSON des stockages et des jobs, **sans** aucun mot de passe.
- **Mises à jour** depuis les releases GitHub du projet, vérifiées (SHA-256) avant l'installation.

Les mots de passe et les clés SSH sont chiffrés (AES-256-GCM avec Tink, clé protégée par l'Android Keystore) et ne
sortent jamais du téléphone.

## Chiffrer sur le stockage

L'option se trouve à la dernière étape d'un job, « Options ». Tout ce qui est sous le dossier distant du job est alors
chiffré avec ton mot de passe : contenu, noms des fichiers et des dossiers, anciennes versions. Le dossier du job garde
son nom, et le serveur voit toujours le nombre de fichiers, leur taille et leur date.

- **Note ton mot de passe.** Il n'est gardé que sur le téléphone, chiffré, et n'est jamais exporté. Perdu, il rend les
  fichiers du stockage illisibles pour toujours. Ceux du téléphone ne sont pas touchés.
- **Pars d'un dossier distant vide.** Des fichiers déjà là ne sont pas chiffrés après coup. Si AllSync ne trouve que des
  fichiers qu'il ne sait pas déchiffrer, il s'arrête sans rien toucher.
- Désactiver l'option, ou changer de mot de passe après une synchro, demande un autre dossier distant. AllSync relit
  d'abord le dossier : injoignable, l'ancien mot de passe est gardé.
- Supprimer le job oublie aussi son mot de passe, les fichiers du stockage restent chiffrés.
- Un nouveau job sans l'option s'arrête sur un dossier chiffré. Si des fichiers en clair y sont déjà mêlés, il n'est pas
  reconnu.
- Un nom de plus de 143 octets (143 lettres sans accent) est trop long une fois chiffré : le fichier est signalé et n'est
  pas copié. Un envoi coupé repart du début du fichier.

Le format est celui de [rclone crypt](https://rclone.org/crypt/) : tes fichiers se relisent sans AllSync, depuis un
ordinateur. Dans la configuration de rclone, `nas` est ton serveur et `/photos/Coffre` le dossier distant du job :

```ini
[coffre]
type = crypt
remote = nas:/photos/Coffre
password = <résultat de la commande « rclone obscure »>
filename_encryption = standard
directory_name_encryption = true
```

Le mot de passe s'y écrit brouillé, jamais tel quel : `rclone obscure -` le lit au clavier et donne la valeur à recopier
(brouillé n'est pas chiffré : garde ce fichier pour toi). Laisse `password2` vide et ne change pas `filename_encoding`
(`base32`, la valeur par défaut). Ensuite, `rclone ls coffre:` montre les fichiers et
`rclone copy coffre: ./recuperation` les déchiffre.

## Autorisations

| Autorisation | Pourquoi |
|---|---|
| Accès à tous les fichiers (`MANAGE_EXTERNAL_STORAGE`) | lire et écrire les dossiers du téléphone choisis dans les jobs |
| Notifications | progression, conflits et erreurs |
| Réseau local (Android 17) | joindre les NAS et serveurs du réseau local, et les trouver |
| Internet, état du réseau et du Wi-Fi, multicast | se connecter aux serveurs ; « Wi-Fi seulement » ; découverte mDNS |
| Ignorer l'optimisation de la batterie | que les synchros planifiées ne soient pas retardées, et partent à l'heure choisie |
| Tâches lancées par l'utilisateur, service au premier plan « synchronisation » | finir une longue synchro écran éteint |
| Démarrage du téléphone | reprogrammer les synchros planifiées |
| Installer des apps | installer une mise à jour téléchargée depuis GitHub |

L'app n'est distribuée que sur GitHub (pas sur le Play Store), ce qui permet l'accès à tous les fichiers.

## Compiler

Il faut le JDK 17 ou plus et le SDK Android (compileSdk 37, minSdk 31).

```sh
./gradlew :app:assembleDebug          # APK de debug : app/build/outputs/apk/debug/
./gradlew :app:assembleRelease        # APK réduit par R8 (à signer)
./gradlew :app:testDebugUnitTest      # tests JVM et Robolectric
./gradlew :app:lintDebug
```

Les tests lancent eux-mêmes des serveurs SFTP (Apache MINA SSHD) et FTP/FTPS (Apache FtpServer). Certains tests sont
ignorés s'il manque un serveur :

- WebDAV contre un vrai serveur : `pip install wsgidav cheroot` ;
- chiffrement relu et écrit par le vrai rclone : la commande `rclone` ;
- SMB : un serveur Samba, indiqué par `ALLSYNC_SMB_HOST`, `ALLSYNC_SMB_PORT`, `ALLSYNC_SMB_USER`,
  `ALLSYNC_SMB_PASSWORD` (et `ALLSYNC_SMB_SHARE`, `Photos` par défaut), puis `--rerun` pour que Gradle les relance.

Le banc de captures rend les écrans en PNG dans `app/build/screens/` :
`./gradlew :app:testDebugUnitTest --tests 'com.allsync.bench.*' -Pscreens`.

Documentation : le brief (`docs/brief.html`), les maquettes (`docs/design/`) et les spécifications des étapes
(`docs/spec/`).

## Licence

AllSync est un logiciel libre sous licence **GNU GPL version 3** (GPL-3.0), voir `LICENSE`. Son interface et ses
animations sont adaptées d'[All Radio Tools](https://github.com/ToftMalone/All-Radio-Tools) (GPL-3.0). Les licences des
polices et des bibliothèques embarquées sont listées dans `licences/LISEZMOI.md`.
