plugins {
    id("com.android.library")
}

android {
    namespace = "io.github.inquirydev.host.weeklypdf"
    compileSdk = 37
    ndkVersion = "25.2.9519653"

    defaultConfig {
        minSdk = 26
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        externalNativeBuild.cmake { arguments += "-DANDROID_STL=c++_static" }
    }

    externalNativeBuild.cmake {
        path = file("src/main/cpp/CMakeLists.txt")
        version = "3.22.1"
        providers.environmentVariable("INQUIRY_BUILD_DIR").orNull?.let {
            buildStagingDirectory = file(it).resolve("native-staging/weekly-pdf")
        }
    }

    buildFeatures { prefab = true }
}

dependencies {
    implementation(project(":inquiry"))
}
