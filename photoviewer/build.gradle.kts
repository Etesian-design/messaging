// AOSP's photo viewer (frameworks/opt/photoviewer, the module libphotoviewer): sources in work/photoviewer.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.android.ex.photo"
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
            java.setSrcDirs(listOf("../work/photoviewer/src", "../work/photoviewer/activity/src"))
            res.setSrcDirs(listOf("../work/photoviewer/activity/res", "../work/photoviewer/res"))
        }
    }
}

dependencies {
    compileOnly(libs.androidx.annotation)
    api(libs.androidx.core)
    api(libs.androidx.legacy.core.ui)
    api(libs.androidx.legacy.core.utils)
    api(libs.androidx.fragment)
}
