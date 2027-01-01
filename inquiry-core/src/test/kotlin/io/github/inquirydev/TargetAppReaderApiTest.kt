package io.github.inquirydev

import org.junit.Assert.assertEquals
import org.junit.Test

class TargetAppReaderApiTest {
    @Test fun hostReaderRegistrationOnlyAcceptsAvailabilityAndReadCallbacks() {
        val registrations = Inquiry::class.java.methods
            .filter { !it.isSynthetic && it.name.startsWith("register") && it.name.contains("TargetAppReader") }
            .map { it.name to it.parameterTypes.map(Class<*>::getName) }

        assertEquals(
            listOf("registerTargetAppReader" to listOf(
                "java.lang.String", "java.lang.String", "android.content.ComponentName",
                "kotlin.jvm.functions.Function0", "kotlin.jvm.functions.Function1",
            )),
            registrations,
        )
    }
}
