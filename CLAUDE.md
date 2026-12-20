# AllSync

App Android de synchronisation de dossiers (Kotlin, Jetpack Compose, Material 3 Expressive).
Brief complet : `docs/brief.html`. Maquettes validées (Direction A, source de vérité pour couleurs,
tailles, arrondis et textes) : `docs/design/A/*.dc.html`. Toute l'interface est en français.

Référence visuelle et de mouvement : All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools).
Reprendre ses courbes, ressorts, durées et composants plutôt que d'en inventer ; demander à Thomas
avant toute animation qui n'y a pas d'équivalent. Ne jamais reprendre de code des décodeurs portés
d'OnAir (couverts par des conditions d'attribution supplémentaires) : AllSync est en GPL-3.0 seule.

## Git et GitHub

- Pousser uniquement sur `main`. Jamais de Pull Request.
- Ne pas créer de branche. Si une autre branche existe ou apparaît (locale ou distante), la supprimer
  après avoir vérifié que tout son travail est déjà sur `main`.
- Des commits petits et lisibles, un par changement, avec un message clair en français.
- Vérifier que le projet compile avant chaque push.

## Releases

- Ne jamais publier une release, un tag ou un APK sur GitHub sans l'accord explicite de Thomas pour
  cette release-là.
- La préparer (numéro de version, notes de version, APK signé), puis demander :
  « Je publie la release vX.Y ? » et attendre un oui clair.
- Un accord pour une release ne vaut pas pour la suivante.

## Questions

- Au moindre doute, poser la question à Thomas avant de coder. Il préfère trop de questions qu'un
  choix fait à sa place.
- Regrouper les questions d'une même étape dans un seul message, avec une recommandation pour chacune.
- Ne jamais deviner un comportement que la maquette ou le brief ne montrent pas : demander.

## Décisions prises

- Package : `com.allsync`. Repo : `ToftMalone/AllSync`.
- Distribution : GitHub uniquement (`MANAGE_EXTERNAL_STORAGE` autorisé).
- Langue : français seul au départ, mais tous les textes dans `strings.xml`.
- Thème sombre : dérivé automatiquement de la palette rosée ; couleurs dynamiques activées par défaut.
- Stockages voulus : SMB, SFTP, WebDAV (dont Nextcloud), FTP et FTPS. Pas de services cloud propriétaires, ni clé USB, ni carte SD.
- Licence : GPL-3.0.
- Mises à jour dans l'app via les releases GitHub, comme All Radio Tools.
- Dock : Accueil (maison = tableau de bord, onglet à part entière) · Jobs · Historique · Stockages. Maquettes : `docs/design/A2/`.
- Questions de l'étape 1 (`docs/spec/questions-etape1.md`) et de la section 10.B de la spec : les recommandations font foi (validé le 20/12/2026).
