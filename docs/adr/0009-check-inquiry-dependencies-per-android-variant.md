# Check Inquiry dependencies for each Android build variant

One Host App can ship a Google Play build and an enterprise build with UI Operation. A transitive dependency can bring the accessibility service into the wrong build, and a Gradle platform can recommend matching versions without guaranteeing what Gradle resolves. The supported integration therefore requires a build plugin that checks each variant's resolved dependencies.

## Consequences

- The plugin applies the [Play distribution boundary](0001-ui-operation-outside-play.md) by default. A variant containing UI Operation or screenshots must explicitly declare distribution outside Play. The UI Operation manifest also requires that declaration. These checks cannot determine where a Developer ultimately uploads a build.
- Developers can use the BOM or declare versions directly. The plugin rejects mixed Inquiry versions and reports the conflicting components. It also checks Android and native architecture compatibility.
- Kotlin-only Host Apps can omit the native bridge. The native AAR owns the [Prefab package](0002-host-tool-registry-kotlin-and-c.md). Only the optional [screenshot module](0008-bundle-on-device-ocr-with-optional-screenshots.md) brings in OCR.
- This adds a build step for Developers and obliges us to test plugin resolution alongside the libraries for both online and offline distribution.
