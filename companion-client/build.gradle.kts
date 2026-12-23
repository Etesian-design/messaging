// Etesian's Cloud Companion client library (the ROM's etesian-companion-client): sources in work/companion.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.bompotis.etesian.companion.client"
    compileSdk {
        version = release(37)
    }
    defaultConfig {
        minSdk = 33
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
    sourceSets {
        getByName("main") {
            kotlin.setSrcDirs(listOf("../work/companion/companion/client/src"))
        }
    }
}
