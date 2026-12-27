package io.grimoire.app.data.crash

import org.junit.Assert.*
import org.junit.Test

class RepositoryAddressReportTest {
    @Test fun summaryCausesAndOlderReportsDropFullAddressesBeforeCopyOrSharing() {
        val url = "https://reader:secret@example.org/private/index.json?token=secret"
        val failure = IllegalArgumentException("request $url", IllegalStateException("payload $url"))
        failure.addSuppressed(IllegalArgumentException("HTTP://example.org/private/index.json"))
        val text = failure.stackTraceToString() + "\nLast action HTTPS%3A%2F%2Fexample.org%2Fprivate"
        val redacted = redactReportAddresses(text)
        assertFalse(redacted.contains("secret"))
        assertFalse(redacted.contains("private"))
        assertTrue(redacted.contains("IllegalStateException"))
        assertTrue(redacted.contains("RepositoryAddressReportTest.kt"))
        assertEquals(redacted, redactReportAddresses(redacted))
        val telemetry = buildAptabaseError(failure, "1", "16", "abc", true).toString()
        assertFalse(telemetry.contains("secret"))
        assertFalse(telemetry.contains("example.org"))
    }
}
