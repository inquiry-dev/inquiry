plugins {
    id("org.jetbrains.kotlin.plugin.serialization") version "2.2.10" apply false
    id("com.android.library") version "9.2.0" apply false
    id("com.android.application") version "9.2.0" apply false
}

val inquiryVersion = providers.gradleProperty("inquiryVersion").getOrElse("0.1.0-local")
val inquiryRepository = providers.gradleProperty("inquiryMavenRepository")

val projectUrl = "https://github.com/inquiry-dev/inquiry"
val descriptions = mapOf(
    "inquiry-core" to "On-device agent runtime for Android host apps",
    "inquiry-model-openai" to "OpenAI model client for Inquiry",
    "inquiry-model-anthropic" to "Anthropic model client for Inquiry",
    "inquiry" to "C and C++ bindings for Inquiry on Android",
    "inquiry-ui-operation" to "Android accessibility operations for Inquiry",
    "inquiry-ui-screenshot" to "Android screenshot and OCR support for Inquiry",
    "inquiry-bom" to "Dependency constraints for the Inquiry SDK",
    "inquiry-gradle-plugin" to "Android variant checks for the Inquiry SDK",
)

subprojects {
    group = "io.github.inquiry-dev"
    version = inquiryVersion

    plugins.withId("maven-publish") {
        val moduleName = project.name
        val moduleDescription = descriptions.getValue(moduleName)
        val sources = tasks.register<Jar>("publicationSources") {
            archiveClassifier.set("sources")
            from("src/main")
            from(rootProject.file("LICENSE"))
        }
        // Ship the SDK guides, including the native API and Android integration instructions.
        val guides = tasks.register<Jar>("publicationGuides") {
            archiveClassifier.set("javadoc")
            from(rootProject.file("docs")) { include("*.md"); exclude("release-acceptance.md") }
            from(rootProject.file("LICENSE"))
        }
        extensions.configure<PublishingExtension> {
            publications.withType<MavenPublication>().configureEach {
                val marker = name.endsWith("PluginMarkerMaven")
                if (!marker && moduleName != "inquiry-bom") {
                    artifact(sources)
                    artifact(guides)
                }
                pom {
                    name.set(if (marker) "Inquiry Gradle plugin marker" else project.projectDir.name)
                    description.set(moduleDescription)
                    url.set(projectUrl)
                    licenses {
                        license {
                            name.set("Apache License, Version 2.0")
                            url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                        }
                    }
                    developers {
                        developer {
                            name.set("Inquiry project")
                            url.set(projectUrl)
                        }
                    }
                    scm {
                        connection.set("scm:git:$projectUrl.git")
                        developerConnection.set("scm:git:ssh://git@github.com/inquiry-dev/inquiry.git")
                        url.set(projectUrl)
                    }
                }
            }
            repositories {
                maven {
                    name = "InquiryLocal"
                    url = rootProject.layout.dir(inquiryRepository.map(rootProject::file))
                        .orElse(rootProject.layout.buildDirectory.dir("repository")).get().asFile.toURI()
                }
            }
        }
    }
}

providers.environmentVariable("INQUIRY_BUILD_DIR").orNull?.let { output ->
    allprojects {
        layout.buildDirectory.set(file(output).resolve(name))
    }
}
