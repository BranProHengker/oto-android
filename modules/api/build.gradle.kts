// The contract between Oto and its source modules. Plain Kotlin on purpose: no Android, no
// Media3, no HTTP library, so a module can be built as its own APK and loaded at runtime against
// whatever Oto version is installed, as long as API_VERSION matches.
plugins {
    id("kotlin")
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
    testImplementation(libs.junit)
}
