plugins {
    id("org.jetbrains.kotlin.plugin.serialization") version "2.2.10" apply false
    id("com.android.library") version "9.2.0" apply false
    id("com.android.application") version "9.2.0" apply false
}

val inquiryVersion = providers.gradleProperty("inquiryVersion").getOrElse("0.1.0-local")
val inquiryRepository = providers.gradleProperty("inquiryMavenRepository")

subprojects {
    group = "io.github.inquiry-dev"
    version = inquiryVersion

    plugins.withId("maven-publish") {
        extensions.configure<PublishingExtension> {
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
