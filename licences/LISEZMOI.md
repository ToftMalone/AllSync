# Licences des polices embarquées

| Fichier (`app/src/main/res/font/`) | Police | Licence |
|---|---|---|
| `google_sans_flex.ttf` | Google Sans Flex (sous-ensemble des caractères français) | SIL Open Font License 1.1 — `OFL-GoogleSansFlex.txt` |
| `roboto_flex.ttf` | Roboto Flex (sous-ensemble des caractères français) | SIL Open Font License 1.1 — `OFL-RobotoFlex.txt` |
| `material_symbols_rounded.ttf` | Material Symbols Rounded (sous-ensemble des icônes de `Symbols.kt`) | Apache 2.0 — `Apache-2.0-MaterialSymbols.txt` |

Les deux polices de texte viennent d’All Radio Tools ; la police d’icônes est régénérée par
`scripts/fetch_fonts.py --icons` (nécessite `pip install fonttools brotli`).

# Licences des bibliothèques embarquées (étape 2)

Les fichiers `LICENSE` et `NOTICE` des bibliothèques sont retirés de l'APK (`packaging.resources.excludes` dans
`app/build.gradle.kts`, ils existent en double). Leurs mentions sont reprises ici et dans Réglages › À propos.

| Bibliothèque | Usage | Licence |
|---|---|---|
| JSch (fork `com.github.mwiede:jsch`) | SFTP | BSD 3-Clause |
| SMBJ (`com.hierynomus:smbj`), ASN-One | SMB 2/3 | Apache 2.0 |
| MBassador | événements internes de SMBJ | MIT |
| Bouncy Castle (`bcprov-jdk18on`) | chiffrement SMB (MD4, AES-CMAC/CCM/GCM), Ed25519 de JSch | MIT (Bouncy Castle Licence) |
| Apache Commons Net | FTP et FTPS | Apache 2.0 |
| OkHttp, Okio | WebDAV, mise à jour depuis GitHub | Apache 2.0 |
| Room, WorkManager, DataStore (AndroidX) | base de données, arrière-plan, réglages | Apache 2.0 |
| Tink (`tink-android`) | coffre des mots de passe et des clés | Apache 2.0 |
| Protocol Buffers (lite) | dépendance de Tink | BSD 3-Clause |
| SLF4J (`slf4j-nop`) | journal muet des bibliothèques | MIT |
