> ✅ 19/12/2026 : Thomas a validé toutes les recommandations de la section 10.A. Elles font foi pour l'étape 1. La section 10.B reste à trancher avant l'étape 2.

# AllSync — SPEC étape 1 (squelette, thème, composants partagés, navigation 17 écrans, données fictives)

Consolidation de : `art-theme.md`, `art-build.md`, `art-nav.md`, `art-home.md`, `libs.md`, `mq-onboarding.md`,
`mq-create.md`, `mq-config.md`, `mq-sync.md` (même dossier) + relecture du brief
(`/home/user/AllSync/docs/brief.html`), du `CLAUDE.md` du repo et vérifications ponctuelles dans la référence.

Abréviations : `ART/` = `/home/user/toftmalone/all-radio-tools/app/src/main/java/com/allnetworktools/` ;
`MQ/` = `docs/design/A/` (= `/tmp/claude-0/s/021938536875/scratchpad/maquettes/A/`). 1 px maquette = 1 dp ; font-size px = sp.

---

## 0. Décisions déjà prises (CLAUDE.md du repo, commits b8d62ca → 1cb5ed1) — elles priment sur le brief

| Sujet | Décision |
|---|---|
| Package / repo | `com.allsync` / `ToftMalone/AllSync` |
| Distribution | GitHub uniquement → `MANAGE_EXTERNAL_STORAGE` autorisé (pas de flavor Play) |
| Langue | Français seul, **tous les textes dans `strings.xml`** |
| Thème sombre | Dérivé automatiquement de la palette rosée (= `RoseDark` d'ART) ; couleurs dynamiques ON par défaut |
| Stockages | **SMB, SFTP, WebDAV (dont Nextcloud), FTP et FTPS.** Pas de cloud propriétaire, **ni clé USB, ni carte SD** (le stockage « Téléphone » = stockage interne reste, c'est la source/destination locale) |
| Licence | GPL-3.0 (« seule ») ; ne jamais copier le code OnAir d'ART (`ART/data/sdr/*`, fichiers avec en-tête SPDX OnAir) |
| Mises à jour | In-app via GitHub Releases, comme ART (`ART/update/AppUpdater.kt`) |
| Git | `main` seulement, pas de PR, pas de branche, commits FR petits, compiler avant push, jamais de release sans « oui » explicite |

⚠ Conséquence : les maquettes montrent encore clé USB / carte SD (voir §9 discordances D1) → questions Q2/Q3.

---

## 1. Gradle — versions exactes à reprendre d'ART

Sources : `ART/../../../../../gradle/libs.versions.toml` (42 l.), `app/build.gradle.kts` (97 l.), `settings.gradle.kts`, `gradle.properties`, wrapper.

```toml
[versions]
agp = "9.4.1"                 # AGP 9 : Kotlin intégré → PAS de plugin org.jetbrains.kotlin.android
kotlin = "2.4.20"             # pour le plugin org.jetbrains.kotlin.plugin.compose
composeBom = "2026.09.00"
material3 = "1.5.0-alpha29"   # épinglé hors BOM : MaterialExpressiveTheme, MaterialShapes, toShape(), MotionScheme.expressive()
activityCompose = "1.13.0"    # BackHandler, PredictiveBackHandler
lifecycle = "2.11.0"          # runtime-compose (collectAsStateWithLifecycle), viewmodel-compose
coreKtx = "1.19.1"
datastore = "1.2.1"           # ART ; 1.3.0 (2026-10-21) dispo — garder 1.2.1 à l'étape 1 (fidélité), monter plus tard
coroutines = "1.11.0"
mdc = "1.14.0"                # com.google.android.material:material → MaterialColors.harmonize/getColorRoles
junit = "4.13.2"
robolectric = "4.16.1"
[plugins]
android-application = { id = "com.android.application", version.ref = "agp" }
kotlin-compose = { id = "org.jetbrains.kotlin.plugin.compose", version.ref = "kotlin" }
```
Alias de libs identiques à ART : `androidx-core-ktx, androidx-activity-compose, androidx-lifecycle-runtime-compose,
androidx-lifecycle-viewmodel-compose, androidx-datastore-preferences, compose-bom, compose-ui, compose-ui-graphics,
compose-ui-tooling, compose-foundation, compose-material3 (version.ref material3), kotlinx-coroutines-android,
material-components, compose-ui-test-junit4, compose-ui-test-manifest, robolectric, junit`.

`app/build.gradle.kts` (adapter d'ART l.8-96) :
```kotlin
android {
    namespace = "com.allsync"
    compileSdk { version = release(37) { minorApiLevel = 2 } }        // API 37.2, DSL AGP 9
    defaultConfig { applicationId = "com.allsync"; minSdk = 31; targetSdk = 37; versionCode = 1; versionName = "0.1" }
    buildTypes {
        debug { applicationIdSuffix = ".debug" }                       // label "AllSync Debug" via src/debug/res
        release { isMinifyEnabled = true; isShrinkResources = true
                  proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro") }
        create("preview") { initWith(getByName("release")); applicationIdSuffix = ".debug"
                  signingConfig = signingConfigs.getByName("debug"); matchingFallbacks += "release" }
    }
    sourceSets["preview"].res.directories += "src/debug/res"
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    testOptions { unitTests { isIncludeAndroidResources = true } }
    buildFeatures { compose = true; buildConfig = true }
}
kotlin { compilerOptions {
    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    optIn.addAll("androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
                 "androidx.compose.material3.ExperimentalMaterial3Api") } }
```
- `settings.gradle.kts` : copie d'ART, `rootProject.name = "AllSync"`, `include(":app")`, `RepositoriesMode.FAIL_ON_PROJECT_REPOS`, google()+mavenCentral().
- `gradle.properties` : `-Xmx4g -Dfile.encoding=UTF-8`, `caching=true`, `configuration-cache=true`, `useAndroidX`, `nonTransitiveRClass`.
- Wrapper : `gradle-9.8.0-bin.zip`, `distributionSha256Sum=bafd5ce9cfaea0fbccfdc8439a1ac42fbd4cd9c89dc9a988228d8a2639a58e6c`.
- **Ne pas** copier `gradle/verification-metadata.xml` à l'étape 1 (vérification ON dans ART ; l'ajouter quand les deps seront figées).
- `proguard-rules.pro` vide (comme ART). `generateLocaleConfig` : inutile tant qu'on est FR seul → ne pas l'activer (sinon `res/resources.properties` `unqualifiedResLocale=fr-FR`).
- Libs des étapes suivantes (NE PAS ajouter à l'étape 1 ; à valider par Thomas) : jsch `com.github.mwiede:jsch:2.28.9` (≥2.28.6, CVE), smbj 0.15.0 (+ `BCSecurityProvider`), commons-net 3.13.0, OkHttp 5.5.1 (WebDAV maison), Room 3.0.3 + KSP 2.3.16, WorkManager 2.12.0, Tink 1.24.0, bcprov 1.87 optionnel. Voir `libs.md`.

Manifest étape 1 (d'après ART l.50-78) : `android:name=".AllSyncApplication"`, `allowBackup="false"`,
`dataExtractionRules` (tout exclu), `enableOnBackInvokedCallback="true"`, `supportsRtl`, thème XML
`android:Theme.Material.Light.NoActionBar` (+ values-night `android:Theme.Material.NoActionBar`),
`windowBackground=@color/window_bg` (#FFF8F7 / nuit #191113), barres transparentes, splash Android 12
(`windowSplashScreenAnimatedIcon`, durée 1000, `windowSplashScreenIconBackgroundColor=#8C4A5A`), activité unique
`singleTop`, `adjustResize`, pas de `configChanges`. Permissions déclarées dès l'étape 1 (pour l'écran Autorisations) :
`MANAGE_EXTERNAL_STORAGE`, `POST_NOTIFICATIONS`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `ACCESS_FINE_LOCATION`,
`INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`, `ACCESS_LOCAL_NETWORK` (cf. Q10).
Les FGS/boot/UIDT viendront avec le moteur.

---

## 2. Arborescence proposée (module unique `:app`, comme ART)

```
app/src/main/java/com/allsync/
  AllSyncApplication.kt          // open class, singletons `open val … by lazy` (ART AntApplication.kt l.55-70) ; Res.context
  MainActivity.kt                // enableEdgeToEdge(); setContent { AllSyncApp(vm) } ; splash exit 280 ms (ART l.81-130)
  MainViewModel.kt               // NavState + trail (copie ART l.133-161), settings, FakeRepository
  nav/Page.kt                    // Page, Tab, NavState, parentPage()
  model/                         // StorageType, Storage, Job, SyncMode, Trigger, RunSummary, HistoryEntry, Conflict, FolderEntry…
  data/SettingsRepository.kt     // DataStore "settings" (ART data/SettingsRepository.kt l.19-74)
  data/fake/FakeRepository.kt    // toutes les données des maquettes (§7)
  util/Strings.kt                // S(@StringRes, args), P(@PluralsRes, n, args) (ART util/Strings.kt)
  ui/AllSyncApp.kt               // racine : thème, Onboarding vs MainShell, Snackbar (ART ui/AntApp.kt l.78-99)
  ui/MainShell.kt                // couche Accueil(onglets) + feuille de page (container transform, predictive back) + DockLayer
  ui/pages/PageHost.kt           // ToolBackStack/ToolBack, PageColumn, fade-through, routage when(page)
  ui/theme/{Theme.kt, Color.kt, Type.kt, Symbols.kt}
  ui/components/{Motion.kt, Basics.kt, RollingText.kt, FloatingDock.kt, FloatingActionBar.kt, ShapedIcon.kt,
                 JobCard.kt, EndpointPair.kt, GroupedList.kt, StatTile.kt, ConflictCard.kt, StepHeader.kt,
                 SyncProgress.kt, Fields.kt (champs « filled » maison), Chips.kt, PageHeader.kt}
  ui/onboarding/Onboarding.kt    // Bienvenue, Permissions, PremierStockage, Pret (+ AjoutStockage embarqué)
  ui/home/HomeScreen.kt          // Accueil (onglet Jobs) + RunningHero
  ui/history/HistoryScreen.kt
  ui/storages/{StoragesScreen.kt, AddStorageScreen.kt}
  ui/job/{JobScreen.kt, AnalysisScreen.kt, RunningScreen.kt, DoneScreen.kt}
  ui/newjob/{NewJobScreen.kt (étapes 1-3), FolderPickerScreen.kt}
  ui/settings/SettingsScreen.kt
app/src/main/res/font/{google_sans_flex.ttf, roboto_flex.ttf, material_symbols_rounded.ttf}
app/src/main/res/values/strings.xml   // FR par défaut (langue unique) ; values-night/colors.xml
scripts/fetch_fonts.py                // copie adaptée d'ART (sous-ensemble d'icônes AllSync)
```
En-tête des fichiers portés d'ART (GPL §5a) : `// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12`.

---

## 3. Thème et tokens

### 3.1 Palette de repli = `RoseLight` d'ART (copie exacte, `ART/ui/theme/Color.kt:13-51`) — recoupée avec les 17 maquettes

Comptage des hex dans `MQ/*.dc.html` : #524345 ×120, #8C4A5A ×103, #FFFFFF ×97, #22191B ×68, #3A0718 ×39, #F1E4E5 ×31,
#F6EAEB ×26, #2F6A3E ×23, #FFD9E0 ×21, #FFF8F7 ×20, #D7C1C4 ×17, #FCF0F1 ×16, #B2F1BA/#00210C ×14, #847375 ×14 …
→ **toutes les couleurs neutres des maquettes sont exactement les rôles de RoseLight**.

| Rôle M3 | Clair (maquettes = brief) | Sombre (RoseDark) | Usage maquette |
|---|---|---|---|
| primary / onPrimary | **#8C4A5A** / #FFFFFF | #FFB1C1 / #551D2D | boutons pleins, FAB, home du dock, switch ON, % |
| primaryContainer / on | **#FFD9E0** / #3A0718 | #713343 / #FFD9E0 | onglet actif du dock, hero, tonal, chip/radio sélectionnés |
| secondary / container / on | #75565C / #FFD9E0 / #2B151A | #E4BDC3 / #5C3F44 / #FFD9E0 | (non utilisé) |
| tertiary / container / on | #7B5733 / #FFDCBE / #2C1600 | #EDBD91 / #60401E / #FFDCBE | (non utilisé) |
| error / onError | **#BA1A1A** / #FFFFFF | #FFB4AB / #690005 | puce « 2 conflits », texte erreur |
| errorContainer / on | **#FFDAD6** / #410002 | #93000A / #FFDAD6 | conflits, « À trancher » |
| background = surface / on | **#FFF8F7** / #22191B | #191113 / #EFDFE1 | fond, pastille centrale EndpointPair |
| surfaceVariant / onSurfaceVariant | #F3DDE0 / **#524345** | #524345 / #D7C1C4 | textes secondaires |
| surfaceContainerLowest | #FFFFFF | #140C0E | lignes dans groupes, badges, cartes version |
| surfaceContainerLow | **#FCF0F1** | #22191B | lignes Historique/Dossier, carte dernière synchro, activité |
| surfaceContainer | **#F6EAEB** | #261D1F | conteneurs de groupes, cartes permission, carte progression, conflit |
| surfaceContainerHigh | **#F1E4E5** | #312829 | dock, barre d'actions, boutons ronds, champs texte |
| surfaceContainerHighest | #EBDEE0 | #3C3234 | piste de progression, segments à venir, switch OFF |
| outline / outlineVariant | #847375 / #D7C1C4 | #9F8C8F / #524345 | bord boutons outlined / chips, points inactifs |
| inverseSurface / inverseOnSurface / inversePrimary | #382E30 / #FEEDEF / #FFB1C1 | #EFDFE1 / #382E30 / #8C4A5A | snackbar |

⚠ Les notes `mq-sync.md`/`mq-onboarding.md` étiquettent mal certains niveaux (#F1E4E5 « Highest », #F6EAEB « Low ») : **faire foi = tableau ci-dessus** (= RoseLight = brief).
⚠ ART `staticColorScheme()` renvoie `NeutralLight/Dark` (bleu) : **AllSync doit renvoyer `RoseLight/RoseDark`** quand les couleurs dynamiques sont coupées.

### 3.2 Couleurs des stockages — `AccentRoles(accent, onAccent, container, onContainer)` (ART `Color.kt:84-90`, valeurs l.133-158)

| Type (`StorageType`) | Clair accent / on / container / onContainer | Sombre | Source ART | Forme ShapedIcon (maquettes) | Icône |
|---|---|---|---|---|---|
| PHONE « Téléphone » | #3A5BA9 / #FFF / #DAE2FF / #001946 | #B1C5FF / #002C71 / #23438F / #DAE2FF | wifi | carré arrondi r≈15/44, −10° | `smartphone` |
| SMB « NAS » | #2F6A3E / #FFF / #B2F1BA / #00210C | #97D5A0 / #003919 / #155129 / #B2F1BA | cell | carré arrondi r≈15-16, +18° (14° dans Job/Nouveau1/PremierStockage) | `dns` |
| SFTP « Serveur » | #5E4DB2 / #FFF / #E6DEFF / #1A0063 | #CBBEFF / #2F1A83 / #46339A / #E6DEFF | bt | trèfle 4 lobes `MaterialShapes.Clover4Leaf` | `terminal` |
| WEBDAV « Cloud perso » / Nextcloud | #7F5700 / #FFF / #FFDEA6 / #281800 | #F8BD49 / #432C00 / #604100 / #FFDEA6 | gnss | étoile 12 pointes (`MaterialShapes.Burst`, voir §5.3) | `cloud` |
| FTP « FTP / FTPS » | icône maquette **#A0412D** seulement ; rôles ART nfc : #A0412D / #FFF / #FFDAD3 / #3E0500 | #FFB4A5 / #611205 / #802A18 / #FFDAD3 | nfc | **non dessinée** | `download` (maquette) |
| (USB, retiré) | #006A6A / #FFF / #9CF1F0 / #002020 | #80D5D4 / #003737 / #004F4F / #9CF1F0 | sdr | cercle | `usb` |
| Succès (= SMB, brief) | #2F6A3E / #B2F1BA / #00210C | | `good` | | `check` |
| Erreur/conflit | #BA1A1A / #FFDAD6 / #410002 | (scheme error) | | | `warning` / `error` |

- ⚠ **FTP** : container #FFDAD3 ≈ errorContainer #FFDAD6 (indiscernables) → Q3 (reco : donner à FTP la teinte teal libérée par l'USB).
- Pistes de barre hors schéma (maquettes) : hero Accueil #F3C3CE (sur primaryContainer), capacité Téléphone #B9C8F5, NAS #8FD49B → ajouter un champ `track` à `AccentRoles` (valeurs fixes en palette statique ; `lerp(container, accent, 0.25f)` en dynamique/sombre). Hero : `lerp(primaryContainer, primary, 0.13f)`≈#F3C3CE.
- Harmonisation (brief + ART `Color.kt:161-177`, verbatim à porter) : quand dynamicColor ON, `MaterialColors.harmonize(base, scheme.primary)` puis `getColorRoles(harmonized, !dark)` pour chaque type ; recalcul `remember(scheme.primary, dark, dynamicColor)`. Renommer `NetworkColors` → `StorageColors` (`phone, smb, sftp, webdav, ftp`, `good, fair(#8A5A00), poor(#BA1A1A)`, `shadow`), `operator fun get(StorageType)`.
- Ombres (teinte #461423) : dock/barre `0 8 24 rgba(70,20,35,.22)` → `Color(0x38461423)` ; FAB `.28` → `0x47461423` (= `shadow` ART) ; pastille centrale `0 2 8 .18` → `0x2E461423` ; logo Bienvenue `0 12 32 .30` → `0x4D461423`. Implémentation : `Modifier.dropShadow(shape, Shadow(radius = 24.dp, offset = DpOffset(0.dp, 8.dp), color = …))` (compose-ui ≥1.9, à vérifier à la compilation ; repli ART `shadow(14.dp, shape, ambientColor = spotColor = 0x47461423)`).

### 3.3 Theme.kt (port de `ART/ui/theme/Theme.kt:33-159`)
```kotlin
object Motion {                                         // Theme.kt:33-41 verbatim
    val Emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)
    fun <T> standard(): SpringSpec<T> = spring(dampingRatio = 0.8f, stiffness = 380f)
    fun <T> emphasized(ms: Int, delay: Int = 0): FiniteAnimationSpec<T> = tween(ms, delay, Emphasized)
}
val AllSyncShapes = Shapes(extraSmall = RoundedCornerShape(4.dp), small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp), large = RoundedCornerShape(20.dp), largeIncreased = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp), extraLargeIncreased = RoundedCornerShape(32.dp))      // Theme.kt:43-51
class Haptics(view: View, enabled: Boolean) { tick(); segment(); confirm(); longPress(); threshold() }  // Theme.kt:53-63 verbatim
@Composable fun AllSyncTheme(settings: AppSettings, content: @Composable () -> Unit) {
    val dark = isDarkTheme(settings)                    // System/Light/Dark
    val scheme = when { !settings.dynamicColor -> if (dark) RoseDark else RoseLight
                        dark -> dynamicDarkColorScheme(ctx); else -> dynamicLightColorScheme(ctx) }   // minSdk 31 : pas de check SDK
    val storage = remember(scheme.primary, dark, settings.dynamicColor) {
        if (settings.dynamicColor) harmonizedStorageColors(scheme.primary, dark) else if (dark) StorageColorsDark else StorageColorsLight }
    MaterialExpressiveTheme(colorScheme = scheme.animated(), typography = AllSyncTypography,
                            shapes = AllSyncShapes, motionScheme = MotionScheme.expressive()) {
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface,
            LocalStorageColors provides storage, LocalHaptics provides haptics, LocalAppSettings provides settings,
            LocalReduceMotion provides reduceMotion, content = content) } }
```
- `ColorScheme.animated()` (Theme.kt:130-144) : primary, onPrimary, primaryContainer, onPrimaryContainer, background, onBackground, surface, onSurface, onSurfaceVariant, surfaceContainerLow/–/High/Highest, outline, outlineVariant, inverseSurface, inverseOnSurface → `animateColorAsState(c, tween(400, easing = Motion.Emphasized))`.
- `ProvideAccent(type)` (Theme.kt:120-128) → `ProvideStorageAccent(type)` : 4 rôles `tween(350, Emphasized)`, fournit `LocalAccent` (utilisé par la feuille de page ouverte depuis une JobCard).
- `val cs @Composable get() = MaterialTheme.colorScheme` (Theme.kt:146).
- **Réduction des animations (exigence brief, absente d'ART)** : `LocalReduceMotion = Settings.Global.getFloat(cr, ANIMATOR_DURATION_SCALE, 1f) == 0f` (relu au `ON_RESUME`). Si vrai : `rememberSpin` renvoie un `State(0f)` constant (formes immobiles, angle statique de la maquette conservé), `rise/pop/fadeUp` sans délai et à l'état final, `PulseRing` non rendu. Les `tween/spring/Animatable` sont déjà mis à 0 par `MotionDurationScale` de Compose. Le délai d'affichage du snackbar (2400 ms) n'est PAS réduit.

### 3.4 Typographie (port de `ART/ui/theme/Type.kt`, 78 l.)
```kotlin
private val Weights = listOf(300, 400, 500, 600, 700, 800)
private fun variableFamily(res: Int) = FontFamily(Weights.map { w ->
    Font(res, weight = FontWeight(w), variationSettings = FontVariation.Settings(FontVariation.weight(w))) })
val GoogleSansFlex = variableFamily(R.font.google_sans_flex)   // titres, grands chiffres
val RobotoFlex = variableFamily(R.font.roboto_flex)            // reste
val SymbolsOutlined = FontFamily(Font(R.font.material_symbols_rounded, variationSettings = FontVariation.Settings(FontVariation.Setting("FILL", 0f))))
val SymbolsFilled   = FontFamily(Font(R.font.material_symbols_rounded, variationSettings = FontVariation.Settings(FontVariation.Setting("FILL", 1f))))
fun gs(size: Int, line: Int = size, weight: Int = 500, tracking: Float = 0f, tnum: Boolean = false): TextStyle   // tracking en px maquette → (px/size).em
fun rf(size: Number, line: Number = size.toFloat() * 1.4f, weight: Int = 400, tracking: Float = 0f, tnum: Boolean = false): TextStyle
```
Échelle M3 identique à ART (display 57/64, 45/52, 36/44 w400 GSF ; headline 32/40, 28/36, 24/32 w500 GSF ; titleLarge 22/28 GSF w500 ; titleMedium/Small 16/24, 14/20 RF w600 ; body 16/24, 14/20, 12/16 RF w400 ; label 14/20, 12/16 RF w600, 11/16 w500). Les écrans appellent `gs()/rf()` avec les valeurs exactes de la maquette (table §6).
Polices : copier `res/font/google_sans_flex.ttf` (171 Ko) et `roboto_flex.ttf` (87 Ko) d'ART (OFL) ; **régénérer** `material_symbols_rounded.ttf` : 13 icônes nécessaires absentes du sous-ensemble ART : `home sync terminal arrow_back_ios_new sync_alt image draft folder create_new_folder battery_charging_full notes palette visibility_off` → `scripts/fetch_fonts.py --icons` (fonts.googleapis.com ; `pip install fonttools brotli`), liste parsée depuis `Symbols.kt` (regex `=\s*"([a-z0-9_]+)"`).
`Symbol(name, modifier, size = 24.dp, filled = false, tint = LocalContentColor.current, description)` = ligature en `Text` (ART `Basics.kt:97-119`), taille dp→sp, lineHeight = taille.

Icônes AllSync (objet `Sym`) : `home sync schedule history dns terminal cloud download smartphone add close check chevron_left arrow_back_ios_new chevron_right arrow_forward arrow_back arrow_upward arrow_downward swap_vert swap_horiz sync_alt tune edit more_vert search play_arrow pause filter_alt image videocam music_note description draft folder create_new_folder warning error notifications battery_charging_full wifi bolt photo_camera verified_user notes contrast palette signal_cellular_alt visibility visibility_off`.

### 3.5 Motion — helpers à porter tels quels (`ART/ui/components/Motion.kt`, 118 l.)
| Helper | Ligne | Valeurs |
|---|---|---|
| `rememberSpin(periodMs, reverse)` + `Modifier.spinning(angle)` | 34, 43 | `infiniteRepeatable(tween(periodMs, LinearEasing))` 0→±360°, lu dans `graphicsLayer` |
| `PulseRing(color, size, periodMs = 1600, filled)` | 47 | scale 0.6→2.2, alpha 0.7→0, `tween(period, Emphasized)`, bord 2.dp |
| `BlinkDot` | 63 | alpha 1→0.25 reverse `tween(period/2, FastOutSlowIn)` |
| `Modifier.rise(index, stepMs = 45, distance = 18.dp)` | 74 | délai `min(index,8)*stepMs`, translateY `Motion.standard()`, alpha `tween(300, Emphasized)` |
| `Modifier.pop(delayMs = 0, key)` | 94 | Animatable 0→1 `spring(0.55f, 420f)` : scale 0.4+0.6v, rotationZ −40(1−v), alpha v |
| `Modifier.fadeUp(delayMs)` | 111 | `tween(400, delay, Emphasized)`, translateY 12.dp→0 + alpha |
| `RollingText(text, style, color)` | `RollingText.kt:22-48` | par caractère, clé depuis la droite ; in `slideInVertically(tween(320, Emphasized))+fadeIn(tween(220))`, out `slideOut…(320)+fadeOut(160)`, `SizeTransform(clip = true)` ; montée = entre par le bas |
Autres durées ART à réutiliser : snackbar in `Motion.standard()`, out `tween(200, Emphasized)`, translateY 20.dp, maintien 2400 ms (60 ms par caractère au-delà de 40, plus le « Délai pour agir » d'Android), forme 8.dp, bas 108.dp (24.dp sans dock) (AntApp.kt:314-340) ; `SegmentedRow` pastille glissante `spring(0.78f, 520f)`, fg `tween(250, Emphasized)` (Basics.kt:295-339) ; chip `tween(200, Emphasized)` (Basics.kt:343) ; `LevelBar` fraction `Motion.standard()` (Basics.kt:438) ; `AppearSection` = `expandVertically()+fadeIn()` / `shrinkVertically()+fadeOut()` (AdviceCard.kt:42-77).

Haptique (mapping AllSync, conventions ART) : `confirm()` = ouverture de page, « Synchroniser », « Lancer », « Créer le job », « Mettre en pause » ; `segment()` = choix de version d'un conflit, radio de mode, switch ; `tick()` = onglet du dock, bouton home, filter chips, FAB ; `threshold()` = retour prédictif à 30 %. Réglage `haptics = true` conservé dans `AppSettings` sans UI (pas dans la maquette Réglages).

---

## 4. Navigation (port d'ART : pas de lib de navigation)

### 4.1 Modèle (adapté de `ART/MainViewModel.kt:51-64, 133-161`)
```kotlin
enum class Tab { Jobs, History, Storages }                       // dock : Accueil(=Jobs) / Historique / Stockages
sealed interface Page {
    data object Root : Page                                       // couche onglets
    data class Job(val jobId: Long) : Page                        // Détail du job
    data class Analysis(val jobId: Long) : Page
    data class Running(val jobId: Long) : Page                    // EnCours
    data class Done(val runId: Long) : Page                       // Termine
    data class NewJob(val editJobId: Long? = null, val startStep: Int = 1) : Page   // étapes 1-3 = état interne
    data class FolderPicker(val side: Side) : Page                // Dossier ; résultat écrit dans le brouillon du VM
    data class AddStorage(val preset: StorageType? = null, val host: String? = null) : Page
    data object Settings : Page                                   // Réglages
}
data class NavState(val tab: Tab = Tab.Jobs, val page: Page = Page.Root)
```
`navigate{}` / `back(fallback)` / `backTarget()` : **copie verbatim d'ART** (trail ArrayDeque, troncature si la page est déjà dans la trail, cap 30, trail vidée quand `tab` change, quand on entre/sort de Root ou de Settings).
`parentPage()` : Job→Root ; Analysis(id)→Job(id) ; Running→Root ; Done→Root ; NewJob→Root ; FolderPicker→NewJob ; AddStorage→Root (onglet Stockages) ; Settings→Root.
Quand une synchro se termine sur EnCours : `navigate` vers `Done(runId)` en **remplaçant** `Running` dans la trail (on ne revient pas sur une synchro finie).
État : ViewModel seulement (comme ART ; mort du processus → Accueil). Correctif rotation (absent d'ART) : `var settled by rememberSaveable` ; si `pageOpen && settled && shown == null` → `progress.snapTo(1f); contentAlpha.snapTo(1f)` (pas de rejeu de l'ouverture).

### 4.2 MainShell (port de `ART/ui/AntApp.kt:112-268`)
- Couche 1 (Root) : `AnimatedContent(nav.tab)` fade-through `fadeIn(tween(400, 90, Emphasized)) + slideInVertically(tween(400, 90, Emphasized)) { it / 60 }` togetherWith `fadeOut(tween(90))` ; Accueil / Historique / Stockages. Chaque onglet garde ce qu'il retient (filtre, défilement) sous une page ouverte et derrière un autre onglet (`SaveableStateHolder`).
- Couche 2 (feuille de page) : 3 `Animatable` `progress`, `contentAlpha`, `back` ; ouverture `progress` `tween(520, Emphasized)` + `contentAlpha` `tween(300, delay 120, Emphasized)` (delay 0 si rouverte pendant la fermeture) ; fermeture `tween(380, EmphasizedAccelerate)` + alpha `tween(120)` ; clip `RoundRectShape(lerpRect(origin, full, p), radius = max(28.dp*(1-p), 28.dp*b))`, fond `lerp(startBg, cs.surface, p)` ; `homeVisible` ; `haptics.confirm()` à l'ouverture.
  - **Origines container-transform** (`cardBounds: SnapshotStateMap<Any, Rect>` via `onGloballyPositioned { boundsInRoot() }`) : JobCard (Accueil) → Job/Running/Analysis ; RunningHero → Running ; lignes Historique → Done/Job/Analysis ; carte « Dernière synchro » → Done ; startBg = container de la carte touchée ; rayon d'origine 28 dp (cartes) / 20 dp (lignes).
  - **Variante « glissée » (ART Settings : `translationX = (1-p)*width*0.25f`, `alpha = p`)** : Settings (bouton `tune`), NewJob (FAB), AddStorage (bouton « Ajouter »). Aussi toute page ouverte sans carte d'origine (alerte ou pastille de l'Accueil, notification, job tout juste créé, page rouverte par une rotation) : choisi à l'ouverture, gardé à la fermeture, sinon la feuille passe par un écran vide.
- Pages → pages dans la feuille : `PageHostContent` fade-through `fadeIn(tween(400, 90, Emphasized)) + slideInVertically(…){ it/60 }` / `fadeOut(tween(90))`. **En-tête : chaque écran dessine son propre en-tête** (les maquettes ont 4 gabarits différents, §6) — pas de barre partagée de 64 dp comme ART.
- Retour (port verbatim de AntApp.kt:168-194) : `closesToHome = pageOpen && !toolSteps && vm.backTarget(parentPage(nav.page)) == Page.Root` → `PredictiveBackHandler` (échelle `1 - 0.1*b`, coins `28.dp*b`, `haptics.threshold()` à 0.3, annulation `back.animateTo(0f, Motion.standard())`) ; sinon `BackHandler` : `toolBack.pop()` → `vm.back(parentPage)` → sur Root et `tab != Jobs` : retour à l'onglet Jobs.
- `ToolBackStack` / `ToolBack(enabled){}` (PageHost.kt:107-131, verbatim) pour : étapes 2-3 de NewJob (`ToolBack(step > 1) { step-- }`), descente dans Dossier (`ToolBack(path != root) { path = parent }`), conflit déplié.
- `PageColumn` (PageHost.kt:204-214) : `verticalScroll`, padding h16 (plus la barre à 3 boutons et l'encoche sur les côtés en paysage, `SideInsets`), top 4 → **ici top = inset status bar (48 dp maquette)**, bas = `LocalDockSpace` (128 dp si barre flottante/dock, 24 dp + hauteur des boutons bas sinon) + inset nav ; `LocalCardEntrance = true` → `fadeUp()`.

### 4.3 Onboarding (hors pile, comme ART `ui/onboarding/Onboarding.kt`)
`if (!settings.onboardingDone) Onboarding(vm) else MainShell(vm)` (AntApp.kt l.86). 4 écrans dans un `HorizontalPager(rememberPagerState { 4 }, beyondViewportPageCount = 0)` (`userScrollEnabled` : Q6), `animateScrollToPage` sur les CTA ; `BackHandler(page > 0) { animateScrollToPage(page-1) }` ; AjoutStockage s'affiche par-dessus PremierStockage (fade-through) via `ToolBack`. Fin (`setOnboardingDone()` DataStore `booleanPreferencesKey("onboarding_done")`) depuis Prêt : « Créer un job vide »/idées → `MainShell` + `navigate { page = NewJob(…) }` ; « Aller à l'accueil » → Root.

### 4.4 Graphe (maquettes, hrefs)
```
Bienvenue → Permissions → PremierStockage → (appareil trouvé | tuile type) AjoutStockage ; « Passer » → Pret
Pret → (idée | Créer un job vide) Nouveau1 ; Aller à l'accueil → Accueil
Accueil : tune→Reglages ; hero→EnCours ; tuile OK→Job ; tuile en cours→EnCours ; tuile conflits→Analyse ; FAB→Nouveau1 ; dock→Historique/Stockages
Job : Retour/home→Accueil ; lignes réglages→Nouveau2,Nouveau2,Nouveau3 ; Dernière synchro→Termine ; Analyser→Analyse ; Synchroniser→EnCours
Analyse : Retour→Job ; Synchroniser N→EnCours        EnCours : Retour/home→Accueil ; carte progression→Termine (proto) ; schedule→Historique
Termine : Fermer/Terminé→onglet d’origine (Accueil ou Historique) ; Voir le journal→Historique de ce job (puce « Job : X » à retirer)
  (page ouverte par une notification pendant une saisie : Fermer, Terminé, home et Historique ramènent à la saisie)
Nouveau1 ↔ Nouveau2 ↔ Nouveau3 → (Créer le job) Job ; X/Annuler→Accueil ; Parcourir→Dossier→(Retour|Choisir)→Nouveau1 ; Ajouter un stockage→AjoutStockage
Historique : ligne→Termine | Job | Analyse        Stockages : Ajouter→AjoutStockage→(Retour|Enregistrer)→Stockages        Reglages : Retour→Accueil
```
Sans cible dans les maquettes : Importer une configuration, Tout lancer, `edit`, `more_vert`, chips filtres, segmented conflit, `tune` Analyse, Mettre en pause, Exporter CSV, cartes Stockages, Chercher sur le réseau local, Tester, Thème/Données mobiles/Batterie/Vérifier, Nouveau dossier ici, Ajouter (chips), En cas de conflit, Garder les anciennes versions.

---

## 5. Composants partagés (`ui/components/`) — API et valeurs

### 5.1 FloatingDock (+ FAB) — base ART `ui/home/Dock.kt:61-157`, géométrie/couleurs maquette
```kotlin
@Composable fun FloatingDock(tab: Tab, onTab: (Tab) -> Unit, onHome: () -> Unit, modifier: Modifier = Modifier)
@Composable fun DockLayer(visible: Boolean, tab: Tab, showFab: Boolean, onTab, onHome, onNewJob)   // Row centré, gap 8 dock↔FAB
```
- Pilule : `height(64.dp).padding(8.dp)`, `spacedBy(6.dp)`, `RoundedCornerShape(32.dp)`, fond `cs.surfaceContainerHigh` (#F1E4E5), ombre `0 8 24 #461423@22 %`. Bas : `windowInsetsPadding(navigationBars).padding(bottom = 24.dp)` (brief/maquette ; ART = 28).
- Bouton Accueil : 48 rond **plein `cs.primary`**, `home` 24 `onPrimary`, `haptics.tick()` (rendu identique sur les 3 onglets dans la maquette — Q1).
- Onglets (Jobs `sync`, Historique `schedule`, Stockages `dns`) — mécanique `TabButton` ART verbatim (largeur `animateDpAsState(open|48.dp, Motion.standard())`, `shown` `tween(250, Emphasized)`, contenu décalé et clippé, icône outlined→filled en fondu, label `rf(14,20,600)`), **mais** : fermé = cercle 48 icône `onSurfaceVariant` ; ouvert = fond `primaryContainer.copy(alpha*shown)`, fg `lerp(onSurfaceVariant, onPrimaryContainer, shown)`, padding start 14 / end 18, gap 8 → `open = 14 + 24 + 8 + labelW + 18` (**pas** le minimum 128 dp d'ART).
- Squash ART (`spring(0.5f, 500f)`, scaleX +6 %, scaleY −10 %) déclenché au changement d'onglet (à confirmer, ART le déclenche au changement de réseau).
- FAB « Nouveau job » (Accueil seulement) : 64×64, `RoundedCornerShape(20.dp)`, `cs.primary`, `add` 28 `onPrimary`, ombre `#461423@28 %`, 8 dp à droite du dock, l'ensemble centré (largeur Accueil ≈ 272+8+64 = 344 dp ≤ 358).
- Affichage/masquage (DockLayer ART l.271-313) : translationY Animatable depuis 180 dp, entrée `spring(0.6f, 500f)`, sortie `tween(350, EmphasizedAccelerate)` ; scrim 150 dp `verticalGradient(Transparent, background@0.92, background)` translaté `offset*0.8`. Visible ssi `page == Root`.

### 5.2 FloatingActionBar — même pilule, pleine largeur
`@Composable fun FloatingActionBar(modifier, contentPadding = PaddingValues(8.dp), content: @Composable RowScope.() -> Unit)` : `fillMaxWidth().padding(horizontal = 16.dp)` + bas nav+24, h64, r32, `surfaceContainerHigh`, ombre .22, `spacedBy(6.dp)` (Dossier : padding `8 8 8 20`, gap 12). Mêmes anim d'entrée que le dock.
| Écran | Contenu |
|---|---|
| Job | `home` 48 transparent `onSurfaceVariant` · tonal `weight(1f)` h48 r24 `primaryContainer` `search` 20 + « Analyser » 14/600 gap 6 · plein `weight(1.3f)` `primary` `sync` 20 + « Synchroniser » |
| Analyse | `tune` 48 (« Règle pour tous les conflits ») · plein `weight(1f)` `play_arrow` 24 + « Synchroniser 129 fichiers » 15/600 gap 8 |
| EnCours | `home` 48 · plein `weight(1f)` `pause` 24 + « Mettre en pause » 15/600 · `schedule` 48 (« Historique ») |
| Dossier | Column(« Dossier choisi » 12/16 `onSurfaceVariant`, chemin 15/20/600) `weight(1f)` · plein « Choisir » h48 padding h20 r24 14/600 |

### 5.3 ShapedIcon — port de `ShapeBadge` (`ART/ui/components/StatePanel.kt:31-56`)
```kotlin
@Composable fun ShapedIcon(icon: String, shape: Shape, size: Dp, color: Color, iconColor: Color, iconSize: Dp,
    modifier: Modifier = Modifier, angle: Float = 0f /* angle statique de la maquette = phase de départ */,
    spinMs: Int = 0, reverse: Boolean = false, filled: Boolean = true)
// Box(size) { Box(matchParentSize().graphicsLayer{ rotationZ = angle + spin }.clip(shape).background(color)); Symbol(icon, iconSize, tint = iconColor) }
```
La forme tourne, l'icône reste droite (= « icône contre-rotée » de la maquette). Formes :
`MaterialShapes.Clover4Leaf.toShape()` (4 cercles r10 dans 48) ; étoile 12 pointes = path maquette `M24 2l5 4.6 6.6-1.4 …` (pointes droites, rayon intérieur ≈0.83) → **`MaterialShapes.Burst`** (12 pointes ; brief dit « cookie festonné » = `Cookie12Sided`, cf. D6) ; carré arrondi `RoundedCornerShape(r)` ; `CircleShape`.
`fun StorageType.shapeSpec()` centralise forme/angle/spin par type (une seule définition ; les angles maquette 14°/18°, r14/15/16 sont des variantes à unifier).
Spin (valeurs ART Home.kt:298-344) proposé : SMB carré 30 000 ms ; SFTP trèfle 40 000 reverse ; WebDAV étoile 30 000 ; Téléphone carré 24 000 reverse ; Bienvenue `24_000 + i*6_000`, `reverse = i % 2 == 1`, entrée `pop(i * 90)` ; Prêt/Termine badge 30 000 + `pop()`. Où ça tourne : Q5.
Tailles maquette : JobCard boîte 56 (forme 46-50, icône 24) ; Stockages 48 (forme 44-48, icône 24) ; EndpointPair 44 (r14-16, icône 24) ; Permissions 44 (r14, −8°) ; découverts 40 (r13, icône 20) ; Prêt idées 44 (icône 20) ; Bienvenue 104 r34 −14° / trèfle 112 / étoile 108 / cercle 100 / logo 132 r44 +18° (icône `sync` 56, ombre .30) ; Prêt étoile 112 + `check` 48 ; Termine étoile 120 `#2F6A3E` + `check` 52 ; Réglages À propos carré 36 r12 +18° + `sync` 20.

### 5.4 JobCard (Accueil) — base ART `NetworkCard` (`ui/home/Home.kt:224-285`)
`JobCard(job, roles: AccentRoles, onClick, modifier)` : grille 2 col `spacedBy(12.dp)`, rangées `Row(Modifier.height(IntrinsicSize.Min))`, carte `weight(1f).heightIn(min = 196.dp).fillMaxHeight()`, `RoundedCornerShape(28.dp)`, fond `roles.container`, contenu `roles.onContainer`, padding 16. Contenu : ShapedIcon 56 ; nom mt12 `rf(18,24,600)` 1 ligne ; description mt4 `rf(13,18)` 2 lignes (« DCIM → NAS · SMB » / « Sauvegarde ») ; `Spacer(weight)` ; puce d'état h28 padding h10 r14 `rf(12,16,600)` icône 16 gap 4 :
- OK : fond `surfaceContainerLowest` (#FFF), `check` + « il y a 8 min » ;
- En cours : fond `roles.accent`, texte `roles.onAccent`, « En cours · 62 % » (sans icône, % en RollingText) ;
- Conflits : fond `cs.error`, `onError`, `warning` + « 2 conflits ».
Bounds → `cardBounds[job.id]`. Pas d'état sélection/dimmed ART (pas de sélection dans AllSync) ; press = ripple. Entrée `rise(i)`.
En pause (même si Android a arrêté la synchro depuis) : carte « En pause · 62 % », « 1 en pause » sous le titre de Jobs, pastille du
tableau de bord « Documents · en pause » avec l'icône `pause`.
**RunningHero** (Accueil, dans `ui/home/`) : r28, `primaryContainer`/`onPrimaryContainer`, padding 20, Row gap 16 ; pastille 56 cercle `primary` + `sync` 24 `onPrimary` (rotation continue ? Q5) ; titre `gs(22,28,500)` « Documents se synchronise » ; mt4 `rf(13,18)` « 62 % · ensuite : Photos dans 12 min » ; mt10 `SyncProgress(Compact)`.

### 5.5 EndpointPair
`EndpointPair(source: Endpoint, dest: Endpoint, direction: Direction /*OneWay, TwoWay*/, layout: Horizontal|Vertical, onSwap: (() -> Unit)? = null, onBrowse: ((Side) -> Unit)? = null)`
- **Horizontal (Job h148, EnCours h168)** : Row gap 4, 2 cartes `weight(1f)` ; source radius `28 6 6 28` (TL TR BR BL), padding 16 ; destination `6 28 28 6`, padding `16 12 16 34` ; ShapedIcon 44 ; mt12 overline `rf(12,16,600, tracking 0.4)` MAJUSCULES « SOURCE »/« DESTINATION » ; mt2 titre `rf(17,22,600)` ; mt2 chemin `rf(13,18)` (+ ligne 2 « 1 248 fichiers · 3,4 Go » sur EnCours). Pastille centrale 48 cercle `cs.surface`, ombre .18, icône `arrow_forward` (OneWay) / `swap_horiz` (TwoWay) `primary`, top 50 (Job) / 60 (EnCours) = centrée verticalement.
- **Vertical (Nouveau1)** : Column gap 4 ; cartes h132 ; source `28 28 6 6` padding `16 16 16 20`, destination `6 6 28 28` padding `22 16 16 20` ; Row gap 14 ShapedIcon 44 r14 (source −10°, dest +14°) + overline/titre ; bas : chemin `rf(14,20,500)` `weight(1f)` + bouton « Parcourir » h40 padding h16 r20 fond `#FFFFFF` texte onContainer 13/600. Bouton inverser 44 cercle `cs.surface` ombre .18 `swap_vert` `primary` centré sur la jointure (top 112), aria « Inverser source et destination ».
- Couleurs = rôles du type de stockage de chaque côté.

### 5.6 GroupedList (port `groupShape` ART `Basics.kt:122-127`, défaut 24/8)
```kotlin
fun groupShape(index: Int, count: Int, outer: Dp = 24.dp, inner: Dp = 8.dp): Shape
@Composable fun GroupedList(containered: Boolean = true, content: …)     // containered : fond surfaceContainer, r28, padding 4, gap 2
@Composable fun GroupedRow(index, count, height = 64.dp, bg = surfaceContainerLowest, outer = 24.dp, inner = 8.dp,
                           leading, title, subtitle, trailing, onClick)
```
Variantes maquette : conteneur r28 p4 gap2 + lignes blanches 24/8 (Réglages h56, Nouveau2 h64, Nouveau3 h60, Job h64) ; nu gap2 lignes `surfaceContainerLow` 20/6 (Historique h64, Dossier h60) ; nu gap2 lignes colorées 24/6 (PremierStockage h64) / 28/8 (Prêt h72). Ligne réglage : padding `0 12 0 16`, gap 14, icône 24 `primary`, titre `rf(14,20,600)`, sous-titre `rf(12,16)` `onSurfaceVariant`, trailing `chevron_right` 20 / `Switch` (M3 par défaut : 52×32, thumb 16→24, sans icône) / valeur `rf(13)`. Radio (Nouveau2) : sélectionnée fond `primaryContainer`, textes+icône `onPrimaryContainer` (sous-titre aussi), anneau 20 2dp `primary` + point 10 ; non sélectionnée blanc, anneau `onSurfaceVariant` → transition couleur `tween(250, Emphasized)` + `haptics.segment()`.

### 5.7 StatTile
`StatTile(value: String, label: String, container: Color, content: Color, labelColor = content, size: Large|Medium)` : r24 ; **Analyse** h76 padding `12 16`, valeur `gs(28,32,500,tnum)`, label mt2 `rf(12,16,600)` ; **Termine** h84 padding `14 16`, valeur `gs(26,30,500,tnum)`, label mt4. Grille 2×2 gap 8 (`TileGrid` ART `Basics.kt:204`). Valeur en `RollingText`. Tuile neutre : `surfaceContainerHigh`/`onSurface`, label `onSurfaceVariant`.

### 5.8 ConflictCard
- Dépliée (`<article>`) : r28, `surfaceContainer`, padding 16 ; Row gap 12 : vignette 44 r14 `errorContainer`/`onErrorContainer` icône (`image`/`videocam`) ; nom `rf(15,20,600)` ; motif `rf(12,16)` `onSurfaceVariant` (« Modifié des deux côtés depuis la dernière synchro »). mt12 grille 2 col gap 8 : cartes `surfaceContainerLowest` r16 padding `10 12` : libellé `rf(12,16,700)` couleur accent du côté (Téléphone #3A5BA9, NAS #2F6A3E), date `rf(13,18)` « 18 déc., 14:02 » (« 18 déc. 2025, 14:02 » sur les deux dès que l'une n'est pas de l'année en cours), taille `rf(13,18)` « 4,2 Mo · plus récent ». mt12 groupe connecté (« Version à garder ») : 3 boutons `weight(1f)` h44 gap 2, `rf(13,…,600)` ; formes `22 6 6 22` / `6` / `6 22 22 6` ; sélectionné `primary`/`onPrimary`, autres `surfaceContainerLowest`/`onSurface` ; couleur `tween(250, Emphasized)`, `haptics.segment()`.
- Repliée : h64 r20 `surfaceContainerLow` padding h12 gap 12 ; vignette 40 r12 icône 20 ; nom `rf(14,20,600)` ; motif `rf(12,16)` ; puce « À trancher » h28 r14 `errorContainer`/`onErrorContainer` 12/600. Dépliage : `AppearSection` ART (expandVertically+fadeIn).

### 5.9 StepHeader
- `StepHeader.Onboarding(step: Int /*0..2*/, onBack: (() -> Unit)?)` : Row h48 gap 8 : bouton rond 48 `surfaceContainerHigh` `chevron_left` `onSurface` (« Retour ») | points centrés `weight(1f)` | spacer 48. Points : h8 r4 gap **6**, actif **24** dp `primary`, inactif 8 `outlineVariant` ; anim ART `Onboarding.kt:97-98` : largeur `animateDpAsState(spring(0.7f, 450f))`, couleur `tween(250, Emphasized)`. Bienvenue : points seuls, centrés, mt20 sous le texte ; Prêt : aucun.
- `StepHeader.Wizard(step: Int /*1..3*/, onClose)` : Row h48 gap 8 : bouton rond 48 `surfaceContainerHigh` `close` (« Annuler ») ; titre « Nouveau job » `gs(24,32,500)` ml4 `weight(1f)` ; compteur « 1 / 3 » `rf(13,…,600)` `onSurfaceVariant` ; mt12 3 segments `weight(1f)` h6 r3 gap 4, fait/courant `primary`, à venir `surfaceContainerHighest`, couleur `tween(250, Emphasized)`.

### 5.10 SyncProgress
`SyncProgress(fraction: Float, variant: Compact|Large, track: Color)` — barre plate (comme `LevelBar` ART `Basics.kt:438`, fraction animée `Motion.standard()`), pas de wavy :
- Compact (hero Accueil) : h6 r3, piste #F3C3CE (= `lerp(primaryContainer, primary, .13f)`), remplissage `primary`.
- Large (EnCours, carte r28 `surfaceContainer` padding 20) : Row baseline space-between « Synchronisation en cours » `rf(14,20,600)` `onSurfaceVariant` + `RollingText("62 %", gs(44,48,500,tnum), primary)` ; mt12 barre h10 r5 piste `surfaceContainerHighest` ; mt10 `rf(13,18)` « 184 / 296 fichiers · 12,4 Mo/s · reste ~1 min » ; mt14 puces blanches h32 r16 padding h12 13/600 gap 8 (`arrow_upward` 16 « 96 envoyés », `arrow_downward` 16 « 88 reçus », « 0 conflit »).

### 5.11 Autres briques (Basics/Chips/Fields/PageHeader)
- `IconCircleButton(icon, onClick, bg = surfaceContainerHigh, tint = onSurface, size = 48)` (ART `Basics.kt:418`) ; variante transparente `onSurfaceVariant` (edit, more_vert, home, tune, schedule).
- `PageHeader` : **Tab** h64 (titre `gs(32,40,500,-0.3f)`, sous-titre mt4 `rf(14,20)` `onSurfaceVariant` jamais coupé, action à droite) ; **Detail** h48 gap 8 (retour + titre `gs(24,32,500)` ml4 + actions) ; **DetailSub** h56 gap 12 (retour + titre `gs(22,28,500)` + sous-titre mt2 `rf(13,18)`) ; **Close** (Termine : `close` + « Documents » `rf(16,24,600)` `onSurfaceVariant`). Icône retour maquette = chevron (`chevron_left`), pas `arrow_back` d'ART.
- `PillButton` (ART `Basics.kt:374`) : h56 r28 15/600 (plein `primary`, tonal `primaryContainer`, outlined bord 1 `outline` texte `onSurface`) ; CTA onboarding 16/600 icône 20 gap 8 ; bouton texte h48 r24 `primary` 14/600.
- `AllSyncFilterChip` : h36 **r10**, 13/600 ; off : bord 1 `outlineVariant`, texte `onSurfaceVariant`, padding h14 ; on : `primaryContainer`/`onPrimaryContainer`, `check` 18 + gap 6, padding `0 14 0 10` ; fond `tween(200, Emphasized)`, `haptics.tick()`. Variante storage chip (Dossier) h40 r20, sélectionnée = container du type.
- `InputChip` (Nouveau3) : h36 r10 `surfaceContainerLowest`, padding `0 6 0 12`, 13/600, bouton retirer 28 `close` 16 ; « Ajouter » `add` 18 texte `primary`. Boîte r20 `surfaceContainer` padding 10 `FlowRow` gap 6.
- `StatusBadge` h28 r14 12/600 (point 8 / anneau 2dp `outline` pour hors ligne) ; `FilledField` : Nouveau1 h56 r20 `surfaceContainerHigh` 17/500, focus bord 2 `primary` ; AjoutStockage h52 r16 16sp sans bord, œil 48 `visibility`/`visibility_off`. Libellé au-dessus 13/20/600 `onSurfaceVariant`.
- `DashedAddTile` (Nouveau1) min-h56 r20 bord 2 pointillé `outlineVariant`. `Breadcrumb` (Dossier) h48 r24 `surfaceContainer` padding h6 gap 2. `Snackbar` (ART AntApp.kt:314-340).

---

## 6. Écrans → composants (17)

| # | Écran (fichier) | Gabarit | Composants | Notes clés |
|---|---|---|---|---|
| 1 | Bienvenue | padding `48 24 0`, pas d'en-tête | ShapedIcon ×5 (illustration h320 mt24), titre `gs(45,52,500,-0.5)` mt32, slogan `gs(20,28,500)` mt8, texte `rf(15,22)` mt12, StepHeader points mt20, PillButton « Commencer » + bouton texte « Importer une configuration » (bas 24, gap 4) | texte cite « clé USB » (D1) |
| 2 | Permissions | `48 16 0` | StepHeader(1), titre `gs(30,36,500)` mt20, sous-titre `rf(15,22)` mt8, 4 cartes **séparées** r28 gap 8 padding `14 14 14 16` (fond accordé = SMB container + icône carrée tournée ; sinon `surfaceContainer` + cercle 44 `primaryContainer`), actions « Accordé » h36 r18 blanc / « Autoriser » h40 r20 `primary` / « Plus tard » outlined, CTA « Continuer » | anim état : couleur `tween(250)`, check `pop(key)` ; entrée `rise(i, 60)` |
| 3 | PremierStockage | `48 16 0` | StepHeader(2), h2 13/20/600 `primary` + indicateur 18 dp (`CircularProgressIndicator` indéterminé, ou `LoadingIndicator` expressif — Q), GroupedList colorée 24/6 (découverts h64), grille 2 col gap 8 tuiles h80 r24 `surfaceContainer`, bouton outlined « Passer pour l'instant » h56 15/600 | contenu scrollable, la grille déborde sur le bouton à 844 dp ; 6 tuiles → 4 (D1) |
| 4 | Pret | padding top **72**, pas de points | ShapedIcon étoile 112, titre `gs(30,36,500)` mt20 « C'est prêt\u00A0! », texte mt6, h2 mt28, GroupedList colorée 28/8 h72 + `chevron_right`, PillButton « Créer un job vide » (`add` AVANT) + texte « Aller à l'accueil » (gap 8) | nom du stockage dynamique |
| 5 | Accueil | Tab header | PageHeader.Tab (« AllSync », salutation, `tune`→Réglages), RunningHero mt20, « Mes jobs » 16/24/600 + « Tout lancer » (texte 40 h), grille JobCard mt12, DockLayer + FAB | |
| 6 | Job | Detail h48 (`edit`, `more_vert`) | EndpointPair H148 mt16, h2 « Réglages du job » 16/24/600 mt20, GroupedList 3×64, h2 « Dernière synchro », carte r28 `surfaceContainerLow` padding 16 (pastille 48 `#2F6A3E` check), FloatingActionBar | |
| 7 | Analyse | DetailSub h56 | StatTile×4 (76) mt16, chips filtre mt16 (Tout, À copier, Conflits✓, Ignorés), ConflictCard dépliée mt12 + repliée mt8, FloatingActionBar | |
| 8 | EnCours | Detail h48 (`more_vert`) | EndpointPair H168 TwoWay, SyncProgress Large mt12, h2 « Activité » mt20, liste gap 4 lignes h60 r16 `surfaceContainerLow` (vignette 40 r12), FloatingActionBar | lignes nouvelles : `rise` + surbrillance `fresh()` d'ART `LiveRows.kt:28-109` |
| 9 | Termine | Close | ShapedIcon étoile 120 mt32 + `pop()`, titre `gs(28,34,500)` mt16, sous-titre `rf(14,20)` mt4, StatTile×4 (84) mt24, carte prochaine synchro r24 `surfaceContainerLow` mt12, 2 PillButton bas (tonal « Voir le journal », plein « Terminé ») | |
| 10 | Nouveau1 | StepHeader.Wizard(1) | label + FilledField « Nom du job », EndpointPair Vertical mt20, DashedAddTile mt16, barre bas : outlined « Annuler » `weight(1f)` + plein « Suivant » `weight(2f)` + `arrow_forward` | |
| 11 | Dossier | DetailSub h56 | chips stockage (LazyRow) mt12, Breadcrumb mt12, liste dossiers nue 20/6 h60 (vignette 40 r12 `primaryContainer` `folder` ; fichier grisé sans chevron), bouton texte « Nouveau dossier ici » `create_new_folder`, FloatingActionBar(variante chemin) | descente = ToolBack |
| 12 | Nouveau2 | Wizard(2) | h2 « Mode » 15/22/600, GroupedList radio (Miroir `arrow_forward`, Bidirectionnel `sync_alt`, Sauvegarde `download`), h2 « Quand synchroniser », GroupedList switches ×4, barre « Retour » / « Suivant » | |
| 13 | Nouveau3 | Wizard(3) | h2 + boîte InputChips ×2 (mt 20 / 16), h2 « Options », GroupedList h60 (2 chevrons, 2 switches), barre « Retour » / « Créer le job » (`check` AVANT) | |
| 14 | Historique | Tab (action `download` « Exporter en CSV ») | chips filtre mt16, sections « Aujourd'hui »/« Hier » h2 13/20/600 `onSurfaceVariant`, GroupedList nue 20/6 h64 (avatar 40 cercle container du type), trailing check `#2F6A3E` / badge « À trancher » / `error` `#BA1A1A`, DockLayer sans FAB | |
| 15 | Stockages | Tab (bouton plein « Ajouter » h48 r24 `add` 20) | cartes r28 gap 8 padding `14 16` (ShapedIcon 48, titre 16/22/600, sous-ligne 12/16, barre capacité h4 r2 mt6, StatusBadge), DockLayer sans FAB | carte USB grise (D1) |
| 16 | AjoutStockage | Detail h56 titre `gs(22,28,500)` | radiogroup grille 3 col gap 8 tuiles h64 r20 (sélection = container du type + outline 2 inset accent), formulaire gap 12 FilledField h52 r16 (Nom, Adresse + Port 96, Utilisateur, Mot de passe + œil), bouton texte « Chercher sur le réseau local » `wifi`, barre bas tonal « Tester » 1 / plein « Enregistrer » 2 | `imePadding()` |
| 17 | Reglages | Detail h48 titre `gs(24,32,500)` | h2 13/20/600 `primary` mt16, GroupedList (Apparence : Thème `contrast` « Système » ; Couleurs dynamiques `palette` switch / Synchronisation : En arrière-plan `sync` switch ; Optimisation de batterie `battery_charging_full` sous-titre vert ; Données mobiles `signal_cellular_alt` « Jamais » / Notifications : Conflits et erreurs switch), carte À propos r28 `primaryContainer` (« AllSync 0.1 », « Vérifier » h40 r20 blanc) | Couleurs dynamiques et Thème branchés pour de vrai sur `AppSettings` dès l'étape 1 |

---

## 7. Données fictives (`FakeRepository`, valeurs des maquettes)
- Jobs : Photos (Téléphone `/DCIM/Camera` → NAS·SMB `/photos/Pixel`, Sauvegarde, toutes les heures, Wi-Fi + en charge, filtres `*.jpg *.heic *.mp4` / `.thumbnails/ .trashed-*`, OK « il y a 8 min ») ; Documents (Téléphone `/Documents` ⇄ Nextcloud `/Documents`, Bidirectionnel, en cours 62 %, 184/296, 12,4 Mo/s) ; Musique (Serveur SFTP → Téléphone, Miroir, « hier, 23:10 ») ; 4e job « Sauvegardes » (maquette : → clé USB, « Au branchement », 2 conflits) → **à redéfinir** (Q2).
- Stockages : Téléphone (41 Go libres, 84 %), NAS SMB (2,1 To libres, 58 %, En ligne), Serveur SFTP (port 22, clé SSH), Nextcloud (WebDAV · HTTPS) + FTP de démonstration si validé.
- Analyse Photos : 128 / 2 / 5 / 4 010 (= 4 145, 6 s) ; conflits `PXL_20261218_1402.jpg` (Téléphone 18 déc. 14:02 4,2 Mo / NAS 13:40 4,1 Mo), `PXL_20261214_vid.mp4` (Renommé sur le NAS).
- Run Documents : 152 envoyés · 312 Mo, 144 reçus · 96 Mo, 0 conflit, 952 inchangés, 21:24, 1 min 48 s, prochaine 22:24. Activité : `Facture_2026-12.pdf`, `Notes réunion.md`, `Plan_reseau.drawio`.
- Historique : 5 lignes (Aujourd'hui ×3, Hier ×2), « 126 synchros en décembre ».
- Dossier : `/photos/Pixel` → 2024 (2 318), 2025 (3 041), 2026 (4 012 · modifié aujourd'hui), Captures (412). `.nomedia` (fichier, 0 o) reste dans les données mais est masqué : fichiers cachés masqués (décision de Thomas).
- Découverte : NAS-MAISON (SMB 192.168.1.20), raspberrypi.local (SFTP 192.168.1.42).
- Formats FR : séparateur de milliers et espace avant « ! ? : » = U+202F/U+00A0 (`NumberFormat` `Locale.FRANCE`), apostrophe typographique ’, pluriels via `plurals` (« 0 conflit », « 2 conflits »).

---

## 8. Fichiers de référence à porter et comment

| ART | → AllSync | Mode |
|---|---|---|
| `ui/theme/Theme.kt` (159 l.) | `ui/theme/Theme.kt` | Motion, AntShapes, Haptics : verbatim ; `AllSyncTheme` adapté (Rose en repli, StorageColors, LocalReduceMotion) |
| `ui/theme/Color.kt` (179 l.) | `ui/theme/Color.kt` | RoseLight/RoseDark verbatim ; AccentRoles (+`track`) ; NetworkColors→StorageColors ; harmonisation verbatim ; supprimer Neutral* |
| `ui/theme/Type.kt` (78 l.) | `ui/theme/Type.kt` | verbatim (renommer AntTypography) |
| `ui/theme/Symbols.kt` (228 l.) | `ui/theme/Symbols.kt` | réécrire la liste (§3.4) |
| `ui/components/Motion.kt` (118 l.) | idem | verbatim + garde reduce-motion |
| `ui/components/RollingText.kt` (54 l.) | idem | verbatim |
| `ui/components/StatePanel.kt` l.31-56 | `ShapedIcon.kt` | ShapeBadge + `angle` statique |
| `ui/components/Basics.kt` (459 l.) | `Basics.kt`, `Chips.kt` | Symbol, groupShape, IconCircleButton, PillButton, LevelBar, TileGrid, AntFilterChip (r10), StatusChip, SegmentedRow (pour Thème ?) |
| `ui/components/AdviceCard.kt` l.42-77, `LiveRows.kt` l.28-109 | ConflictCard, activité EnCours | AppearSection, rise+fresh |
| `ui/home/Dock.kt` (157 l.) | `FloatingDock.kt` | TabButton verbatim, couleurs/géométrie maquette, + FAB |
| `ui/home/Home.kt` l.123-285 | `HomeScreen.kt`, `JobCard.kt` | grille IntrinsicSize, cartes, bounds |
| `ui/AntApp.kt` l.78-313 | `AllSyncApp.kt`, `MainShell.kt` | container transform, predictive back, DockLayer, Snackbar : quasi verbatim |
| `ui/pages/PageHost.kt` l.94-214 | `pages/PageHost.kt` | ToolBackStack, ToolBack, TopBarAction, fade-through, PageColumn |
| `MainViewModel.kt` l.51-64, 133-161 | `MainViewModel.kt`, `nav/Page.kt` | navigate/back/backTarget verbatim, `network`→`tab` |
| `ui/onboarding/Onboarding.kt` (210 l.) | `ui/onboarding/Onboarding.kt` | structure pager + indicateur + pop/rise ; 4 écrans selon maquette |
| `data/SettingsRepository.kt` l.19-74 | idem | AppSettings (theme, dynamicColor, haptics, onboardingDone, backgroundSync, notifyIssues, mobileData) |
| `util/Strings.kt` | idem | S()/P() (sans le repli JVM `ant.strings`) |
| `MainActivity.kt` l.13-130 | idem | splash exit (280 ms, scale 1.15, attente ≤1200 ms), pas de restart locale nécessaire (FR seul) |
| `res/values/themes.xml`, `values-night/colors.xml`, `xml/data_extraction_rules.xml`, `scripts/fetch_fonts.py` | idem | adaptés |
| `update/AppUpdater.kt` + `UpdateBanner.kt` | étape ultérieure | repo `ToftMalone/AllSync`, UA `AllSync/$version` |
| `data/sdr/*`, tout fichier SPDX OnAir | **jamais** | — |

---

## 9. Discordances maquettes ↔ brief ↔ décisions (à signaler à Thomas)

- **D1 — Clé USB / carte SD** (retirées par décision) encore présentes : Bienvenue (« … Nextcloud ou une clé USB »), PremierStockage (tuiles Clé USB, Carte SD), AjoutStockage (tuiles Clé USB, Carte SD → grille 3×2), Stockages (carte « Clé USB · Débranchée »), Accueil (job « Sauvegardes · Backups → clé USB · Au branchement »), Historique (ligne Sauvegardes, avatar USB), Nouveau1 (« NAS, serveur SFTP, WebDAV, clé USB… »), brief (palette USB #006A6A/#9CF1F0, permissions « clé USB et carte SD via SAF »). Le sous-titre Bienvenue « sans passer par un cloud tiers » reste cohérent avec « pas de cloud propriétaire ».
- **D2 — Couleur de JobCard** : brief « couleurs du stockage de destination », mais Musique (« Serveur → Téléphone ») est violette = couleur de la **source** SFTP. Règle cohérente avec les 4 cartes : couleur du stockage **distant** (côté non-Téléphone).
- **D3 — Icône de job** : Photos `dns`, Documents `cloud`, Sauvegardes `usb` (= type de stockage) mais Musique `music_note` (= contenu). Idem avatars Historique.
- **D4 — Dock** : brief « Accueil, Jobs, Historique, Stockages » + « bouton Accueil rond » ; maquette : Accueil = cercle primaire plein **sur les 3 onglets** et « Jobs » pointe aussi vers Accueil (doublon). ART : le bouton home est transparent (couleur `onContainer`) et l'onglet actif est `accent`/`onAccent`, largeur ouverte min 128 dp ; maquette : `primaryContainer`, pilule compacte (14/24/8/label/18). ART bas = nav+28 dp, brief/maquette 24 dp.
- **D5 — GroupedList** : brief « 24 dp aux extrémités, 8 dp entre » ; maquettes : 24/8 (Réglages, Job, Nouveau2/3), 20/6 (Historique, Dossier), 24/6 (PremierStockage), 28/8 (Prêt) ; Permissions = cartes séparées r28 gap 8 (ART : groupShape 24/8 gap 6).
- **D6 — Formes** : brief « cookie festonné » ; maquettes = étoile 12 pointes droites (`Burst`) ; brief AntShapes « 8, 12, 20, 24, 28, 32 » mais maquettes utilisent aussi 6, 10, 14, 16, 34, 44 ; rayons/angles des badges d'un même type varient (SMB 14°/18°, r14/15/16 ; Téléphone r14/15/16).
- **D7 — Typo** : brief « titre d'écran 22–24 sp » ; maquettes aussi 30 (onboarding), 28 (Termine), 45 (Bienvenue), 32 (onglets). 3 gabarits d'en-tête de détail (h48/24 sp, h56/22 sp+sous-titre, Termine sans h1). ART = barre unique 64 dp `gs(22,28)`.
- **D8 — Nom du Wi-Fi** : brief « ACCESS_FINE_LOCATION demandée seulement si l'option est activée », maquette Permissions la propose dès l'onboarding (avec « Plus tard » seulement) ; et aucune option « seulement sur mon réseau » n'existe dans Nouveau2 (seulement « Wi-Fi uniquement »).
- **D9 — `ACCESS_LOCAL_NETWORK`** : absente du brief et des maquettes, mais **obligatoire** à targetSdk 37 pour SMB/SFTP/WebDAV/FTP sur le LAN et pour la découverte de PremierStockage (déjà déclarée dans ART, manifest l.23).
- **D10 — StepHeader** : brief « Fermer ou retour, titre, barre ou points » ; onboarding sans titre dans l'en-tête, wizard avec compteur « 1 / 3 » non mentionné.
- **D11 — SyncProgress** : brief « barre arrondie, pourcentage en RollingText » sur Accueil, mais le % de l'Accueil est dans une phrase 13 sp (hero) ; deux variantes (6 dp / 10 dp).
- **D12 — Historique** : brief « mène vers Synchro terminée, Analyse » ; maquette aussi vers Job (ligne Photos) ; lignes d'hier non cliquables.
- **D13 — Retours** : maquettes EnCours « Retour → Accueil » même depuis Job→EnCours ; ART renverrait à l'écran précédent (trail). Reco : trail ART (les hrefs sont des raccourcis de prototype).
- **D14 — Libs (étapes suivantes)** : brief propose sshj (reco jsch 2.28.9, déjà dans ART), sardine (reco OkHttp 5.5.1), FGS `dataSync` (limite 6 h/24 h depuis Android 15, pas de démarrage depuis BOOT_COMPLETED → reco UIDT API 34+ pour « Synchroniser », WorkManager 2.12.0 pour le planifié) ; « Mots de passe chiffrés Keystore » → security-crypto déprécié, reco Tink 1.24.0 + Keystore.
- **D15 — Réglages** : icône d'accès `tune` (pas `settings`) ; pas d'entrée licences/mentions légales (requis GPL §5d si on porte du code ART), pas de réglage haptique (ART en a un).
- **D16 — Données incohérentes** (normal, exemples) : Prêt « Récupérer ma musique · NAS → Musique, copie miroir » vs Accueil « Musique · Serveur → Téléphone · Miroir · SFTP » ; heures 21:12 / 21:24 / « il y a 8 min ».
- **D17 — Animations** : aucune dans les maquettes (DCLogic vide) ; tout vient d'ART ; transitions sans équivalent ART à valider (Q12, Q15).
- **D18 — Couleur FTP** : seule l'icône #A0412D est dessinée ; son container ART (#FFDAD3) se confond avec errorContainer #FFDAD6.

---

## 10. QUESTIONS OUVERTES pour Thomas (dédupliquées, avec recommandation)

### A. À trancher avant/pendant l'étape 1
1. **Dock : bouton Accueil rond plein + onglet « Jobs » qui mène aussi à l'Accueil.** Reco : garder exactement la maquette (cercle `primary` constant sur les 3 onglets, « Jobs » = onglet actif de l'Accueil) ; le bouton Accueil ramène à l'onglet Jobs et remonte en haut de la grille. Un vrai écran « liste des jobs » plus tard si besoin.
2. **Clé USB / carte SD retirées : que mettre à la place dans les maquettes ?** Reco : PremierStockage et AjoutStockage = 4 tuiles NAS / Serveur / Cloud perso / FTP en **grille 2×2** (h80 resp. h64) ; Stockages sans carte USB ; 4e job d'Accueil « Sauvegardes · Documents → FTP · Chaque nuit » ; Bienvenue « … Nextcloud ou un serveur FTP, sans passer par un cloud tiers » ; Nouveau1 « NAS, serveur SFTP, WebDAV, FTP… » ; ligne Historique Sauvegardes avec avatar FTP. Le « Téléphone » reste (stockage interne).
3. **Couleur, forme et icône du type FTP** (non dessinées ; container ART ≈ couleur d'erreur). Reco : reprendre la teinte teal libérée par l'USB (#006A6A / #9CF1F0 / #002020), forme **cercle** (seule forme pas encore prise), icône de la maquette `download` (ou `swap_vert`).
4. **Règle de couleur/icône d'une JobCard** (brief « destination » ≠ maquette Musique). Reco : couleur, forme et icône = type du stockage **distant** (côté non-Téléphone) ; `music_note` de Musique remplacé par l'icône SFTP `terminal` (même règle pour les avatars Historique).
5. **Quelles formes tournent ?** Reco (comme ART et le brief « cartes de job et stockages ») : JobCard 56, cartes Stockages 48, illustration Bienvenue, badges Prêt et Termine, logo À propos ; **fixes** dans EndpointPair, listes, Historique, Permissions, découverts ; périodes ART 24–40 s (§5.3) ; arrêt complet si « Supprimer les animations ». La pastille `sync` du hero : rotation continue 1 tour/1,6 s pendant la synchro ? (reco : non, statique, pas d'équivalent ART).
6. **Onboarding : swipe entre écrans ?** Reco : non (boutons + retour seulement, `userScrollEnabled = false`), défilement `animateScrollToPage` d'ART ; retour système sur Bienvenue = quitter l'app ; sur Prêt = revenir à PremierStockage ; pas de « Passer » global (absent de la maquette).
7. **Parcours PremierStockage → AjoutStockage → ?** Reco : AjoutStockage s'ouvre dans l'onboarding (pré-rempli : type, hôte, port selon l'appareil/la tuile), « Enregistrer » revient à **Prêt** ; « Passer pour l'instant » → Prêt.
8. **Prêt sans stockage (après « Passer »)** : texte et idées supposent « NAS-MAISON ». Reco : « Tu pourras ajouter un stockage depuis l'onglet Stockages. », masquer les idées, garder « Créer un job vide » et « Aller à l'accueil ».
9. **Idées de premier job** : Reco : ouvrent Nouveau job 1 **pré-rempli** (nom, source, destination = stockage ajouté, mode, planification) ; depuis le 26/12/2026, le dossier distant de Documents et de Musique reste à choisir ; l'onboarding est marqué terminé au départ de Prêt.
10. **Écran Autorisations** : (a) étape 1 = vraies demandes système ou états factices ? Reco : vraies demandes (MANAGE_EXTERNAL_STORAGE via `ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION`, POST_NOTIFICATIONS, `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`), c'est de l'UI pure. (b) « Continuer » bloqué tant que l'accès aux fichiers n'est pas accordé ? Reco : oui (brief : seul bloquant). (c) Ajouter une 5e carte « Réseau local — Recommandé · pour trouver et joindre ton NAS » (`ACCESS_LOCAL_NETWORK`, indispensable à targetSdk 37) ? Reco : oui. (d) « Nom du Wi-Fi » : garder la carte avec « Plus tard » seul et ne demander la position qu'à l'activation d'une option « seulement sur mon Wi-Fi » à ajouter plus tard dans Nouveau job 2 ? Reco : oui. (e) États « refusé » / « refusé définitivement » : reco bouton « Réglages » (ouvre la fiche de l'app).
11. **« Importer une configuration »** (Bienvenue) sans cible. Reco : masqué à l'étape 1 ; plus tard import d'un JSON exporté depuis Réglages via le sélecteur système.
12. **Transitions (toutes ont un équivalent ART, à confirmer)** : JobCard/hero/ligne Historique/carte « Dernière synchro » → page en container transform (520/380 ms) ; Réglages, Nouveau job (FAB), Ajouter un stockage → glissé ART « Settings » (25 % + fondu) ; page→page et onglet→onglet → fade-through 400/90 ms ; étapes du wizard → fade-through interne ; retour prédictif seulement vers l'Accueil. Et **sans équivalent ART** : apparition/disparition du FAB quand on change d'onglet (reco : `pop` inverse du FAB + recentrage du dock en `Motion.standard()`).
13. **Wizard Nouveau job** : retour système aux étapes 2-3 = étape précédente (reco oui) ; « X » avec des données saisies → dialogue « Abandonner ce job ? » (reco : oui, seulement si quelque chose a changé) ; défilement + `imePadding` sur petits écrans (reco oui).
14. **Lignes de réglages du Détail du job, crayon `edit`, menu `more_vert`** : reco : réutiliser l'écran Nouveau job en **mode édition** démarrant à l'étape visée (barre bas « Annuler » / « Enregistrer ») ; `more_vert` = menu Dupliquer / Désactiver / Supprimer (inactifs à l'étape 1). Sur EnCours `more_vert` = « Arrêter la synchro ».
15. **Synchro en cours avec données fictives** : reco : simuler une progression (≈1 % par seconde, RollingText, activité qui défile) et passer automatiquement à « Synchro terminée » à 100 % (en remplaçant EnCours dans l'historique de navigation) ; « Mettre en pause » → « Reprendre » (`play_arrow`) — état pause non dessiné.
16. **Hero de l'Accueil** quand aucune synchro ne tourne / quand plusieurs tournent. Reco : masqué s'il n'y en a pas (la grille remonte, `AppearSection`) ; s'il y en a plusieurs, le premier + « et 1 autre ».
17. **Règle de tap** : JobCard en cours → EnCours, avec conflits → Analyse, sinon → Détail (comme la maquette) ; lignes Historique : réussie → Synchro terminée (ce run), conflits → Analyse, échec → Détail du job, toutes cliquables (y compris « Hier »). Reco : oui. Précisé ensuite : conflits → Analyse et échec → Détail du job ne valent que pour la dernière synchro du job (conflits encore à trancher) ; une plus ancienne ouvre sa Synchro terminée, avec une pastille neutre « 2 conflits » si elle en avait.
18. **« Tout lancer »** : reco : met tous les jobs en file et les lance l'un après l'autre, sans confirmation (sauf en données mobiles, etape2 §6.1) ; à l'étape 1 → ouvre EnCours du premier.
19. **Réglages « Thème » et « Données mobiles »** (choix non dessinés). Reco : dialogue M3 à boutons radio (Système / Clair / Sombre ; Jamais / Toujours ; « Fichiers < 10 Mo », sans effet, retiré le 26/12/2026) ; Thème et Couleurs dynamiques actifs dès l'étape 1.
20. **Mentions légales GPL** (code porté d'ART) : pas d'entrée dans Réglages. Reco : toucher la carte « À propos » ouvre un dialogue (version, GPL-3.0, lien vers le code, crédit « Interface adaptée de All Radio Tools », licences des polices OFL / Material Symbols Apache-2.0), comme ART `SettingsScreen.kt:72-79, 203-211`.
21. **Fidélité aux maquettes là où ART diffère** — reco suivre la maquette : dock `surfaceContainerHigh` + onglet `primaryContainer` compact ; dock à 24 dp au-dessus de la barre de navigation ; ombres exactes (`dropShadow`) ; en-têtes propres à chaque écran (pas la barre 64 dp d'ART) ; icône retour chevron ; indicateur d'étapes 24×8 gap 6 ; cartes Permissions séparées.
22. **Indicateur « Recherche en cours »** (PremierStockage, 18 dp) : reco `CircularProgressIndicator` indéterminé 18 dp `primary` (le `LoadingIndicator` expressif à formes n'a pas d'équivalent ART).
23. **Typographie française** : reco espaces insécables fines (U+202F) pour les milliers et avant « ! ? : », apostrophe ’ partout.

### B. Pour les étapes suivantes (moteur, stockages) — à poser maintenant ou plus tard
24. **Ordre des stockages** (question du brief encore ouverte) : reco SMB puis SFTP, puis WebDAV, puis FTP/FTPS.
25. **Bibliothèques** : reco jsch 2.28.9 (au lieu de sshj), OkHttp 5.5.1 + WebDAV maison (au lieu de sardine), smbj 0.15.0 (+ BC 1.87), commons-net 3.13.0, Room 3.0.3 + KSP 2.3.16, DataStore 1.3.0, WorkManager 2.12.0, Tink 1.24.0 + Android Keystore.
26. **Exécution en arrière-plan** : reco « Synchroniser » = job UIDT (API 34+, sans limite 6 h/24 h du FGS dataSync), synchros planifiées = WorkManager périodique (≥15 min) avec reprise fichier par fichier ; notification de progression au design de la maquette (titre, %, Pause).
27. **Modes** : Miroir = suppression côté destination → avertissement à la sélection ? (reco oui) ; bouton inverser masqué en Bidirectionnel ? (reco non, il reste utile) ; « Garder les anciennes versions » sans objet en Sauvegarde ? (reco masqué). ✅ Confirmé par Thomas (questions-etape1 B50).
28. **Options de conflit** (« En cas de conflit : Me demander ») : reco Me demander / Le plus récent gagne / Téléphone gagne / Stockage gagne / Garder les deux ; « Les deux » = renommage `nom (conflit AAAA-MM-JJ HHmm).ext` ; « Règle pour tous les conflits » (`tune` d'Analyse) = feuille avec ces choix, mémorisable dans le job. ✅ Confirmé par Thomas (questions-etape1 B50).
29. **Analyse** : bouton « Synchroniser N fichiers » actif même s'il reste des conflits non tranchés (ils sont ignorés et restent « À trancher ») ? reco oui ; compteur mis à jour en direct ; un seul conflit déplié à la fois (accordéon) ; écran d'attente pendant la comparaison (non dessiné) : reco SyncProgress indéterminé + compteur. Précisé le 26/12/2026 : toucher « N fichiers à supprimer » (de chaque côté) ouvre la liste de ces fichiers, conflits tranchés compris : nom, taille si connue et dossier, par chemin, dans la feuille des choix ; elle se ferme si l'analyse est refaite. Revu avec Thomas le 01/01/2027 (« savoir précisément ce qui va se passer ») : quatre tuiles d'action toujours affichées, avec le volume à copier, neutres et inactives à 0 ; conflits, renommages, ignorés et identiques en lignes dessous, puis les cartes de conflit ; plus de puces de filtre. Chaque tuile, et les lignes des renommages et des ignorés, ouvrent leur liste : envois et réceptions en groupes « Remplacent la version… » / « Gardés en deux versions » / « Nouveaux », ancien nom des renommés, dossiers entiers et éléments illisibles des ignorés. « … puis supprimer » : le fichier compte à envoyer **et** à supprimer (« après copie vérifiée »), une seule fois dans le bouton.
30. **Planification** (« Toutes les heures ») : où choisir l'intervalle ? reco feuille 15 min / 1 h / 6 h / 1 jour en touchant la ligne ; « À chaque nouvelle photo » → libellé générique « À chaque nouveau fichier » si la source n'est pas DCIM. ✅ Confirmé par Thomas (questions-etape1 B50).
31. **Filtres inclure/exclure** : syntaxe glob, `/` final = dossier, liste vide = tout ; « Ajouter » = petit champ en ligne. ✅ Confirmé par Thomas (questions-etape1 B50).
32. **« Garder les anciennes versions »** : nombre (0–10), dossier `.allsync/` côté destination ? reco oui. ✅ Confirmé par Thomas (questions-etape1 B50).
33. **« Notifier à la fin »** : 3 choix (Jamais / En cas d'erreur / Toujours) affichés en sous-titre ; reco oui. ✅ Confirmé par Thomas (questions-etape1 B50).
34. **Dossier** : fichiers visibles mais grisés (oui), fichiers cachés masqués (✅ décidé par Thomas), tri alphabétique, « Nouveau dossier ici » = dialogue avec champ, fil d'Ariane défilant horizontalement, états chargement / vide / stockage injoignable à dessiner.
35. **AjoutStockage par type** : SMB → ajouter le champ **Partage** (absent de la maquette) et domaine optionnel ; SFTP → mot de passe ou clé (import fichier), empreinte d'hôte à confirmer au premier contact ; WebDAV → URL complète ; FTP → explicite/implicite, passif ; port auto (445/22/443/21/990). « Tester » : résultat dans le bouton (chargement → coche verte / message d'erreur sous le formulaire) ; « Enregistrer » possible sans test ? reco oui. « Chercher sur le réseau local » : feuille avec les appareils mDNS/NetBIOS.
36. **Stockages** : toucher une carte → édition (formulaire d'ajout pré-rempli + Supprimer) ; barre de capacité quand le serveur donne l'espace libre ; états « Hors ligne » / « Erreur d'identification » à dessiner ; fréquence du test de joignabilité (reco à l'ouverture de l'onglet).
37. **Historique** : filtres à choix unique (reco oui) ; regroupement Aujourd'hui / Hier / date ; conservation 90 jours ; export CSV = toutes les lignes du filtre courant via le sélecteur « Enregistrer sous ».
38. **Synchro terminée** : variantes avec erreurs / conflits restants / annulée (reco tuile 3 en `errorContainer`, badge `warning`, titre « Synchro terminée avec des erreurs ») ; « Voir le journal » → Historique filtré sur ce job ; sans planification → masquer la carte « Prochaine synchro » ; job à sens unique → tuile « reçus » remplacée par « supprimés ». Précisé ensuite : une synchro incomplète est orange (`warning`), icône et tuile « non copiés », comme dans l’Historique ; un échec dû au stockage (mot de passe refusé, identité) propose « Ouvrir le stockage ».
39. **Mise à jour in-app** : flux ART complet (bannière, dialogue, téléchargement vérifié SHA-256, installation) ; version affichée = versionName (0.1).
40. **Import/export de configuration** (lié à Q11) : format JSON sans mots de passe ? reco oui.

---
Fichiers de notes source : `/tmp/claude-0/s/021938536875/scratchpad/notes/{art-theme,art-build,art-nav,art-home,libs,mq-onboarding,mq-create,mq-config,mq-sync}.md`.
