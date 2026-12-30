package app.ezcall.android

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.util.zip.ZipFile
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DigitModelStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val source = listOf("../models", "models", "android/models")
        .map { File(it, "${DigitModelStore.NAME}.zip") }.first { it.isFile }

    @Test fun cancelResumeVerifyReuseOfflineAndRemove() {
        val root = folder.newFolder()
        val store = DigitModelStore(root)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = mutableListOf<String?>()
        server.createContext("/model") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            requests.add(range)
            val offset = range?.removePrefix("bytes=")?.removeSuffix("-")?.toLong() ?: 0L
            if (range != null) exchange.responseHeaders.add("Content-Range", "bytes $offset-${source.length()-1}/${source.length()}")
            exchange.sendResponseHeaders(if (range == null) 200 else 206, source.length() - offset)
            runCatching {
                exchange.responseBody.use { out ->
                    source.inputStream().use { input -> input.channel.position(offset); input.copyTo(out) }
                }
            }
            exchange.close()
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}/model"
        try {
            var stop = false
            assertThrows(IOException::class.java) { store.install({ stop = it >= 5 }, { stop }, listOf(url, url)) }
            assertFalse(store.ready())
            assertTrue(store.hasFiles())
            val downloaded = File(root, "${DigitModelStore.NAME}.part").length()
            assertTrue(downloaded in 1 until source.length())
            store.install({}, { false }, listOf(url, url))
            assertEquals(listOf(null, "bytes=$downloaded-"), requests)
        } finally {
            server.stop(0)
        }
        assertTrue(store.ready())
        assertEquals(listOf(DigitModelStore.NAME), root.list()?.toList())
        ZipFile(source).use { zip ->
            for (file in zip.entries().asSequence().filterNot { it.isDirectory }) {
                val extracted = File(store.directory, file.name.substringAfter('/'))
                assertEquals(file.size, extracted.length())
                val crc = java.util.zip.CRC32()
                extracted.inputStream().use { input ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        crc.update(buffer, 0, count)
                    }
                }
                assertEquals(file.crc, crc.value)
            }
        }
        // A new process, no server, the same directory as the bundled-model installer.
        DigitModelStore(root).install({ fail("Unexpected download") }, { false }, listOf(url))
        store.clear()
        assertFalse(store.hasFiles())
    }

    @Test fun mirrorRecoversFromBlockedHostInterruptedTransfersAndWrongBytes() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val ranges = java.util.concurrent.CopyOnWriteArrayList<String>()
        val prefix = 131072
        server.createContext("/blocked") { it.sendResponseHeaders(403, -1); it.close() }
        server.createContext("/cut") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { out ->
                if (exchange.requestURI.query == "bad") out.write(ByteArray(prefix))
                else source.inputStream().use { out.write(it.readNBytes(prefix)) }
            }
        }
        server.createContext("/mirror") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            ranges.add(range ?: "full")
            val start = range?.removePrefix("bytes=")?.removeSuffix("-")?.toLong() ?: 0L
            if (range != null) exchange.responseHeaders.add("Content-Range", "bytes $start-${source.length()-1}/${source.length()}")
            exchange.sendResponseHeaders(if (range == null) 200 else 206, source.length() - start)
            exchange.responseBody.use { out ->
                source.inputStream().use { input -> input.channel.position(start); input.copyTo(out) }
            }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            for ((path, expected) in listOf(
                "blocked" to listOf("full"),
                "cut" to listOf("bytes=$prefix-"),
                "cut?bad" to listOf("bytes=$prefix-", "full")
            )) {
                ranges.clear()
                val store = DigitModelStore(folder.newFolder())
                store.install({}, { false }, listOf("$base/$path", "$base/mirror"))
                assertTrue(store.ready())
                assertEquals(expected, ranges)
                store.clear()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun rejectsCorruptDownloadBeforeExtraction() {
        val root = folder.newFolder()
        val store = DigitModelStore(root)
        val part = File(root, "${DigitModelStore.NAME}.part")
        java.io.RandomAccessFile(part, "rw").use { it.setLength(DigitModelStore.SIZE) }
        assertThrows(IOException::class.java) { store.install({}, { false }, listOf("http://127.0.0.1:1/")) }
        assertFalse(store.hasFiles())
        assertFalse(store.directory.exists())
    }
}
