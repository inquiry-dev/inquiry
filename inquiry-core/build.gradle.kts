plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.serialization")
    `maven-publish`
}

android {
    namespace = "io.github.inquirydev"
    compileSdk = 37
    defaultConfig { minSdk = 26 }
    buildFeatures { buildConfig = true }
    publishing { singleVariant("release") }
}

androidComponents {
    beforeVariants(selector().withBuildType("release")) { variant ->
        variant.hostTests.values.single { it.type == "UnitTest" }.enable = true
    }
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
    testRuntimeOnly("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}

components.configureEach {
    if (name == "release") {
        val release = this
        publishing.publications.register<MavenPublication>("release") {
            from(release)
        }
    }
}
