plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.repower.vpn"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.repower.vpn"
        minSdk = 24
        targetSdk = 34
        versionCode = 190
        versionName = "1.9.0"
    }

    // Three APKs: arm64-v8a (new phones), armeabi-v7a (old phones) and a universal one.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true
        }
    }

    signingConfigs {
        create("repower") {
            storeFile = file("C:/Users/AKV/Desktop/repowervpn/RepowerVPN/debug - Copy.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("repower")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("repower")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    lint {
        abortOnError = false
    }

    // The Compose sources live in the repo, outside this module:
    //   <repo>\compose-gradle\app  ->  <repo>\compose-src
    // The four updater classes are copied from <repo>\java_src into a generated
    // package directory so the Compose app can call DeltaUpdateManager directly
    // (fresh class loaded before the legacy native dexes).
    sourceSets {
        getByName("main") {
            java.srcDirs("src/main/java", "../../compose-src", "build/generated/updater-src")
        }
    }
}

val syncUpdaterSources = tasks.register<Copy>("syncUpdaterSources") {
    val repoRoot = rootProject.projectDir.parentFile
    from(repoRoot.resolve("java_src")) {
        include("DeltaUpdateManager.java", "DeltaPatch.java", "NetworkPolicy.java", "UpdateInstallReceiver.java")
    }
    into(layout.buildDirectory.dir("generated/updater-src/io/repower"))
}

tasks.named("preBuild") {
    dependsOn(syncUpdaterSources)
}

dependencies {
    implementation("androidx.compose.runtime:runtime:1.7.3")
    implementation("androidx.compose.ui:ui:1.7.3")
    implementation("androidx.compose.ui:ui-graphics:1.7.3")
    implementation("androidx.compose.foundation:foundation:1.7.3")
    implementation("androidx.compose.animation:animation:1.7.3")
    implementation("androidx.compose.material3:material3:1.3.0")
    implementation("androidx.compose.material:material-icons-extended:1.7.3")

    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.navigation:navigation-compose:2.8.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
}


