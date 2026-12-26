# Questions de l’étape 1

> Relevées pendant la construction des 17 écrans. Chaque question a une recommandation (*Reco*) ; l’app suit déjà la recommandation, ou le choix le plus prudent quand il n’y en a pas.

## A. Rendu et textes (revue visuelle)

1. **Icônes pleines ou au trait** : les maquettes dessinent toutes les icônes au trait (badges de stockage, listes, en-têtes, dock). La SPEC et ART mettent des icônes pleines sur les formes (`ShapedIcon filled = true`) et dans le dock. Les deux relecteurs ne recommandent pas la même chose.
   *Reco : suivre la maquette, donc au trait partout (`filled = false`). C'est une ligne dans `StorageShapedIcon` plus le dock. Seul l'onglet actif du dock reste plein, comme le fait M3.*
   ✅ **Décidé : comme All Radio Tools.** Pleines sur les formes et pastilles de couleur (badges de stockage, vignettes de liste, ronds d'icône), dans les boutons pleins ou tonals, les puces d'état, les bandeaux d'erreur et l'onglet actif du dock ; au trait ailleurs (onglets inactifs, boutons d'en-tête, icônes nues des lignes de liste, chevrons). Même police, graisse 400, mêmes tailles. Règle dans la KDoc de `Symbol`.
2. **Glyphes Material Symbols plutôt que Lucide** : les chevrons sont plus petits, `terminal` est encadré, `wifi` est plein et `sync` est dessiné autrement.
   *Reco : garder Material Symbols comme le prévoit la SPEC, sauf le chevron « retour », à remplacer par `arrow_back_ios_new` ou à dessiner à 28 dp pour approcher la taille de la maquette.*
3. **Article devant le nom du stockage** : la maquette écrit « Copie vers le NAS », « à copier vers le NAS », « Renommé sur le NAS ». L'app insère le nom sans article (« vers NAS »).
   *Reco : un article selon le type (« le NAS », « le serveur », « le cloud », « le téléphone »), avec le nom du stockage dessous.*
   ✅ **Décidé (« fais au mieux ») : article selon le nom.** Un nom commun (NAS, Serveur, Cloud, Téléphone, Disque, PC, Mac, Ordinateur, Box…) prend son article : « Copie vers le NAS », « Racine du NAS », « Renommé sur le Serveur FTP », « Le NAS sert à 2 jobs », « l'Ordinateur » ; un nom propre n'en prend pas : « Envoi vers Nextcloud », « NAS-MAISON est connecté ». Les libellés brefs gardent le nom seul (« NAS gagne », « NAS injoignable »). Règle dans `util/StorageArticle.kt`.
4. **Forcer le français pour les pluriels** : Android choisit la forme du pluriel selon la langue du téléphone. En anglais, on lirait « 0 conflits ».
   *Reco : oui, forcer la langue de l'app à fr (`AppCompatDelegate`/`LocaleManager` ou contexte de l'activité).*
   ✅ **Décidé : oui.** L'application et l'activité prennent une configuration fr-FR dans `attachBaseContext` (`util/AppLocale.kt`, API 31, sans AppCompat) ; test Robolectric « 0 conflit » sur un téléphone en anglais.
5. **Icône de fichier** : la maquette met une page vierge (`draft`) pour le .pdf et une page à lignes (`description`) pour le .md.
   *Reco : non, garder `description` pour tous les documents.*
6. **Dégradé sous le dock et les barres** (repris d'ART) : il estompe le bas de la 2e rangée de cartes, ce que la maquette ne montre pas.
   *Reco : le garder, il ne gêne qu'au défilement.*
7. **Chiffres tabulaires retirés des tuiles** (Analyse, Synchro terminée) pour suivre la maquette. Ils restent sur le « 62 % », qui change en direct.
   *Reco : d'accord.*
8. **« En charge uniquement » du job Photos** : il est activé dans Job (« Wi-Fi uniquement · en charge ») mais coupé dans Nouveau job 2. Les deux maquettes se contredisent.
   *Reco : garder les données comme dans Job. Le banc montre Nouveau job 2 comme sa maquette.*
9. **Rotation du badge SMB** : 14° dans Nouveau job 1, 18° dans Stockages et À propos.
   *Reco : 18° partout, avec une seule définition.*
10. **« Chercher sur le réseau local » dans AjoutStockage** : le champ « Partage » ajouté pousse ce lien sous les boutons du bas sur un écran de 844 dp. Il est alors estompé et ne s'atteint qu'en défilant.
    *Reco : le remonter juste sous la grille des types.*


## B. Comportements (construction des écrans)


**Navigation (intégration)**
1. Synchro terminée, « Fermer » et « Terminé » : j'ai suivi la SPEC §4.4, ils ramènent toujours à l'Accueil. L'agent proposait plutôt de revenir à l'onglet d'origine, Historique si on venait de là. *Reco : l'onglet d'origine, plus naturel.* Lequel ?
   ✅ **Décidé : l'onglet d'origine** (Historique si on venait de là, Accueil sinon).
2. Analyse ouverte seule (carte d'Accueil, ligne d'Historique) : le retour mène au Détail du job (SPEC §4.1) et non à l'Accueil. D'accord ?
3. Retour depuis Job, EnCours ou Réglages : il revient à la page précédente, alors que la maquette (prototype) va toujours à l'Accueil. *Reco : page précédente.*
4. Le message court se place à 100 dp au-dessus du bas sur les pages, à 108 dp au-dessus du dock. D'accord ?
5. « Voir le journal » ouvre l'Historique sans filtre. Faut-il un filtre par job, non dessiné ? *Reco : oui, plus tard, avec une puce « Job : X ».*
   ✅ **Fait** : « Voir le journal » ouvre l’Historique sur ce job, avec une puce « Job : X » à retirer ; l’export CSV la suit, et quitter l’onglet l’enlève.

**Premier lancement**
6. « Plus tard » (Nom du Wi-Fi) : le bouton se grise et rien d'autre ne change. *Reco : garder, ou n'afficher qu'une mention.*
7. Dès le premier refus, « Réglages » ouvre la page système, même si Android permet de redemander une fois. *Reco : garder.*
8. Accès aux fichiers refusé : « Réglages » rouvre la page « Accès à tous les fichiers ». *Reco : oui.*
9. Carte Réseau local masquée avant Android 17. *Reco : la masquer.*
10. Recherche finie sans appareil : la section disparaît. Les cas « pas de Wi-Fi » et « Réseau local refusé » ne sont pas dessinés. *Reco : ligne « Aucun appareil trouvé · Relancer ».*
11. Idées de premier job : le dossier du stockage est la racine `/` et la planification reste celle par défaut. *Reco : racine `/` ; Musique « chaque jour » ?* ✅ Changé le 26/12/2026 : « Synchroniser mes documents » et « Récupérer ma musique » laissent le dossier distant vide, à choisir à l'étape 1 ; « Sauvegarder mes photos », qui ne fait qu'envoyer, garde la racine.
12. Couleurs des idées fixes (téléphone, WebDAV, SFTP), quel que soit le stockage ajouté. *Reco : garder.*
13. Le logo de Bienvenue tourne (48 s) et entre en dernier, à 360 ms. *Reco : oui, ou le laisser fixe.*
14. Haptique de l'accueil :
    - `confirm()` sur Autoriser, Réglages et l'ouverture d'Ajouter un stockage ;
    - `tick()` sur Plus tard ;
    - rien sur Commencer, Continuer et Passer.
    *Reco : garder.*
15. Pastille d'une carte accordée : le passage du cercle au carré tourné est animé au ressort standard, ce qui n'a pas d'équivalent dans ART. Validé ?

**Synchro**
16. Salutation : « Bonjour » de 5 h à 17 h 59, « Bonsoir » ensuite ? *Reco : oui.*
17. « à jour » compte les jobs réussis et ceux avec conflits. Les jobs en échec ou jamais lancés ne sont pas comptés. *Reco : garder, ou ajouter « , 1 à trancher ».*
18. Plusieurs synchros en cours : « 62 % · et 1 autre ». Au-delà d'une heure : « ensuite : X à 03:00 ». *Reco : oui.*
19. Accueil sans job : une ligne de texte et pas de « Tout lancer ». À dessiner ?
20. Puce de job : « Échec » (rouge) en échec, « Jamais lancé » sinon. *Reco : garder.*
21. Cartes de job : ligne 1 = stockages (« Téléphone → NAS »), ligne 2 = mode · protocole. *Reco : oui, une règle unique.*
22. Menu ⋮ du Détail :
    - Dupliquer crée « X (copie) », désactivé (décision du 26/12/2026 : rien ne part avant d'avoir été relu), et reste sur l'écran. Faut-il ouvrir la copie ?
    - Supprimer demande confirmation, puis revient en arrière.
    - Désactiver est inactif tant que le modèle n'a pas de champ pour ça.
23. Dernière synchro :
    - section masquée si le job n'a jamais tourné ;
    - échec : carte non cliquable ;
    - conflits : ouvre l'Analyse.
    *Reco : oui.*
24. Analyse :
    - `tune` « Règle pour tous les conflits » reste inactif tant que la feuille (Q28) n'est pas validée ;
    - « À copier » et « Ignorés » affichent un résumé ;
    - pendant la comparaison : indicateur et « Comparaison en cours… » ;
    - le retour replie d'abord le conflit déplié, même celui ouvert par défaut.
    D'accord ?
25. Arrêter la synchro : confirmation « Les fichiers déjà copiés restent en place. », puis retour. *Reco : oui.*
26. EnCours ouvert sans synchro : texte, et bouton Pause grisé. Faut-il plutôt un bouton « Synchroniser » ?
27. Synchro terminée : tuile conflits en rouge s'il y a des conflits ou des erreurs. D'accord ?
28. Couleur « succès » = vert SMB, pour suivre les couleurs dynamiques. Faut-il un rôle « succès » propre dans le thème ?
29. Étoile de Synchro terminée : `pop`, puis rotation de 30 s par tour. Cette période vous convient ?

**Création de job**
30. « Suivant », « Créer le job » et « Enregistrer » restent grisés tant que nom, source et destination manquent. *Reco : garder.*
31. Brouillon vide depuis le FAB. *Reco : préremplir Téléphone en source, sans deviner le nom.*
32. Titre en modification : « Modifier le job » (non dessiné). *Reco : oui, ou le nom du job.*
33. Dialogue « Abandonner ce job ? » ou « … les modifications ? », affiché seulement si le brouillon a changé. *Reco : oui.*
34. Avertissement Miroir : bandeau `errorContainer` plutôt qu'un dialogue. *Reco : bandeau.* ✅ Confirmé (voir 50).
35. Planifier : la ligne ouvre la feuille des intervalles, l'interrupteur active ou coupe, et le sous-titre devient « Désactivé ». *Reco : oui.* ✅ Confirmé (voir 50).
36. Notifier à la fin : 3 choix, l'interrupteur bascule entre Jamais et « en cas d'erreur ». *Reco : oui.* ✅ Confirmé (voir 50).
37. Anciennes versions : curseur de 0 à 10. La ligne reste visible en Sauvegarde, comme sur la maquette, alors que la SPEC Q27 propose de la masquer. *Reco : la masquer ?*
    ✅ Curseur 0 à 10 confirmé (voir 50) ; rien n'a changé, la ligne reste donc visible en Sauvegarde.
38. Libellés de conflit : « Téléphone gagne », « NAS gagne », avec le nom du stockage. *Reco : oui.*
39. Boîte de motifs vide : ajouter le texte d'aide « Tous les fichiers » ? *Reco : oui.*
40. Titres de stockage : « Serveur · SFTP » partout, ou le type seulement pour le NAS ? Même question pour les tuiles d'Ajouter un stockage : noms de protocole, ou NAS, Serveur, Cloud perso ? *Reco : le type partout.*
41. Dossier sans choix préalable : téléphone pour la source, premier stockage distant pour la destination, à la racine. *Reco : oui.*
42. Dossier, « Retour » de l'en-tête : il remonte d'un dossier avant de quitter (`ToolBack`), alors que la maquette revient directement à Nouveau job 1. *Reco : garder `ToolBack`.*
43. Après « Nouveau dossier ici », on entre dans le dossier créé. *Reco : oui.*
44. États de Dossier non dessinés (chargement, vide, stockage injoignable). *Reco : dessiner l'état injoignable avec « Réessayer ».*
45. Fichiers cachés : `.nomedia` est affiché comme sur la maquette, alors que la SPEC Q34 recommande de les masquer. Lequel suivre ?
    ✅ **Décidé : les masquer** (tout nom commençant par un point).
46. « modifié aujourd'hui » seulement pour le jour même. *Reco : oui.*
47. Même dossier choisi en source et en destination : refuser avec un message ? *Reco : oui.*
48. Inverser source et destination : aucune animation, faute d'équivalent dans ART. En faut-il une ?
49. Un stockage ajouté depuis Nouveau job 1 n'est pas choisi automatiquement. *Reco : non, l'utilisateur passe par Parcourir.*
50. Les questions 10.B (Q27, Q28, Q30 à Q34) ont été appliquées sans validation. Confirmes-tu ?
    ✅ **Confirmé** : avertissement Miroir, politiques de conflit, intervalles de planification, filtres, versions 0 à 10, Notifier à 3 choix restent tels quels.

**Suivi et réglages**
51. Export CSV :
    - colonnes Date;Heure;Job;Résultat;Fichiers/Octets envoyés et reçus;Conflits;Erreurs;Inchangés;Durée (s);Automatique ;
    - séparateur `;`, UTF-8 avec BOM ;
    - export du filtre en cours.
    *Reco : oui.*
52. Historique : afficher la durée seulement pour les synchros manuelles (choix actuel), ou toujours la durée plus « automatique » ?
53. Jours plus anciens : « Mercredi 17 décembre ». Le regroupement par mois et la durée de conservation sont à faire. D'accord ?
54. États vides sans illustration ; tuile en pointillés « Ajouter un stockage ». *Reco : rester simple.*
55. Carte Téléphone non cliquable. D'accord ?
56. Stockage hors ligne : carte grise avec « Hors ligne », ou carte en couleurs avec seulement la pastille qui change ? Avant le premier test : « Non vérifié ».
57. Supprimer un stockage utilisé par des jobs : c'est bloqué, avec une explication. *Reco : bloquer.*
58. Ajouter un stockage :
    - Partage SMB facultatif ? Champ domaine SMB ?
    - Phrase secrète de la clé SFTP et empreinte de l'hôte ?
    - FTP passif implicite ?
    - Enregistrer sans tester ?
    - Messages du test « Joignable » / « Échec » ?
59. Batterie encore optimisée : « Activée : les synchros peuvent être retardées », en neutre. Rouge plutôt ?
60. Activer « Conflits et erreurs » doit-il redemander POST_NOTIFICATIONS si l'autorisation a été refusée ?
61. « Vérifier » et « À jour » : il n'y a pas encore d'outil de mise à jour. Garder « À jour », ou afficher « Mises à jour via GitHub » ?
62. Dialogue de licence : le texte (GPL-3.0, crédit All Radio Tools, licences des composants, lien « Code source ») est-il bon ? Faut-il un bouton vers le texte complet de la GPL ?
63. Thème et Données mobiles : `AlertDialog` M3 avec des boutons radio, comme ART, ou une feuille du bas ?
