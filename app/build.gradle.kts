// The Messaging app itself: LineageOS's packages/apps/Messaging with Etesian's patches, sources in work/messaging.
plugins {
    alias(libs.plugins.android.application)
}

android {
    // The code's package, as upstream's. The app's id is Etesian's own, so it installs beside a phone's own
    // com.android.messaging (the ROM keeps that id: it is the system's Messaging there).
    namespace = "com.android.messaging"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.bompotis.etesian.messaging"
        // as upstream's AndroidManifest.xml
        minSdk = 33
        targetSdk = 34
        // Releases pass the version (-PmessagingVersion=1.2.3): versionCode 10203, so every release upgrades.
        val v = (project.findProperty("messagingVersion") as String?) ?: "0.1.0"
        versionName = v
        versionCode = v.split(".").map { it.toInt() }.let { (a, b, c) -> a * 10000 + b * 100 + c }
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    packaging {
        // LiteRT-LM (the assistant's models run on the phone, ai/src/litert) comes for arm64-v8a and x86_64 only: a
        // 32-bit phone gets Messaging without it. Its GPU accelerator is left out: models run on the CPU (LiteRtRuntime),
        // so it is never loaded.
        jniLibs {
            excludes += "**/libLiteRtClGlAccelerator.so"
            // the half of LiteRT that does come for 32-bit ARM runs nothing without the rest
            excludes += listOf("**/armeabi-v7a/libLiteRt.so", "**/armeabi-v7a/liblitert_jni.so")
            // Stored as they are, not compressed: the Etesian ROM carries this APK, and Android takes the libraries of an app
            // that is part of the system straight from the APK. Elsewhere the phone keeps no second, unpacked copy.
            useLegacyPackaging = false
        }
    }

    sourceSets {
        getByName("main") {
            manifest.srcFile("../work/messaging/AndroidManifest.xml")
            java.setSrcDirs(listOf("../work/messaging/src"))
            kotlin.setSrcDirs(listOf("../work/messaging/src"))
            res.setSrcDirs(listOf("../work/messaging/res"))
            assets.setSrcDirs(listOf("../work/messaging/assets"))
        }
    }
    // libgiftranscode (work/messaging/jni) with giflib (work/giflib): GIFs made small enough for an MMS
    externalNativeBuild {
        ndkBuild {
            path = file("jni/Android.mk")
        }
    }

    buildTypes {
        release {
            optimization {
                enable = false
            }
        }
    }
    buildFeatures {
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    lint {
        // upstream's code as it is: its lint findings are not this build's to fail on
        abortOnError = false
        checkReleaseBuilds = false
    }
}

// Some tests read the sources themselves (the manifest, the names of databases): without this Gradle would show their last
// result after a change there.
tasks.withType<Test>().configureEach {
    inputs.files(rootProject.fileTree(".") { include("work/messaging/src/**", "work/messaging/res/xml/**", "work/messaging/AndroidManifest.xml", "ai/src/main/**", "chat/src/**") })
        .withPropertyName("sources").withPathSensitivity(PathSensitivity.RELATIVE)
}

dependencies {
    implementation(project(":chips"))
    implementation(project(":photoviewer"))
    implementation(project(":vcard"))
    implementation(project(":companion-client"))
    implementation(project(":ai"))
    implementation(project(":chat"))
    implementation(libs.androidx.activity)
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.collection)
    implementation(libs.androidx.core)
    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.media)
    implementation(libs.androidx.palette)
    implementation(libs.androidx.preference)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.viewpager)
    implementation(libs.material)
    implementation(libs.guava)
    implementation(libs.libphonenumber)
    implementation(libs.etesian.ui.toolbar)
    implementation(libs.etesian.ui.controls)
    implementation(libs.etesian.ui.theme)
    // Etesian's own parts of the app that need no Android (app/src/test): upstream's code has no unit tests here
    testImplementation(libs.junit)
}
