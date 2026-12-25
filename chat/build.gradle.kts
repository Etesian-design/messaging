// Accounts the phone signs in to itself (XMPP): the connection, the chats' store, the service that stays connected and
// the settings pages. Ordinary source of this repository (chat/src), not a patch: the patches only hook it into
// Messaging. The ROM builds chat/src/main and chat/src/none with chat/Android.bp.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.bompotis.etesian.messaging.chat"
    compileSdk {
        version = release(37)
    }
    defaultConfig {
        minSdk = 33
        // for a build that shrinks the app: what Smack finds by name
        consumerProguardFiles("rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    // XMPP and OMEMO (GPL-3.0-or-later and GPL-3.0-only libraries) in a source folder of their own: Soong takes
    // src/none in its place, as the ROM does not carry them.
    sourceSets { getByName("main") { kotlin.directories.add("src/xmpp/java") } }
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            // the tests that need the server of tools/prosody.sh run only where it is
            it.systemProperty("prosody", project.findProperty("prosody") ?: "")
        }
    }
}

// Android has an XML parser of its own; a second copy of its classes does not build.
configurations.configureEach {
    exclude(group = "org.codelibs", module = "xpp3")
    exclude(group = "xpp3")
}
// The JVM tests take Smack's parts for Java in place of those for Android.
configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    exclude(group = "org.igniterealtime.smack", module = "smack-android")
    exclude(group = "org.igniterealtime.smack", module = "smack-xmlparser-xpp3")
}

dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core)
    implementation(libs.androidx.preference)
    implementation(libs.smack.tcp)
    implementation(libs.smack.im)
    implementation(libs.smack.extensions)
    implementation(libs.smack.experimental)
    implementation(libs.smack.omemo)
    implementation(libs.smack.omemo.signal)
    implementation(libs.smack.android)
    implementation(libs.signal.protocol)
    // The encryption's library runs on this protobuf runtime and crashes on 3.16 and later. "strictly": another
    // library that asks for a newer one stops the build, and not the first encrypted message.
    implementation("com.google.protobuf:protobuf-javalite") { version { strictly("3.10.0") } }

    testImplementation(libs.junit)
    // Android has these itself: the names and ciphers Smack asks the platform for, and SQLite
    testImplementation(libs.smack.java11)
    testImplementation(libs.bouncycastle)
    testImplementation(libs.sqlite.jdbc)
}
