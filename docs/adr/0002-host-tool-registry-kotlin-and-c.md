# Host Tools register as data, with Kotlin and C front-ends over one registry

Host Tools must be registrable from Kotlin and from C/C++ code built with the NDK, because C++ game engines and existing C media or algorithm libraries are expected Host Apps. Only data crosses JNI, so the core registry takes data: a name, a description, a JSON Schema string, a handler, and an approval setting. The Kotlin front-end derives the schema at runtime from a `@Serializable` arguments class, and a pure C header exposes the same registry. Java gets no dedicated API; it calls the Kotlin one.

## Considered Options

- **Annotations with KSP code generation as the Kotlin API.** Rejected for the first version: it adds a build plugin, fixes the tool set at compile time, and cannot compute an approval message from the arguments. It can be added later as sugar over the registry.
- **A Kotlin DSL.** Rejected: parameter names are repeated as strings, and type mismatches surface only at runtime.
- **Hand-written schemas as the only API.** Kept as the registry itself, but not as the main Kotlin style, because the schema and the argument parsing drift apart.
- **A C++ header instead of C.** Rejected: C++ has no stable ABI across compilers; C++ code can include a C header.

## Consequences

- C tools complete asynchronously: the SDK passes a call handle, and the tool reports its result or failure through that handle from any thread, and polls it for cancellation.
- C tools can request host UI. The SDK hands over a `JNIEnv*` and the Activity on the main thread, under the same wait rule as a Screen Takeover: while the Host App is in the background, the Task pauses until the User taps the notification.
- A crash in native code takes down the Host App; the SDK cannot contain it.
- kotlinx.serialization exposes whether a field is optional but not its default value, so derived schemas carry no `default`.
- The AAR must ship native libraries and the C header (via Prefab) for each supported ABI.
- Bridges for cross-platform frameworks (Flutter, React Native, .NET MAUI) and Unity are not part of the first version; because the registry takes data, such a bridge can be built on it later.
