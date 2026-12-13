plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "io.github.inquirydev.host"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.inquirydev.host"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    flavorDimensions += "capabilities"
    productFlavors {
        create("core") { dimension = "capabilities" }
        create("automation") {
            dimension = "capabilities"
            applicationIdSuffix = ".automation"
            minSdk = 30
            manifestPlaceholders["inquiryDistribution"] = "NON_PLAY"
            ndk.abiFilters += setOf("arm64-v8a", "x86_64")
        }
    }
}

dependencies {
    implementation(project(":inquiry-core"))
    add("automationImplementation", project(":inquiry-ui-operation"))
    add("automationImplementation", project(":inquiry"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("junit:junit:4.13.2")
}
