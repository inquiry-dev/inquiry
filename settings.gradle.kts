pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "Inquiry"
include(":inquiry-core", ":host-app")
include(":inquiry-bom", ":inquiry-gradle-plugin")
include(":inquiry-model-anthropic")
include(":inquiry-model-openai")
