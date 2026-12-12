plugins {
    id("com.android.application") version "8.7.3"
}

val externalBuildDir = providers.gradleProperty("logisticsBuildDir")
if (externalBuildDir.isPresent) {
    layout.buildDirectory.set(file(externalBuildDir.get()))
}

android {
    namespace = "dev.inquiry.logistics"
    compileSdk = 33
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "dev.inquiry.logistics"
        minSdk = 26
        targetSdk = 33
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
