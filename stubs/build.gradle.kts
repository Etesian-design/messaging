// Compile-only stand-ins for classes the platform build has and the SDK does not. Nothing of this is in the APK.
plugins {
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

sourceSets["main"].java.setSrcDirs(listOf("src"))
