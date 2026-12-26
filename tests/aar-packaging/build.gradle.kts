import groovy.json.JsonOutput
import io.github.inquirydev.gradle.InquiryExtension
import io.github.inquirydev.gradle.InquiryExtension.Distribution
import org.gradle.api.artifacts.result.ResolvedDependencyResult

plugins {
    id("com.android.application") version "9.2.0"
    id("io.github.inquirydev.gradle") apply false
}

val scenario = providers.gradleProperty("scenario").getOrElse("bom")
val inquiryVersion = providers.gradleProperty("inquiryVersion").get()
val olderInquiryVersion = providers.gradleProperty("olderInquiryVersion").get()
val sdkGroup = "io.github.inquiry-dev"
val useBom = scenario !in setOf("explicit", "mixed", "plugin-version")

if (scenario != "manifest-only") {
    apply(plugin = "io.github.inquirydev.gradle")
    configure<InquiryExtension> {
        for (buildType in listOf("Debug", "Release")) {
            distribution.put("automation$buildType", Distribution.NON_PLAY)
            if (scenario != "undeclared") {
                distribution.put("full$buildType", Distribution.NON_PLAY)
            }
        }
        if (scenario == "play-transitive") {
            distribution.put("coreRelease", Distribution.PLAY)
        }
    }
}

android {
    namespace = "io.github.inquirydev.consumer"
    compileSdk = 37
    defaultConfig {
        applicationId = "io.github.inquirydev.consumer"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    flavorDimensions += "capabilities"
    productFlavors {
        create("core") {
            dimension = "capabilities"
            applicationIdSuffix = ".core"
            if (scenario == "low-core-sdk") minSdk = 25
            // Kotlin-only consumers can use ABIs outside the native bridge's support.
            ndk.abiFilters += "armeabi-v7a"
        }
        create("native") {
            dimension = "capabilities"
            applicationIdSuffix = ".native"
            if (scenario == "low-native-sdk") minSdk = 25
            if (scenario !in setOf("unfiltered-native", "unfiltered-mlkit")) {
                ndk.abiFilters += if (scenario == "unsupported-abi") setOf("x86")
                    else setOf("arm64-v8a", "x86_64")
            }
        }
        create("automation") {
            dimension = "capabilities"
            applicationIdSuffix = ".automation"
            minSdk = if (scenario == "low-automation-sdk") 29 else 30
        }
        create("full") {
            dimension = "capabilities"
            applicationIdSuffix = ".full"
            minSdk = if (scenario == "low-screenshot-sdk") 29 else 30
            if (scenario == "screenshots-32bit") {
                ndk.abiFilters += setOf("armeabi-v7a", "x86")
            } else if (scenario !in setOf("unfiltered-full", "split-full")) {
                ndk.abiFilters += setOf("arm64-v8a", "x86_64")
            }
        }
    }
    if (scenario == "split-full") {
        productFlavors.forEach { it.ndk.abiFilters.clear() }
        splits.abi {
            isEnable = true
            reset()
            include("arm64-v8a", "x86_64")
        }
    }
}

fun sdk(module: String, version: String? = null): String =
    "$sdkGroup:$module" + (version ?: inquiryVersion.takeUnless { useBom })?.let { ":$it" }.orEmpty()

dependencies {
    if (useBom) implementation(platform("$sdkGroup:inquiry-bom:$inquiryVersion"))
    implementation(sdk("inquiry-core",
        olderInquiryVersion.takeIf { scenario == "plugin-version" }))
    if (scenario != "plugin-version") {
        implementation(sdk("inquiry-model-openai",
            olderInquiryVersion.takeIf { scenario == "mixed" || scenario == "bom" }))
        implementation(sdk("inquiry-model-anthropic"))
    }
    add("nativeImplementation", sdk("inquiry-native"))
    add("automationImplementation", sdk("inquiry-ui-operation"))
    if (scenario != "screenshots-32bit") {
        add("fullImplementation", sdk("inquiry-native"))
    }
    add("fullImplementation", sdk("inquiry-ui-screenshot"))

    when (scenario) {
        "play-direct" -> add("coreImplementation", sdk("inquiry-ui-operation"))
        "play-transitive" -> add("coreRuntimeOnly", sdk("inquiry-ui-screenshot"))
        "play-compile-only" -> add("coreCompileOnly", sdk("inquiry-ui-operation"))
        "compile-only-bridge" -> add("coreCompileOnly", sdk("inquiry-native"))
        "filtered-mlkit", "unfiltered-mlkit" ->
            add("nativeImplementation", "com.google.mlkit:text-recognition-chinese:16.0.1")
    }
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("junit:junit:4.13.2")
}

// Record the resolved components and edges for the same configurations the plugin checks.
androidComponents.onVariants { variant ->
    val classpaths = listOf(variant.compileConfiguration, variant.runtimeConfiguration)
    tasks.register(variant.computeTaskName("report", "Graph")) {
        val report = layout.buildDirectory.file("reports/packaging/${variant.name}.json")
        outputs.file(report)
        outputs.upToDateWhen { false }
        doLast {
            val result = classpaths.associate { classpath ->
                val graph = classpath.incoming.resolutionResult
                val edges = graph.allDependencies.map { dependency ->
                    check(dependency is ResolvedDependencyResult) { "Unresolved dependency: $dependency" }
                    mapOf(
                        "from" to dependency.from.id.displayName,
                        "requested" to dependency.requested.displayName,
                        "selected" to dependency.selected.id.displayName,
                        "selectedVariant" to dependency.resolvedVariant.displayName,
                        "constraint" to dependency.isConstraint,
                    )
                }
                classpath.name to mapOf("components" to graph.allComponents.map { it.id.displayName }, "edges" to edges)
            }
            report.get().asFile.apply {
                parentFile.mkdirs()
                writeText(JsonOutput.prettyPrint(JsonOutput.toJson(result)))
            }
        }
    }
}
