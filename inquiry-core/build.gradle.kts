plugins {
    id("com.android.library")
    `maven-publish`
}

android {
    namespace = "io.github.inquirydev"
    compileSdk = 37
    defaultConfig { minSdk = 26 }
    publishing { singleVariant("release") }
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    testImplementation("junit:junit:4.13.2")
}

components.configureEach {
    if (name == "release") {
        val release = this
        publishing.publications.register<MavenPublication>("release") {
            from(release)
        }
    }
}
