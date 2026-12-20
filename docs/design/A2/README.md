# Maquettes ajoutées le 20/12/2026 — tableau de bord et onglet Jobs

Validées par Thomas. Elles complètent la Direction A (`../A/`) et priment sur elle pour le dock et l'Accueil.

- `TableauDeBord-attention.html` / `.png` : l'onglet Accueil (maison) quand quelque chose est à vérifier ; `-long.png` montre la page entière.
- `TableauDeBord-ok.html` / `.png` : l'onglet Accueil quand tout va bien.
- `Jobs.html` / `.png` : l'onglet Jobs, l'ancien Accueil de la Direction A sans sa carte « en cours ».

**Accueil minimaliste (validé par Thomas le 20/12/2026)** : l'onglet Accueil ne garde que l'en-tête et, au centre, une
grande étoile avec une coche verte (tout va bien), un `warning` orange (léger souci) ou une `error` rouge (problème),
une phrase (« Tout est à jour », « 2 points à vérifier », « 1 problème »), la dernière synchro, la pastille d'une
synchro en cours, et « Voir » qui ouvre la feuille « À vérifier » (toutes les alertes). La bande des stockages,
l'activité récente, la prochaine synchro et la liste « À vérifier » des maquettes `TableauDeBord-*` ne sont plus sur
l'écran ; ces maquettes restent la référence pour les lignes d'alerte de la feuille. Règles de gravité :
`docs/spec/etape2.md` §7.

Dock : Accueil (maison, onglet à part entière qui s'ouvre avec son libellé quand il est actif) · Jobs · Historique · Stockages. Le bouton « Nouveau job » n'apparaît que sur l'onglet Jobs.

Les icônes de ces maquettes sont des SVG proches de Material Symbols ; l'app utilise Material Symbols Rounded.
