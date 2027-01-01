plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "io.github.inquirydev.host"
    compileSdk = 37
    // AGP needs the NDK to strip native libraries, whose debug information records build paths.
    ndkVersion = "25.2.9519653"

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
        create("native") {
            dimension = "capabilities"
            ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        }
        create("automation") {
            dimension = "capabilities"
            applicationIdSuffix = ".automation"
            minSdk = 30
            manifestPlaceholders["inquiryDistribution"] = "NON_PLAY"
            ndk.abiFilters += setOf("arm64-v8a", "x86_64")
        }
        create("full") {
            dimension = "capabilities"
            applicationIdSuffix = ".full"
            minSdk = 30
            manifestPlaceholders["inquiryDistribution"] = "NON_PLAY"
            ndk.abiFilters += setOf("arm64-v8a", "x86_64")
        }
    }

    sourceSets.named("core") { kotlin.directories.add("src/noUiDemo/kotlin") }
    sourceSets.named("native") { kotlin.directories.add("src/noUiDemo/kotlin") }
    sourceSets.named("automation") {
        kotlin.srcDir("src/native/kotlin")
        kotlin.srcDir("src/uiDemo/kotlin")
    }
    sourceSets.named("full") {
        kotlin.srcDir("src/native/kotlin")
        kotlin.srcDir("src/uiDemo/kotlin")
        manifest.srcFile("src/automation/AndroidManifest.xml")
    }

    testOptions.unitTests.all {
        it.systemProperty("inquiryTestVariant", when {
            it.name.contains("Full") -> "full"
            it.name.contains("Automation") -> "automation"
            it.name.contains("Native") -> "native"
            else -> "core"
        })
        providers.gradleProperty("fixtureNativeLibraryPath").orNull?.let { path ->
            it.systemProperty("java.library.path", path)
            it.systemProperty("weeklyPdfNativeFixture", "true")
        }
        providers.gradleProperty("weeklyPdfOutput").orNull?.let { path ->
            it.systemProperty("weeklyPdfOutput", path)
        }
    }

    sourceSets {
        getByName("test").java.directories.add("src/handoffFixture/java")
        getByName("test").resources.directories.add("src/core/assets")
        getByName("androidTest").java.directories.add("src/handoffFixture/java")
    }
}

dependencies {
    implementation(project(":inquiry-core"))
    implementation(project(":inquiry-model-openai"))
    implementation(project(":inquiry-model-anthropic"))
    "nativeImplementation"(project(":inquiry"))
    "nativeImplementation"(project(":host-app:native-pdf"))
    "automationImplementation"(project(":inquiry"))
    "automationImplementation"(project(":host-app:native-pdf"))
    "automationImplementation"(project(":inquiry-ui-operation"))
    "fullImplementation"(project(":inquiry"))
    "fullImplementation"(project(":host-app:native-pdf"))
    "fullImplementation"(project(":inquiry-ui-screenshot"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("junit:junit:4.13.2")
}
