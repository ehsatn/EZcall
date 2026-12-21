package app.ezcall.android

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import org.json.JSONArray
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseUpdateTest {
    private val content = "synthetic apk".toByteArray()
    private val hash = MessageDigest.getInstance("SHA-256").digest(content).toHexString()

    @Test fun comparesNumericVersionsPerRoleAcrossDatedReleases() {
        val metadata = JSONArray("""
            [
              ${release("android-2026-12-01-2", asset("sender", "0.1.9", "android-2026-12-01-2").replace(hash, "unknown"))},
              ${release("android-2026-12-01", asset("sender", "0.1.10", "android-2026-12-01") + "," +
                    asset("receiver", "0.1.3", "android-2026-12-01"))},
              ${release("android-future", asset("sender", "9.0.0", "android-future"), prerelease = true)}
            ]
        """.trimIndent())
        assertEquals("0.1.10", UpdateReleases.select(metadata, UpdateRole.SENDER, "0.1.8")?.version)
        assertEquals("0.1.3", UpdateReleases.select(metadata, UpdateRole.RECEIVER, "0.1.2")?.version)
        assertNull(UpdateReleases.select(metadata, UpdateRole.SENDER, "0.1.10"))
        assertNull(UpdateReleases.select(metadata, UpdateRole.RECEIVER, "0.1.4"))
    }

    @Test fun refusesUnverifiableOrForeignAssets() {
        val asset = asset("sender", "0.1.9", "android-test")
        for (invalid in listOf(asset.replace(hash, "unknown"), asset.replace("github.com", "example.org"))) {
            val metadata = JSONArray("""[${release("android-test", invalid)}]""")
            val problem = assertThrows(UpdateProblem::class.java) {
                UpdateReleases.select(metadata, UpdateRole.SENDER, "0.1.8")
            }
            assertEquals(UpdateMessage.UNAVAILABLE, problem.reason)
        }
    }

    @Test fun acceptsOnlyTheExpectedDigestAndSize() {
        val metadata = JSONArray("""[${release("android-test", asset("sender", "1.0.0", "android-test"))}]""")
        val update = requireNotNull(UpdateReleases.select(metadata, UpdateRole.SENDER, "0.1.8"))
        val output = ByteArrayOutputStream()
        UpdateReleases.verifyDownload(content.inputStream(), output, update)
        assertArrayEquals(content, output.toByteArray())
        for (invalid in listOf(content.dropLast(1).toByteArray(), content + 1,
            content.copyOf().apply { this[0] = 0 })) {
            val problem = assertThrows(UpdateProblem::class.java) {
                UpdateReleases.verifyDownload(invalid.inputStream(), ByteArrayOutputStream(), update)
            }
            assertEquals(UpdateMessage.INVALID, problem.reason)
        }
    }

    @Test fun requiresSupportedAndroidVersionAndAnyPackagedAbi() {
        assertTrue(updateIsCompatible(30, 30, emptySet(), setOf("x86_64")))
        assertTrue(updateIsCompatible(31, 31, setOf("x86_64", "arm64-v8a"), setOf("x86_64")))
        assertFalse(updateIsCompatible(31, 30, emptySet(), setOf("x86_64")))
        assertFalse(updateIsCompatible(30, 36, setOf("arm64-v8a"), setOf("x86_64")))
    }

    private fun release(tag: String, assets: String, prerelease: Boolean = false) =
        """{"tag_name":"$tag","draft":false,"prerelease":$prerelease,"assets":[$assets]}"""

    private fun asset(role: String, version: String, tag: String): String {
        val name = "ezcall-$role-$version-release.apk"
        return """{"name":"$name","state":"uploaded","size":${content.size},"digest":"sha256:$hash",
            "browser_download_url":"https://github.com/ehsatn/EZcall/releases/download/$tag/$name"}"""
    }
}
