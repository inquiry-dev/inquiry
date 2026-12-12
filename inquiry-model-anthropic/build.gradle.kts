plugins {
    id("com.android.library")
    `maven-publish`
}

android {
    namespace = "io.github.inquirydev.anthropic"
    compileSdk = 37
    defaultConfig { minSdk = 26 }
    publishing { singleVariant("release") }
}

dependencies {
    api(project(":inquiry-core"))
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
