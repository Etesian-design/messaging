// AOSP's vCard library (frameworks/opt/vcard, the module com.android.vcard): sources in work/vcard.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.android.vcard"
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
            java.setSrcDirs(listOf("../work/vcard/java"))
        }
    }
}

dependencies {
    // com.android.internal.annotations.VisibleForTesting, which the platform build has and the SDK does not
    compileOnly(project(":stubs"))
    compileOnly(libs.androidx.annotation)
}
