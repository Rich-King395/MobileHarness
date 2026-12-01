package org.mobileharness.app.measurement

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Date

class VisualLoopbackContractsTest {
    @Test fun ephemeralCertificateIsSelfSignedForLoopbackOnly() {
        val identity = VisualLoopbackCertificate.create()
        val certificate = identity.certificate
        certificate.verify(certificate.publicKey)
        certificate.checkValidity(Date(1_800_000_000_000L))
        assertEquals("1.2.840.113549.1.1.11", certificate.sigAlgOID)
        val names = certificate.subjectAlternativeNames.map { it[0] to it[1] }.toSet()
        assertEquals(setOf(7 to "127.0.0.1", 2 to "localhost"), names)
        assertEquals(listOf("1.3.6.1.5.5.7.3.1"), certificate.extendedKeyUsage)
        assertEquals(-1, certificate.basicConstraints)
    }

    @Test fun independentServerIdentitiesAreNotACompiledSharedPrivateKey() {
        val first = VisualLoopbackCertificate.create()
        val second = VisualLoopbackCertificate.create()
        assertFalse(first.certificate.publicKey.encoded.contentEquals(second.certificate.publicKey.encoded))
    }

    @Test fun acceptsExplicitBoundedSyntheticLengthAndRates() {
        for (rate in listOf(1, 5, 20)) {
            val parsed = VisualLoopbackHttp.readHeaders(headers(rate = rate.toString()), "fixed-test-capability")
            assertEquals(128, parsed.bodyBytes); assertEquals(rate, parsed.rateMbps)
            assertEquals(VisualLoopbackSourceKind.SYNTHETIC_ONLY, parsed.sourceKind)
        }
    }

    @Test fun realAppInputRequiresItsOwnExplicitLocalOnlyMarker() {
        for (rate in listOf(1, 5, 20)) {
            val raw = request(rate = rate.toString(), synthetic = null, realApp = "1")
            val parsed = VisualLoopbackHttp.readHeaders(ByteArrayInputStream(raw.toByteArray(Charsets.US_ASCII)), "fixed-test-capability")
            assertEquals(128, parsed.bodyBytes); assertEquals(rate, parsed.rateMbps)
            assertEquals(VisualLoopbackSourceKind.REAL_APP_LOCAL_ONLY, parsed.sourceKind)
        }
    }

    @Test fun configuredRealGeometryIsBoundedAndLegacyHeadersStayUnconfigured() {
        val legacy = VisualLoopbackHttp.readHeaders(headers("20"), "fixed-test-capability")
        assertNull(legacy.width); assertNull(legacy.height)
        for ((width, height) in listOf(1440 to 3200, 720 to 1600, 4096 to 2048)) {
            val raw = request(synthetic = null, realApp = "1", extra = "X-Visual-Width: $width\r\nX-Visual-Height: $height\r\n")
            val configured = VisualLoopbackHttp.readHeaders(ByteArrayInputStream(raw.toByteArray(Charsets.US_ASCII)), "fixed-test-capability")
            assertEquals(width, configured.width); assertEquals(height, configured.height)
            assertEquals(VisualLoopbackSourceKind.REAL_APP_LOCAL_ONLY, configured.sourceKind)
        }
    }

    @Test fun geometryRejectsPartialSyntheticOversizedDuplicateAndNoncanonicalValues() {
        assertRejected(request(extra = "X-Visual-Width: 1440\r\nX-Visual-Height: 3200\r\n"))
        for (extra in listOf(
            "X-Visual-Width: 1440\r\n", "X-Visual-Height: 3200\r\n",
            "X-Visual-Width: 1440\r\nX-Visual-Height: 3200\r\nX-Visual-Width: 1440\r\n",
            "X-Visual-Width: 4096\r\nX-Visual-Height: 4096\r\n",
            "X-Visual-Width: 4097\r\nX-Visual-Height: 1\r\n",
            "X-Visual-Width: 01440\r\nX-Visual-Height: 3200\r\n",
            "X-Visual-Width: 0\r\nX-Visual-Height: 3200\r\n",
            "X-Visual-Width: +1440\r\nX-Visual-Height: 3200\r\n",
            "X-Visual-Width: true\r\nX-Visual-Height: 3200\r\n",
        )) assertRejected(request(synthetic = null, realApp = "1", extra = extra))
    }

    @Test fun decodedGeometryMustEqualDeclaredDimensionsAndStillRespectsMemoryBound() {
        assertTrue(VisualLoopbackHttp.acceptsDimensions(1080, 2280))
        assertFalse(VisualLoopbackHttp.acceptsDimensions(1440, 3200))
        assertTrue(VisualLoopbackHttp.acceptsDimensions(1440, 3200, 1440, 3200))
        assertFalse(VisualLoopbackHttp.acceptsDimensions(1440, 3199, 1440, 3200))
        assertFalse(VisualLoopbackHttp.acceptsDimensions(3200, 1440, 1440, 3200))
        assertFalse(VisualLoopbackHttp.acceptsDimensions(4096, 4096, 4096, 4096))
        assertFalse(VisualLoopbackHttp.acceptsDimensions(-1, 3200, -1, 3200))
    }

    @Test fun ambiguousMissingOrUnknownSourceMarkersFailClosed() {
        for (raw in listOf(
            request(realApp = "1"),
            request(realApp = "0"),
            request(synthetic = null, realApp = null),
            request(synthetic = null, realApp = "0"),
            request(synthetic = null, realApp = "REAL_APP_LOCAL_ONLY"),
            request(synthetic = null, realApp = "1", extra = "X-Visual-Synthetic-Only: 0\r\n"),
            request(synthetic = null, realApp = "1", extra = "X-Visual-Real-App-Local-Only: 1\r\n"),
            request(synthetic = null, realApp = "1", extra = "X-Visual-Source-Kind: REAL_APP_LOCAL_ONLY\r\n"),
            request(synthetic = null, realApp = "1", extra = "X-Visual-Allow-Remote: 1\r\n"),
            request(synthetic = null, realApp = "1", capability = "wrong"),
        )) assertRejected(raw)
    }

    @Test fun rejectsDuplicateLengthsAndChunkedAndUnknownRates() {
        for (raw in listOf(
            request(extra = "Content-Length: 128\r\n"),
            request(extra = "Transfer-Encoding: chunked\r\n"),
            request(rate = "2"), request(length = "33554433"), request(length = "-1"), request(length = "0"),
            request(path = "/elsewhere"), request(capability = "wrong"), request(synthetic = "0"),
        )) assertRejected(raw)
    }

    @Test fun rejectsTruncatedOrOversizedHeadersBeforeAllocatingBody() {
        assertRejected("POST /chat/completions HTTP/1.1\r\n")
        assertRejected("POST /chat/completions HTTP/1.1\r\nX-Fill: " + "a".repeat(17_000) + "\r\n\r\n")
    }

    @Test fun truncatedBodyNeverBecomesSuccessfulSyntheticWork() {
        try {
            VisualLoopbackHttp.readBody(ByteArrayInputStream(byteArrayOf()), ByteArray(8), 20) { false }
            fail("Truncated input must fail")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun bodyReadMetricIsReturnedOnlyAfterEveryBodyByteWasConsumed() {
        val expected = byteArrayOf(3, 1, 4, 1, 5, 9)
        val actual = ByteArray(expected.size)
        val elapsedNs = VisualLoopbackHttp.readBody(ByteArrayInputStream(expected), actual, 20) { false }
        assertArrayEquals(expected, actual)
        assertTrue(elapsedNs > 0)
    }

    @Test fun stopWinsBeforeAnotherRead() {
        try {
            VisualLoopbackHttp.readBody(object : ByteArrayInputStream(byteArrayOf(1)) {
                override fun read(b: ByteArray, off: Int, len: Int): Int = throw AssertionError("No read after stop")
            }, ByteArray(1), 1) { true }
            fail("Stopped input must fail")
        } catch (_: InterruptedException) { }
    }

    private fun assertRejected(raw: String) {
        try { VisualLoopbackHttp.readHeaders(ByteArrayInputStream(raw.toByteArray(Charsets.US_ASCII)), "fixed-test-capability"); fail("Headers must be rejected") }
        catch (_: IllegalArgumentException) { }
    }
    private fun headers(rate: String) = ByteArrayInputStream(request(rate = rate).toByteArray(Charsets.US_ASCII))
    private fun request(rate: String = "1", length: String = "128", path: String = "/chat/completions",
        extra: String = "", capability: String = "fixed-test-capability", synthetic: String? = "1", realApp: String? = null) =
        "POST $path HTTP/1.1\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: $length\r\n" +
            "X-Visual-Rate: $rate\r\n" +
            (synthetic?.let { "X-Visual-Synthetic-Only: $it\r\n" } ?: "") +
            (realApp?.let { "X-Visual-Real-App-Local-Only: $it\r\n" } ?: "") +
            "X-Visual-Capability: $capability\r\n$extra\r\n"
}
