plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.serialization")
    `maven-publish`
}

android {
    namespace = "io.github.inquirydev.openai"
    compileSdk = 37
    defaultConfig { minSdk = 26 }
    publishing { singleVariant("release") }
}

dependencies {
    api(project(":inquiry-core"))
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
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
