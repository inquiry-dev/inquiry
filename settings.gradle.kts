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
include(":host-app:native-pdf")
include(":inquiry-bom", ":inquiry-gradle-plugin")
include(":inquiry-model-anthropic")
include(":inquiry-model-openai")
// AGP uses the project name as the Prefab package name.
include(":inquiry")
project(":inquiry").projectDir = file("inquiry-native")
include(":inquiry-ui-operation")
include(":inquiry-ui-screenshot")
