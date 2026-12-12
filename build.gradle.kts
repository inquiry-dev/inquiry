plugins {
    id("com.android.library") version "9.2.0" apply false
    id("com.android.application") version "9.2.0" apply false
}

providers.environmentVariable("INQUIRY_BUILD_DIR").orNull?.let { output ->
    allprojects {
        layout.buildDirectory.set(file(output).resolve(name))
    }
}
