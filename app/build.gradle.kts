plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room3)
}

android {
    namespace = "com.allsync"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.allsync"
        minSdk = 31
        targetSdk = 37
        versionCode = 10
        versionName = "1.0.1"
    }

    buildTypes {
        // S'installe à côté de l'app publiée : son propre paquet et son propre nom (« AllSync Debug », src/debug/res).
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        // Même paquet et même nom que debug, mais réduit comme la release : assez léger pour être partagé.
        create("preview") {
            initWith(getByName("release"))
            applicationIdSuffix = ".debug"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
    }
    sourceSets["preview"].res.directories += "src/debug/res"
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // L'app force le français (util/AppLocale.kt) : un bundle ne doit pas répartir les langues entre des APK séparés.
    bundle {
        language {
            enableSplit = false
        }
    }
    // Les schémas exportés servent aussi aux tests de migration : sous Robolectric, MigrationTestHelper les lit dans
    // les assets fusionnés de la variante debug (ceux du jeu « test » ne sont pas vus). Jamais dans l'APK publié.
    sourceSets["debug"].assets.directories += "$projectDir/schemas"
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
    // BouncyCastle, jsch, smbj et commons-net apportent des fichiers en double dans META-INF.
    packaging {
        resources {
            excludes += listOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/versions/**/module-info.class",
                "module-info.class",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/*.SF",
                "META-INF/*.DSA",
                "META-INF/*.RSA",
                "META-INF/INDEX.LIST",
                "META-INF/io.netty.versions.properties",
            )
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

// Schémas de la base exportés à chaque version (migrations testables), voir docs/spec/etape2.md §3.
room3 {
    schemaDirectory("$projectDir/schemas")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        optIn.addAll(
            "androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
            "androidx.compose.material3.ExperimentalMaterial3Api",
        )
    }
}

// Banc de captures (ScreenBench) : PNG dans build/screens, seulement avec -Pscreens.
val benchScreens = providers.gradleProperty("screens").isPresent
val benchDir = layout.buildDirectory.dir("screens")
tasks.withType<Test>().configureEach {
    systemProperty("allsync.screens", benchScreens.toString())
    systemProperty("allsync.screens.dir", benchDir.get().asFile.absolutePath)
    // Le banc rend 17 écrans en graphisme natif : il lui faut de la place.
    maxHeapSize = "3g"
    // Les serveurs de test embarqués (MINA SSHD, FtpServer) créent des noms accentués : il faut un système de
    // fichiers en UTF-8, même quand la machine de build tourne en locale POSIX.
    environment("LC_ALL", "C.UTF-8")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.material.components)
    implementation(libs.room3.runtime)
    ksp(libs.room3.compiler)
    implementation(libs.sqlite.framework)
    implementation(libs.work.runtime)
    implementation(libs.tink.android)
    implementation(libs.jsch)
    implementation(libs.smbj)
    implementation(libs.bouncycastle.prov)
    implementation(libs.commons.net)
    implementation(libs.okhttp)
    implementation(libs.slf4j.nop)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.work.testing)
    testImplementation(libs.room3.testing)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.sshd.core)
    testImplementation(libs.sshd.sftp)
    testImplementation(libs.ftpserver.core)
}
