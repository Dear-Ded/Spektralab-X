package com.dearded.spektralab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class UpdaterTest {

    @Test
    fun prefixAndSuffixStageEquivalenceAndOrdering() {
        assertEquals(0, compareVersions("alpha v0.3.03", "0.3.03-alpha"))
        assertEquals(0, compareVersions("0.3.03-alpha", "alpha v0.3.03"))
        assertEquals(0, compareVersions("beta v1.0.0", "v1.0.0-beta"))
        assertEquals(0, compareVersions("rc2 v1.2.0", "1.2.0-rc.2"))
        assertEquals(0, compareVersions("alpha 2 v0.3.03", "v0.3.03-alpha-2"))

        assertEquals(1, compareVersions("0.3.03-alpha.2", "alpha v0.3.03"))
        assertEquals(1, compareVersions("0.3.03-beta", "alpha v0.3.03"))
        assertEquals(1, compareVersions("0.3.03-rc1", "alpha v0.3.03"))
        assertEquals(1, compareVersions("0.3.03", "alpha v0.3.03"))
        assertEquals(1, compareVersions("0.3.04-alpha", "alpha v0.3.03"))

        assertEquals(-1, compareVersions("0.3.02-alpha", "alpha v0.3.03"))
        assertEquals(1, compareVersions("alpha v1.0.0", "0.9.9"))
        assertEquals(1, compareVersions("v0.2.00-alpha-8", "v0.2.00-alpha-2"))
    }

    @Test
    fun versionOrderingIsStrictlyTransitiveAndAntisymmetric() {
        val ordered = listOf(
            "0.2.00-alpha-1",
            "v0.2.00-alpha-8",
            "0.3.02-alpha",
            "alpha v0.3.03",
            "v0.3.03-alpha.2",
            "beta v0.3.03",
            "0.3.03-rc1",
            "rc2 v0.3.03",
            "0.3.03",
            "0.3.04-alpha",
            "0.9.9",
            "alpha v1.0.0",
            "beta v1.0.0",
            "v1.0.0",
        )
        for (i in ordered.indices) {
            assertEquals("self ${ordered[i]}", 0, compareVersions(ordered[i], ordered[i]))
            for (j in i + 1 until ordered.size) {
                assertEquals("${ordered[i]} < ${ordered[j]}", -1, compareVersions(ordered[i], ordered[j]))
                assertEquals("${ordered[j]} > ${ordered[i]}", 1, compareVersions(ordered[j], ordered[i]))
            }
        }
    }

    @Test
    fun safeApkNameAcceptsCleanFilenamesAndRejectsPathTraversal() {
        assertEquals(
            "Spektralab-X-0.3.03-alpha-arm64-v8a.apk",
            Updater.safeApkName("Spektralab-X-0.3.03-alpha-arm64-v8a.apk"),
        )
        assertEquals("app_release-1.0.0.apk", Updater.safeApkName("app_release-1.0.0.apk"))

        val hostile = listOf(
            "",
            ".apk",
            ".hidden.apk",
            "../evil.apk",
            "..\\evil.apk",
            "sub/Spektralab-X-arm64-v8a.apk",
            "sub\\Spektralab-X-arm64-v8a.apk",
            "Spektralab..arm64-v8a.apk",
            "Spektralab arm64.apk",
            "Spektralab;rm.apk",
            "Spektralab\u0000.apk",
            "SHA256SUMS",
            "payload.dex",
            "a".repeat(201) + ".apk",
        )
        for (raw in hostile) {
            assertNull("expected rejection for '$raw'", Updater.safeApkName(raw))
        }
    }

    @Test
    fun urlHostAllowlistEnforcesHttpsAndExactGitHubHosts() {
        val allowed = listOf(
            "https://api.github.com/repos/Dear-Ded/Spektralab-X/releases?per_page=10",
            "https://github.com/Dear-Ded/Spektralab-X/releases/download/v0.3.03/app-arm64-v8a.apk",
            "https://objects.githubusercontent.com/github-production-release-asset-2e65be/12345",
            "https://release-assets.githubusercontent.com/github-production-release-asset/67890",
            "https://github.com:443/Dear-Ded/Spektralab-X/releases",
        )
        for (url in allowed) {
            assertTrue("expected allow for $url", Updater.isAllowedUpdateUrl(url))
        }

        val blocked = listOf(
            "",
            "http://api.github.com/repos/Dear-Ded/Spektralab-X/releases",
            "http://github.com/Dear-Ded/Spektralab-X/releases/download/v1/app.apk",
            "file:///data/local/tmp/app.apk",
            "https://evil.example.com/app.apk",
            "https://github.com.evil.com/app.apk",
            "https://evil.github.com/app.apk",
            "https://api.github.com@evil.com/app.apk",
            "https://github.com:8443/Dear-Ded/Spektralab-X/releases",
        )
        for (url in blocked) {
            assertFalse("expected block for $url", Updater.isAllowedUpdateUrl(url))
        }
    }

    @Test
    fun boundedReaderAndSumsParserEnforceSizeAndHexInvariants() {
        assertEquals(2 * 1024 * 1024, Updater.MAX_JSON_BYTES)
        assertEquals(64 * 1024, Updater.MAX_SUMS_BYTES)

        val exact = "x".repeat(1024)
        assertEquals(exact, Updater.readBoundedUtf8(ByteArrayInputStream(exact.toByteArray()), 1024, "test"))
        assertThrows(IOException::class.java) {
            Updater.readBoundedUtf8(ByteArrayInputStream(ByteArray(1025) { 'x'.code.toByte() }), 1024, "test")
        }

        val validHash = "a1b2c3d4".repeat(8)
        val sums = """
            $validHash  *Spektralab-X-0.3.03-arm64-v8a.apk
            deadbeef  corrupt.apk
        """.trimIndent()
        assertEquals(validHash, Updater.parseSha256FromSums(sums, "Spektralab-X-0.3.03-arm64-v8a.apk"))
        assertNull(Updater.parseSha256FromSums(sums, "corrupt.apk"))
        assertNull(Updater.parseSha256FromSums(sums, "missing.apk"))
    }
}
