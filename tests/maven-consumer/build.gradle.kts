import io.github.inquirydev.gradle.InquiryExtension.Distribution

plugins {
    id("com.android.application") version "9.2.0"
    id("io.github.inquirydev.gradle")
}

val inquiryVersion = providers.gradleProperty("inquiryVersion").getOrElse("0.1.0-local")
val scenario = providers.gradleProperty("scenario").getOrElse("bom")

android {
    namespace = "io.github.inquirydev.consumer"
    compileSdk = 37

    defaultConfig {
        minSdk = when (scenario) {
            "low-min-sdk" -> 25
            "play-direct", "play-transitive", "play-compile-only" -> 30
            else -> 26
        }
        targetSdk = 37
        // The test AAR can merge even without a distribution declaration.
        manifestPlaceholders["inquiryDistribution"] = "UNDECLARED"
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("play") {
            dimension = "distribution"
            ndk.abiFilters += "armeabi-v7a"
        }
        create("enterprise") {
            dimension = "distribution"
            minSdk = 30
            ndk.abiFilters += setOf("arm64-v8a", "x86_64")
        }
    }
}

inquiry {
    distribution.put("enterpriseDebug", Distribution.NON_PLAY)
    distribution.put("enterpriseRelease", Distribution.NON_PLAY)
}

dependencies {
    if (scenario in setOf("explicit", "mixed", "plugin-version")) {
        val coreVersion = if (scenario == "plugin-version") "0.0.1-fixture" else inquiryVersion
        implementation("io.github.inquiry-dev:inquiry-core:$coreVersion")
    } else {
        implementation(platform("io.github.inquiry-dev:inquiry-bom:$inquiryVersion"))
        implementation("io.github.inquiry-dev:inquiry-core")
    }
    add("enterpriseImplementation", "io.github.inquiry-dev:inquiry-ui-screenshot:$inquiryVersion")
    add("enterpriseImplementation", "io.github.inquiry-dev:inquiry-native:$inquiryVersion")

    when (scenario) {
        // The BOM aligns the older request before the plugin checks the graph.
        "bom" -> add("playRuntimeOnly", "io.github.inquiry-dev:inquiry-core:0.0.1-fixture")
        "mixed" -> add("playRuntimeOnly", "io.github.inquiry-consumer-fixtures:old-client:$inquiryVersion")
        "play-direct" -> add("playImplementation", "io.github.inquiry-dev:inquiry-ui-operation")
        "play-transitive" -> add("playRuntimeOnly", "io.github.inquiry-consumer-fixtures:screen:$inquiryVersion")
        "play-compile-only" -> add("playCompileOnly", "io.github.inquiry-dev:inquiry-ui-operation:$inquiryVersion")
        "unsupported-abi" -> add("playImplementation", "io.github.inquiry-dev:inquiry-native")
    }
    testImplementation("junit:junit:4.13.2")
}
