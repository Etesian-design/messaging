// AOSP's recipient chips (frameworks/opt/chips, the module libchips), with Etesian's patch: sources in work/chips.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.android.ex.chips"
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
            java.setSrcDirs(listOf("../work/chips/src"))
            res.setSrcDirs(listOf("../work/chips/res"))
        }
    }
}

dependencies {
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.core)
}
