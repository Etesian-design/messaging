// Etesian's AI assistant: the backends, the agent and its tools, the chats, their settings pages and the agents API
// for other Etesian apps (docs/agents-api.md). Ordinary source of this repository (ai/src), not a patch: the patches
// only hook it into Messaging. The ROM builds the same sources with ai/Android.bp.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.bompotis.etesian.messaging.ai"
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
    // The on-device model runtime (LiteRT-LM): its own source folder, so Soong (ai/Android.bp builds src/main only)
    // leaves it out until the ROM carries the library; the engine finds it by name (Local.kt).
    sourceSets { getByName("main") { kotlin.directories.add("src/litert/java") } }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

// Some tests read the sources themselves (the manifest): without this Gradle would show their last result after a change there.
tasks.withType<Test>().configureEach {
    inputs.files(rootProject.fileTree(".") { include("work/messaging/src/**", "work/messaging/AndroidManifest.xml", "ai/src/main/**") })
        .withPropertyName("sources").withPathSensitivity(PathSensitivity.RELATIVE)
}

dependencies {
    implementation(project(":companion-client"))
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.preference)
    implementation(libs.litertlm.android)
    testImplementation(libs.junit)
    // The JVM unit tests run the parsers and the agent without Android: this stands in for the platform's own.
    testImplementation(libs.json)
}
