package app.ezcall.android

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

enum class UpdateRole(val assetPrefix: String) {
    SENDER("ezcall-sender"), RECEIVER("ezcall-receiver")
}

class ReleaseUpdate(val version: String, val url: URI, val size: Long, val sha256: ByteArray)

enum class UpdateMessage {
    TITLE, CHECKING, CURRENT, AVAILABLE, DOWNLOAD, DOWNLOADING, UNAVAILABLE, NETWORK,
    INVALID, SIGNATURE, INCOMPATIBLE, PERMISSION, SETTINGS, INSTALL, READY, INSTALL_FAILED
}

object UpdateReleases {
    private const val REPO = "ehsatn/EZcall"
    private const val MAX_APK = 128L * 1024 * 1024
    private const val MAX_METADATA = 1024 * 1024
    private val versionPattern = Regex("""(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)""")
    private val digestPattern = Regex("sha256:([a-fA-F0-9]{64})")
    private val tagPattern = Regex("[A-Za-z0-9._-]{1,100}")
    private val releaseHosts = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")

    private class Candidate(val version: String, val tag: String, val asset: JSONObject)

    // shortcut: the ten latest releases cover both roles today, paginate if they are released farther apart.
    fun latest(role: UpdateRole, current: String): ReleaseUpdate? =
        request(URI("https://api.github.com/repos/$REPO/releases?per_page=10"), setOf("api.github.com")) { input ->
            val data = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            val start = System.nanoTime()
            while (true) {
                if (Thread.currentThread().isInterrupted || System.nanoTime() - start > 20_000_000_000) throw IOException()
                val count = input.read(buffer)
                if (count < 0) break
                if (data.size() + count > MAX_METADATA) throw IOException()
                data.write(buffer, 0, count)
            }
            try {
                select(JSONArray(data.toString("UTF-8")), role, current)
            } catch (_: JSONException) {
                throw UpdateProblem(UpdateMessage.UNAVAILABLE)
            }
        }

    fun select(releases: JSONArray, role: UpdateRole, current: String): ReleaseUpdate? {
        val installed = versionParts(current) ?: throw UpdateProblem(UpdateMessage.UNAVAILABLE)
        var foundRole = false
        val assetPattern = Regex("${role.assetPrefix}-(.+)-release\\.apk")
        var best: Candidate? = null
        var bestVersion = installed
        for (index in 0 until releases.length()) {
            val release = releases.getJSONObject(index)
            val tag = release.optString("tag_name")
            if (!tagPattern.matches(tag) || tag == "." || tag == ".." ||
                release.optBoolean("draft", true) || release.optBoolean("prerelease", true)) continue
            val assets = release.getJSONArray("assets")
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                val name = asset.optString("name")
                val version = assetPattern.matchEntire(name)?.groupValues?.get(1) ?: continue
                val parts = versionParts(version) ?: continue
                foundRole = true
                if (compare(parts, bestVersion) <= 0) continue
                best = Candidate(version, tag, asset)
                bestVersion = parts
            }
        }
        if (!foundRole) throw UpdateProblem(UpdateMessage.UNAVAILABLE)
        val candidate = best ?: return null
        val asset = candidate.asset
        val expected = "https://github.com/$REPO/releases/download/${candidate.tag}/${asset.getString("name")}"
        val size = asset.optLong("size")
        val digest = digestPattern.matchEntire(asset.optString("digest"))?.groupValues?.get(1)
        if (asset.optString("browser_download_url") != expected || asset.optString("state") != "uploaded" ||
            size !in 1..MAX_APK || digest == null) throw UpdateProblem(UpdateMessage.UNAVAILABLE)
        return ReleaseUpdate(candidate.version, URI(expected), size, digest.hexToByteArray())
    }

    fun download(release: ReleaseUpdate, output: OutputStream) =
        request(release.url, releaseHosts) { verifyDownload(it, output, release) }

    fun verifyDownload(input: InputStream, output: OutputStream, release: ReleaseUpdate) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        val start = System.nanoTime()
        while (true) {
            if (Thread.currentThread().isInterrupted || System.nanoTime() - start > 120_000_000_000) throw IOException()
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > release.size) throw UpdateProblem(UpdateMessage.INVALID)
            digest.update(buffer, 0, count)
            output.write(buffer, 0, count)
        }
        if (total != release.size || !MessageDigest.isEqual(digest.digest(), release.sha256)) {
            throw UpdateProblem(UpdateMessage.INVALID)
        }
    }

    private fun versionParts(version: String): List<Int>? {
        val parts = versionPattern.matchEntire(version)?.groupValues?.drop(1) ?: return null
        return parts.map { it.toIntOrNull() ?: return null }
    }

    private fun compare(left: List<Int>, right: List<Int>): Int {
        for (index in left.indices) if (left[index] != right[index]) return left[index].compareTo(right[index])
        return 0
    }

    private fun <T> request(source: URI, hosts: Set<String>, read: (InputStream) -> T): T {
        var url = source
        repeat(5) {
            if (!allows(url, hosts)) throw IOException()
            val connection = url.toURL().openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 12_000
                connection.readTimeout = 20_000
                connection.setRequestProperty("User-Agent", "EZcall Android")
                if (url.host == "api.github.com") {
                    connection.setRequestProperty("Accept", "application/vnd.github+json")
                    connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                }
                when (connection.responseCode) {
                    200 -> return connection.inputStream.use(read)
                    301, 302, 303, 307, 308 ->
                        url = url.resolve(connection.getHeaderField("Location") ?: throw IOException())
                    else -> throw IOException()
                }
            } finally {
                connection.disconnect()
            }
        }
        throw IOException()
    }

    private fun allows(url: URI, hosts: Set<String>) = url.scheme == "https" && url.host in hosts &&
        url.userInfo == null && (url.port == -1 || url.port == 443)
}

class UpdateProblem(val reason: UpdateMessage) : IOException()

fun updateIsCompatible(minSdk: Int, deviceSdk: Int, apkAbis: Set<String>, deviceAbis: Set<String>): Boolean =
    minSdk in 1..deviceSdk && (apkAbis.isEmpty() || apkAbis.any { it in deviceAbis })
