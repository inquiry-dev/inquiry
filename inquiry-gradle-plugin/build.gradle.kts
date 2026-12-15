plugins {
    `java-gradle-plugin`
    `maven-publish`
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
}

dependencies {
    compileOnly("com.android.tools.build:gradle-api:9.2.0")
}

gradlePlugin {
    plugins {
        create("inquiry") {
            id = "io.github.inquirydev.gradle"
            implementationClass = "io.github.inquirydev.gradle.InquiryPlugin"
        }
    }
}

tasks.processResources {
    val inquiryVersion = project.version.toString()
    inputs.property("inquiryVersion", inquiryVersion)
    filesMatching("io/github/inquirydev/gradle/version.properties") {
        expand("inquiryVersion" to inquiryVersion)
    }
}
