plugins {
    id("com.android.library")
    `maven-publish`
}

android {
    namespace = "io.github.inquirydev.nativebridge"
    compileSdk = 37
    ndkVersion = "25.2.9519653"

    defaultConfig {
        minSdk = 26
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        externalNativeBuild.cmake { arguments += "-DANDROID_STL=none" }
        consumerProguardFiles("consumer-rules.pro")
    }

    externalNativeBuild.cmake {
        path = file("src/main/cpp/CMakeLists.txt")
        version = "3.22.1"
        providers.environmentVariable("INQUIRY_BUILD_DIR").orNull?.let {
            buildStagingDirectory = file(it).resolve("native-staging/inquiry")
        }
    }

    buildFeatures { prefabPublishing = true }
    prefab.create("inquiry") { headers = "src/main/cpp/include" }
    publishing { singleVariant("release") }
}

dependencies {
    api(project(":inquiry-core"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}

components.configureEach {
    if (name == "release") {
        val release = this
        publishing.publications.register<MavenPublication>("release") {
            artifactId = "inquiry-native"
            from(release)
        }
    }
}
