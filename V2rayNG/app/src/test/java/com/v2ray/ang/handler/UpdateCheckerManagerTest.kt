package com.v2ray.ang.handler

import com.v2ray.ang.dto.CheckUpdateResult
import com.v2ray.ang.dto.GitHubRelease
import com.v2ray.ang.util.JsonUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class UpdateCheckerManagerTest {
    @TempDir lateinit var temporaryFolder: File
    private val digest = "sha256:" + "a".repeat(64)

    @Test
    fun stableCheckUsesLatestReleaseEvenAfterManyPrereleases() {
        assertEquals(
            "https://api.github.com/repos/Tozward/v2rayNG-n/releases/latest",
            UpdateCheckerManager.releaseUrl(false)
        )
        assertEquals(
            "https://api.github.com/repos/Tozward/v2rayNG-n/releases?per_page=20",
            UpdateCheckerManager.releaseUrl(true)
        )
        val stable = """{"tag_name":"v2.3.11.2","body":"","assets":[],"prerelease":false}"""
        assertEquals("v2.3.11.2", UpdateCheckerManager.parseReleases(stable, false).single().tagName)
        val previews = """[{"tag_name":"v2.3.12-testpre.1","body":"","assets":[],"prerelease":true}]"""
        assertEquals("v2.3.12-testpre.1", UpdateCheckerManager.parseReleases(previews, true).single().tagName)
    }

    @Test
    fun latestStableWinsWhenTheReleaseListContainsOnlyItsRc() = runBlocking {
        val stable = release("v2.4.3.2", prerelease = false, assets = listOf(asset("2.4.3.2", "arm64-v8a", 42)))
        val rc = release("v2.4.3.2-rc.1")
        val candidates = UpdateCheckerManager.loadReleaseCandidates(includePreRelease = true) { url ->
            when (url) {
                UpdateCheckerManager.releaseUrl(false) -> JsonUtil.toJson(stable)
                UpdateCheckerManager.releaseUrl(true) -> JsonUtil.toJson(listOf(rc))
                else -> error("Unexpected release URL")
            }
        }

        for (current in listOf("2.3.4.1", "2.4.3.2-rc.1")) {
            val result = UpdateCheckerManager.selectUpdate(candidates, current, true, listOf("arm64-v8a"), false)
            assertEquals("2.4.3.2", result.latestVersion)
            assertFalse(result.isPreRelease)
            assertEquals("https://api.github.com/repos/Tozward/v2rayNG-n/releases/assets/42", result.downloadUrl)
        }
    }

    @Test
    fun enabledChannelStillOffersAPreviewNewerThanLatestStable() = runBlocking {
        val stable = release("v2.4.3.2", prerelease = false)
        val rc = release("v2.4.3.3-rc.1")
        val candidates = UpdateCheckerManager.loadReleaseCandidates(includePreRelease = true) { url ->
            if (url == UpdateCheckerManager.releaseUrl(false)) JsonUtil.toJson(stable)
            else JsonUtil.toJson(listOf(rc, stable))
        }
        assertEquals(listOf(stable, rc), candidates)
        val result = UpdateCheckerManager.selectUpdate(candidates, "2.4.3.2", true, listOf("arm64-v8a"), false)
        assertEquals("2.4.3.3-rc.1", result.latestVersion)
        assertTrue(result.isPreRelease)
    }

    @Test
    fun supersededRcIsNotOfferedWhenItsStableApkIsUnavailable() = runBlocking {
        val candidates = UpdateCheckerManager.loadReleaseCandidates(includePreRelease = true) { url ->
            if (url == UpdateCheckerManager.releaseUrl(false)) {
                JsonUtil.toJson(release("v2.4.3.2", prerelease = false, assets = emptyList()))
            } else {
                JsonUtil.toJson(listOf(release("v2.4.3.2-rc.1")))
            }
        }
        val result = UpdateCheckerManager.selectUpdate(candidates, "2.3.4.1", true, listOf("arm64-v8a"), false)
        assertFalse(result.hasUpdate)
    }

    @Test
    fun disabledChannelOnlyLoadsTheLatestEndpoint() = runBlocking {
        val stable = release("v2.4.3.2", prerelease = false)
        val candidates = UpdateCheckerManager.loadReleaseCandidates(includePreRelease = false) { url ->
            assertEquals(UpdateCheckerManager.releaseUrl(false), url)
            JsonUtil.toJson(stable)
        }
        assertEquals(listOf(stable), candidates)
    }

    @Test
    fun testpreVersionsCompareNumericallyAndSkipOlderReleases() {
        val releases = listOf(
            release("v2.3.9-testpre.9"),
            release("v2.3.9-testpre.11"),
            release("v2.3.9-testpre.10")
        )
        val result = UpdateCheckerManager.selectUpdate(
            releases, "2.3.9-testpre.10", true, listOf("arm64-v8a"), false
        )
        assertTrue(result.hasUpdate)
        assertEquals("2.3.9-testpre.11", result.latestVersion)
        assertEquals("https://api.github.com/repos/Tozward/v2rayNG-n/releases/assets/11", result.downloadUrl)
        assertFalse(UpdateCheckerManager.selectUpdate(
            releases, "2.3.9-testpre.11", true, listOf("arm64-v8a"), false
        ).hasUpdate)
    }

    @Test
    fun fourPartVersionsRemainComparableWithEarlierReleaseNames() {
        val releases = listOf(release("v2.3.9.1", prerelease = false))
        assertEquals("2.3.9.1", UpdateCheckerManager.selectUpdate(
            releases, "2.3.9", false, listOf("arm64-v8a"), false
        ).latestVersion)
        assertFalse(UpdateCheckerManager.selectUpdate(
            releases, "2.3.9.2", false, listOf("arm64-v8a"), false
        ).hasUpdate)
    }

    @Test
    fun stableAndPrereleaseChannelSelectionIsCorrect() {
        val releases = listOf(
            release("v2.4.0-testpre.1"),
            release("v2.3.9", prerelease = false),
            release("v2.3.8", prerelease = false)
        )
        assertEquals("2.3.9", UpdateCheckerManager.selectUpdate(
            releases, "2.3.9-testpre.4", false, listOf("arm64-v8a"), false
        ).latestVersion)
        assertEquals("2.4.0-testpre.1", UpdateCheckerManager.selectUpdate(
            releases, "2.3.9-testpre.4", true, listOf("arm64-v8a"), false
        ).latestVersion)
        assertFalse(UpdateCheckerManager.selectUpdate(
            releases, "2.4.0", true, listOf("arm64-v8a"), false
        ).hasUpdate)
    }

    @Test
    fun choosesExactAbiAndDistributionAndRejectsMissingIntegrityMetadata() {
        val release = release(
            "v2.3.9-testpre.5",
            assets = listOf(
                asset("2.3.9-testpre.5", "x86_64", 64),
                asset("2.3.9-testpre.5", "x86", 86),
                asset("2.3.9-testpre.5", "arm64-v8a", 12, fdroid = true),
                asset("2.3.9-testpre.5", "universal", 99)
            )
        )
        assertEquals(86L, UpdateCheckerManager.selectUpdate(
            listOf(release), "2.3.9-testpre.4", true, listOf("x86"), false
        ).downloadUrl?.substringAfterLast('/')?.toLong())
        assertEquals(12L, UpdateCheckerManager.selectUpdate(
            listOf(release), "2.3.9-testpre.4", true, listOf("arm64-v8a"), true
        ).downloadUrl?.substringAfterLast('/')?.toLong())
        assertEquals(99L, UpdateCheckerManager.selectUpdate(
            listOf(release), "2.3.9-testpre.4", true, listOf("arm64-v8a"), false
        ).downloadUrl?.substringAfterLast('/')?.toLong())

        val unverified = release.copy(assets = listOf(asset("2.3.9-testpre.5", "arm64-v8a", 1).copy(digest = null)))
        assertFalse(UpdateCheckerManager.selectUpdate(
            listOf(unverified), "2.3.9-testpre.4", true, listOf("arm64-v8a"), false
        ).hasUpdate)
    }

    @Test
    fun automaticCheckIsDisabledOrRateLimitedEvenAfterAFailedAttempt() {
        val now = 1_000_000_000L
        val failedAttemptAt = now - 1_000
        assertFalse(UpdateCheckerManager.shouldAutoCheck(false, 0, now))
        assertTrue(UpdateCheckerManager.shouldAutoCheck(true, 0, now))
        assertFalse(UpdateCheckerManager.shouldAutoCheck(true, failedAttemptAt, now))
        assertTrue(UpdateCheckerManager.shouldAutoCheck(true, now - 6 * 60 * 60 * 1000L, now))
        assertTrue(UpdateCheckerManager.shouldAutoCheck(true, now + 1_000, now))
    }

    @Test
    fun downloadChecksDigestSizeAndUsesBinaryApiHeader() = runBlocking {
        val bytes = "verified apk bytes".toByteArray()
        val acceptHeader = AtomicReference<String?>(null)
        val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 5_000
        val responder = thread(start = true) {
            repeat(3) {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Accept:", ignoreCase = true)) {
                            acceptHeader.set(line.substringAfter(':').trim())
                        }
                    }
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(bytes)
                        flush()
                    }
                }
            }
        }
        try {
            val actualDigest = "sha256:" + MessageDigest.getInstance("SHA-256")
                .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
            val update = CheckUpdateResult(
                hasUpdate = true,
                downloadUrl = "http://127.0.0.1:${server.localPort}/asset",
                assetSize = bytes.size.toLong(),
                assetDigest = actualDigest
            )
            val target = UpdateCheckerManager.downloadApk(temporaryFolder, update, {})
            assertEquals(bytes.toList(), target.readBytes().toList())
            assertEquals("application/octet-stream", acceptHeader.get())

            var rejected = false
            try {
                UpdateCheckerManager.downloadApk(
                    temporaryFolder, update.copy(assetDigest = digest), {}
                )
            } catch (_: IOException) {
                rejected = true
            }
            assertTrue(rejected)
            assertTrue(temporaryFolder.resolve("updates").listFiles().orEmpty()
                .none { it.name.startsWith("pending-") })

            rejected = false
            try {
                UpdateCheckerManager.downloadApk(
                    temporaryFolder, update.copy(assetSize = bytes.size.toLong() + 1), {}
                )
            } catch (_: IOException) {
                rejected = true
            }
            assertTrue(rejected)
            assertTrue(temporaryFolder.resolve("updates").listFiles().orEmpty()
                .none { it.name.startsWith("pending-") })
        } finally {
            server.close()
            responder.join(1_000)
        }
    }

    @Test
    fun aLaterVerifiedDownloadCannotReplaceAnEarlierPendingInstall(): Unit = runBlocking {
        val payloads = listOf("first verified release".toByteArray(), "second verified release".toByteArray())
        val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 5_000
        val failure = AtomicReference<Throwable?>()
        val responder = thread {
            try {
                for (bytes in payloads) {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val reader = socket.getInputStream().bufferedReader()
                        while (!reader.readLine().isNullOrEmpty()) { }
                        socket.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(bytes)
                            flush()
                        }
                    }
                }
            } catch (error: Throwable) {
                failure.set(error)
            }
        }
        try {
            val files = payloads.map { bytes ->
                val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                UpdateCheckerManager.downloadApk(temporaryFolder, CheckUpdateResult(
                    hasUpdate = true,
                    downloadUrl = "http://127.0.0.1:${server.localPort}/release",
                    assetSize = bytes.size.toLong(),
                    assetDigest = "sha256:$digest"
                ), {})
            }
            assertTrue(files[0] != files[1])
            payloads.indices.forEach { index -> assertEquals(payloads[index].toList(), files[index].readBytes().toList()) }
        } finally {
            server.close()
            responder.join(10_000)
        }
        assertFalse(responder.isAlive)
        failure.get()?.let { throw AssertionError("release fixture failed", it) }
    }

    @Test
    fun cancellingAStalledDownloadClosesTheRequestPromptly() = runBlocking {
        val requestReceived = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 5_000
        val responder = thread(start = true) {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val reader = socket.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) {
                        // Consume request headers before stalling the response.
                    }
                    requestReceived.countDown()
                    releaseResponse.await(5, TimeUnit.SECONDS)
                }
            } catch (_: IOException) {
                // Closing the test server also releases a stalled request.
            }
        }
        val update = CheckUpdateResult(
            hasUpdate = true,
            downloadUrl = "http://127.0.0.1:${server.localPort}/asset",
            assetSize = 1,
            assetDigest = digest
        )
        val download = launch { UpdateCheckerManager.downloadApk(temporaryFolder, update, {}) }
        try {
            assertTrue(withContext(Dispatchers.IO) { requestReceived.await(5, TimeUnit.SECONDS) })
            withTimeout(2_000) { download.cancelAndJoin() }
            assertTrue(temporaryFolder.resolve("updates").listFiles().orEmpty()
                .none { it.name.startsWith("pending-") })
        } finally {
            download.cancel()
            releaseResponse.countDown()
            server.close()
            responder.join(1_000)
        }
    }

    @Test
    fun activeProxyIsTheOnlyDownloadRouteEvenWhenItFails() = runBlocking {
        val bytes = "apk via selected node".toByteArray()
        val digest = "sha256:" + MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val direct = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val proxy = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        direct.soTimeout = 1_500
        proxy.soTimeout = 5_000
        val directUsed = AtomicBoolean(false)
        val proxyRequests = AtomicInteger(0)
        val directResponder = thread(start = true) {
            try {
                direct.accept().use { socket ->
                    directUsed.set(true)
                    socket.getOutputStream().write(
                        "HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes
                    )
                }
            } catch (_: SocketTimeoutException) {
                // No direct request is the expected result.
            }
        }
        val proxyResponder = thread(start = true) {
            repeat(2) {
                proxy.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) {
                        // Consume request headers before responding.
                    }
                    val count = proxyRequests.incrementAndGet()
                    socket.getOutputStream().apply {
                        if (count == 1) {
                            write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(bytes)
                        } else {
                            write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        }
                        flush()
                    }
                }
            }
        }
        val update = CheckUpdateResult(
            hasUpdate = true,
            downloadUrl = "http://127.0.0.1:${direct.localPort}/asset",
            assetSize = bytes.size.toLong(),
            assetDigest = digest
        )
        try {
            val ready = UpdateCheckerManager.downloadApk(
                temporaryFolder, update, {}, activeProxyPort = proxy.localPort
            )
            assertEquals(bytes.toList(), ready.readBytes().toList())
            var failed = false
            try {
                UpdateCheckerManager.downloadApk(
                    temporaryFolder, update, {}, activeProxyPort = proxy.localPort
                )
            } catch (_: IOException) {
                failed = true
            }
            assertTrue(failed)
            assertEquals(2, proxyRequests.get())
            directResponder.join(2_000)
            assertFalse(directUsed.get())
            assertEquals(bytes.toList(), ready.readBytes().toList())
            assertTrue(temporaryFolder.resolve("updates").listFiles().orEmpty()
                .none { it.name.startsWith("pending-") })
        } finally {
            direct.close()
            proxy.close()
            directResponder.join(1_000)
            proxyResponder.join(1_000)
        }
    }

    @Test
    fun invalidAssetUrlDoesNotLeaveATemporaryFile() = runBlocking {
        val update = CheckUpdateResult(
            hasUpdate = true,
            downloadUrl = "not a url",
            assetSize = 1,
            assetDigest = digest
        )
        var rejected = false
        try {
            UpdateCheckerManager.downloadApk(temporaryFolder, update, {})
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
        assertTrue(temporaryFolder.resolve("updates").listFiles().orEmpty().isEmpty())
    }

    private fun release(
        tag: String,
        prerelease: Boolean = true,
        assets: List<GitHubRelease.Asset> = listOf(
            asset(tag.removePrefix("v"), "arm64-v8a", tag.substringAfterLast('.').toLongOrNull() ?: 7)
        )
    ) = GitHubRelease(tag, "", assets, prerelease)

    private fun asset(version: String, abi: String, id: Long, fdroid: Boolean = false) =
        GitHubRelease.Asset(
            id = id,
            name = "v2rayNG_${version}${if (fdroid) "-fdroid" else ""}_${abi}.apk",
            size = 100,
            digest = digest,
            browserDownloadUrl = ""
        )
}
