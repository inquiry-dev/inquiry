package io.github.inquirydev

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Callers compiled before the sensitive handoff fields were added link against
 * these JVM signatures. Kotlin source cannot name them, so the test uses reflection.
 */
class HostUiRequestCompatibilityTest {
    private val type = HostUiRequest::class.java
    private val string = String::class.java
    private val kind = HostUiKind::class.java
    private val int = Int::class.javaPrimitiveType!!

    @Test fun earlierConstructorsStillLink() {
        val explicit = type.getConstructor(string, string, kind)
            .newInstance("id", "call", HostUiKind.FileSelection)
        assertEquals(HostUiRequest("id", "call", HostUiKind.FileSelection), explicit)

        val marker = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker")
        val defaulted = type.getDeclaredConstructor(string, string, kind, int, marker)
            .newInstance("id", "call", null, 4, null)
        assertEquals(HostUiRequest("id", "call"), defaulted)
    }

    @Test fun earlierCopyStillLinksAndKeepsTheLaterFields() {
        val request = HostUiRequest("id", "call", HostUiKind.SensitiveScreen, "password", "target.app")

        val explicit = type.getMethod("copy", string, string, kind)
            .invoke(request, "next", "call", HostUiKind.AppSelection)
        assertEquals(request.copy(id = "next", kind = HostUiKind.AppSelection), explicit)

        val defaulted = type.getDeclaredMethod("copy\$default", type, string, string, kind, int, Any::class.java)
            .invoke(null, request, "next", null, null, 6, null)
        assertEquals(request.copy(id = "next"), defaulted)
    }
}
