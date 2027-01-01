pluginManagement {
    val inquiryVersion = providers.gradleProperty("inquiryVersion").getOrElse("0.1.0-local")
    if (providers.gradleProperty("useInquiryPluginModule").orNull == "true") {
        resolutionStrategy {
            eachPlugin {
                if (requested.id.id == "io.github.inquirydev.gradle") {
                    useModule("io.github.inquiry-dev:inquiry-gradle-plugin:${requested.version ?: inquiryVersion}")
                }
            }
        }
    }
    repositories {
        exclusiveContent {
            forRepository {
                maven { url = uri(providers.gradleProperty("inquiryMavenRepository").get()) }
            }
            filter {
                includeGroup("io.github.inquirydev.gradle")
                includeGroup("io.github.inquiry-dev")
            }
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    plugins {
        id("io.github.inquirydev.gradle") version inquiryVersion
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        exclusiveContent {
            forRepository {
                maven { url = uri(providers.gradleProperty("inquiryMavenRepository").get()) }
            }
            filter {
                includeGroup("io.github.inquiry-dev")
                includeGroup("io.github.inquiry-consumer-fixtures")
            }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "inquiry-maven-consumer"
