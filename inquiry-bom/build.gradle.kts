plugins {
    `java-platform`
    `maven-publish`
}

dependencies {
    constraints {
        api("io.github.inquiry-dev:inquiry-core:$version")
        api("io.github.inquiry-dev:inquiry-native:$version")
        api("io.github.inquiry-dev:inquiry-model-openai:$version")
        api("io.github.inquiry-dev:inquiry-model-anthropic:$version")
        api("io.github.inquiry-dev:inquiry-ui-operation:$version")
        api("io.github.inquiry-dev:inquiry-ui-screenshot:$version")
    }
}

publishing.publications.register<MavenPublication>("bom") {
    from(components["javaPlatform"])
}
