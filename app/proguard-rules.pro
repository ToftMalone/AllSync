# Règles R8 de la release (docs/spec/etape2.md §1). OkHttp, Room, Tink, WorkManager et Compose apportent les leurs.

# Attributs utiles aux traces de plantage et aux bibliothèques qui lisent les annotations ou les génériques.
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*,SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# ---- SFTP : jsch (mwiede) -------------------------------------------------------------------------------------------
# jsch crée ses algorithmes (chiffrements, échanges de clés, signatures, compression) par Class.forName à partir de
# noms écrits dans sa configuration : sans ces règles, R8 les retire et la connexion échoue (« Algorithm … not found »).
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**
# Options facultatives de jsch (Kerberos, JNA, Log4j, compression zlib externe…) absentes d'Android.
-dontwarn org.ietf.jgss.**
-dontwarn com.sun.jna.**
-dontwarn org.newsclub.net.unix.**
-dontwarn org.apache.logging.log4j.**
-dontwarn org.slf4j.impl.**
-dontwarn com.jcraft.jzlib.**
-dontwarn org.bouncycastle.jsse.**

# ---- SMB : smbj + mbassador + BouncyCastle --------------------------------------------------------------------------
# smbj publie ses événements par mbassador, qui trouve les abonnés par leurs annotations @Handler (réflexion).
-keep class com.hierynomus.** { *; }
-keep class net.engio.mbassy.** { *; }
-keepclassmembers class * {
    @net.engio.mbassy.listener.Handler *;
}
-dontwarn com.hierynomus.**
-dontwarn net.engio.mbassy.**
# Filtres EL de mbassador : jamais utilisés par smbj.
-dontwarn javax.el.**
# BouncyCastle sert à smbj (MD4, AES-CMAC, AES-CCM/GCM) et à jsch ; ses fournisseurs se chargent par réflexion.
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
-dontwarn org.bouncycastle.**

# ---- FTP / FTPS : Apache commons-net -------------------------------------------------------------------------------
# Les analyseurs de LIST peuvent être créés par leur nom de classe (DefaultFTPFileEntryParserFactory).
-keep class org.apache.commons.net.ftp.parser.** { *; }
-dontwarn org.apache.commons.net.**

# ---- Journalisation : slf4j-nop, trouvé par ServiceLoader ----------------------------------------------------------
-keep class org.slf4j.nop.** { *; }
-keep class * implements org.slf4j.spi.SLF4JServiceProvider { *; }
-dontwarn org.slf4j.**

# ---- Tink : les protos générés sont lus par réflexion (règles livrées, rappel prudent) -------------------------------
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
