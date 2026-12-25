plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    kotlin("plugin.compose")
    id("app.cash.sqldelight") version "2.0.2"
    id("com.android.application")
}

kotlin {
    jvmToolchain(21)
    jvm()
    androidTarget()

    sourceSets {
        // M28/M31 platform-neutral logic lives in commonMain so that when androidTarget()
        // is wired (needs AGP from dl.google.com), no file moves are required.
        commonMain.dependencies {
            implementation(project(":kernel"))
            implementation(project(":api"))
            implementation(project(":ui-common"))
            implementation(project(":settings"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
            implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.6.1")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
        }

        val jvmMain by getting {
            dependencies {
                implementation(project(":kernel"))
                implementation(project(":api"))
                implementation(project(":storage"))
                implementation(project(":settings"))
                implementation(project(":runtime-host"))
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
                implementation("app.cash.sqldelight:runtime:2.0.2")
                implementation("app.cash.sqldelight:sqlite-driver:2.0.2")
                implementation("org.xerial:sqlite-jdbc:3.45.2.0")
                // jvmMain has no Compose UI of its own, but the Compose Compiler Gradle plugin
                // (kotlin.plugin.compose) runs its version check against every compilation in
                // this module, androidTarget included — it fails hard without the runtime on
                // the classpath even here. Unused at runtime, only satisfies that check.
                implementation("androidx.compose.runtime:runtime:1.7.5")
            }
        }

        val jvmTest by getting {
            dependencies {
                implementation(project(":api"))
                implementation(project(":settings"))
                implementation(kotlin("test-junit"))
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
                implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.6.1")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
                implementation("app.cash.sqldelight:sqlite-driver:2.0.2")
                implementation("org.xerial:sqlite-jdbc:3.45.2.0")
            }
        }

        // androidMain sourceSet — uncomment when androidTarget() is wired.
        val androidMain by getting {
            dependencies {
                implementation(project(":kernel"))
                implementation(project(":api"))
                implementation(project(":storage"))
                implementation(project(":settings"))
                implementation(project(":runtime-host"))
                implementation("dev.aidos.tcr:aidos-tcr:0.1.0")
                implementation("app.cash.sqldelight:android-driver:2.0.2")
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
                implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.6.1")
                
                // Compose and Material Design 3
                implementation("androidx.compose.ui:ui:1.7.5")
                implementation("androidx.compose.material3:material3:1.3.1")
                implementation("androidx.compose.material:material-icons-extended:1.7.5")
                implementation("androidx.compose.foundation:foundation:1.7.5")
                implementation("androidx.activity:activity-compose:1.9.3")
                implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
                implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
                
                // Navigation
                implementation("androidx.navigation:navigation-compose:2.8.3")
                
                // Android core
                implementation("androidx.core:core-ktx:1.15.0")
                implementation("androidx.appcompat:appcompat:1.7.0")
                implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
                // AidosService : LifecycleService (RFC-0050) — the foreground service hosting
                // RuntimeServiceHost.
                implementation("androidx.lifecycle:lifecycle-service:2.8.6")
                // WorkManager for bounded deterministic preparation (RFC-0050, D24)
                implementation("androidx.work:work-runtime-ktx:2.9.1")
                
                // For scoped storage and file access
                implementation("androidx.documentfile:documentfile:1.0.1")
            }
        }
    }
}

sqldelight {
    databases {
        create("ScheduledJobsDb") {
            packageName.set("dev.aidos.androidapp")
            srcDirs.setFrom("src/commonMain/sqldelight")
        }
    }
}

// android { } — uncomment when androidTarget() is wired.
android {
    namespace = "fi.italeino.aidos"
    compileSdk = 35

    // lintVital (run by assembleRelease) builds a lint model that cannot resolve the aidos-tcr
    // included build ("Could not find jar for project :aidos-tcr"). It is not needed to produce the APK.
    lint {
        checkReleaseBuilds = false
    }

    defaultConfig {
        applicationId = "fi.italeino.aidos"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }
    
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    // A release build type may only reference a signingConfig that is actually
    // signing-ready (AGP's packageRelease requires storeFile once one is attached) - so the
    // keystore's presence gates both populating the config below and attaching it to the
    // release build type. Absent (e.g. no KEYSTORE_BASE64 secret in CI), the release build
    // proceeds unsigned, matching the workflow's own documented fallback.
    val releaseKeystorePath = System.getenv("KEYSTORE_FILE")
        ?: System.getenv("HOME")?.let { "$it/.android/aidos-keystore.jks" }
    val hasReleaseKeystore = releaseKeystorePath != null && File(releaseKeystorePath).exists()

    signingConfigs {
        create("release") {
            if (hasReleaseKeystore) {
                storeFile = File(releaseKeystorePath!!)
                storePassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
                keyAlias = System.getenv("KEY_ALIAS") ?: "aidos-key"
                keyPassword = System.getenv("KEY_PASSWORD") ?: storePassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
}
