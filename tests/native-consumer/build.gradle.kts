plugins {
    id("com.android.application") version "9.2.0"
}

providers.environmentVariable("INQUIRY_BUILD_DIR").orNull?.let { output ->
    layout.buildDirectory.set(file(output).resolve(name))
}

android {
    namespace = "io.github.inquirydev.nativefixture"
    compileSdk = 37
    ndkVersion = "25.2.9519653"

    defaultConfig {
        minSdk = 26
        targetSdk = 37
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    externalNativeBuild.cmake {
        path = file("src/main/cpp/CMakeLists.txt")
        version = "3.22.1"
        providers.environmentVariable("INQUIRY_BUILD_DIR").orNull?.let {
            buildStagingDirectory = file(it).resolve("native-staging/inquiry-native-consumer")
        }
    }

    buildFeatures { prefab = true }
    sourceSets {
        getByName("test").kotlin.srcDir("src/fixture/kotlin")
        getByName("androidTest").kotlin.srcDir("src/fixture/kotlin")
    }
    testOptions.unitTests.all {
        providers.gradleProperty("fixtureNativeLibraryPath").orNull?.let { path ->
            it.systemProperty("java.library.path", path)
            // The desktop JNI fixture keeps process-wide state across Robolectric sandboxes.
            it.forkEvery = 1
        }
    }
}

dependencies {
    // The standalone fixture consumes the built AARs directly. Maven supplies the transitive dependencies.
    implementation(files(providers.gradleProperty("nativeAar"), providers.gradleProperty("coreAar")))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("junit:junit:4.13.2")
}
