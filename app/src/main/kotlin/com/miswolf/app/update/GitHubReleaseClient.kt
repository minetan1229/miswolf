package com.miswolf.app.update

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json

interface UpdateNetworkClient {
    suspend fun fetchLatestRelease(owner: String, repo: String): GitHubReleaseDto
    suspend fun fetchTextAsset(downloadUrl: String): String
    suspend fun downloadVerifiedApk(
        downloadUrl: String,
        destinationFile: File,
        expectedSha256: String,
        expectedSizeBytes: Long,
        onProgress: (Int?) -> Unit,
    ): File
}

class ApkIntegrityException(message: String) : IOException(message)

class HttpUrlConnectionUpdateClient(
    private val userAgent: String,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val metadataReadTimeoutMs: Int = DEFAULT_METADATA_READ_TIMEOUT_MS,
    private val downloadReadTimeoutMs: Int = DEFAULT_DOWNLOAD_READ_TIMEOUT_MS,
) : UpdateNetworkClient {

    private val json = Json {
        ignoreUnknownKeys = true
    }

    override suspend fun fetchLatestRelease(owner: String, repo: String): GitHubReleaseDto {
        val url = "https://api.github.com/repos/$owner/$repo/releases/latest"
        val body = fetchTextWithRedirects(url, acceptHeader = "application/vnd.github+json")
        return json.decodeFromString(GitHubReleaseDto.serializer(), body)
    }

    override suspend fun fetchTextAsset(downloadUrl: String): String {
        return fetchTextWithRedirects(downloadUrl, acceptHeader = "application/octet-stream")
    }

    override suspend fun downloadVerifiedApk(
        downloadUrl: String,
        destinationFile: File,
        expectedSha256: String,
        expectedSizeBytes: Long,
        onProgress: (Int?) -> Unit,
    ): File {
        val expectedBytes = hexToBytes(expectedSha256.trim().lowercase(Locale.ROOT))
            ?: throw ApkIntegrityException("期待される SHA-256 ハッシュ形式が不正です。")
        val parent = destinationFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmpFile = File(destinationFile.parentFile, "${destinationFile.name}.tmp")
        if (tmpFile.exists()) {
            tmpFile.delete()
        }

        val connection = openAllowedConnection(
            initialUrl = downloadUrl,
            acceptHeader = "application/octet-stream",
            readTimeoutMs = downloadReadTimeoutMs,
        )
        try {
            val remoteLength = connection.contentLengthLong.takeIf { it > 0L }
            if (remoteLength != null && expectedSizeBytes > 0L && remoteLength != expectedSizeBytes) {
                throw ApkIntegrityException("APK のファイルサイズがマニフェストと一致しません。")
            }
            val contentLength = remoteLength
                ?: expectedSizeBytes.takeIf { it > 0L }
                ?: -1L
            if (contentLength > MAX_APK_BYTES) {
                throw IOException("APK ファイルサイズが上限を超えています。")
            }
            // PackageInstaller stages a copy of the APK, so require ~2x free space up front.
            if (contentLength > 0L && parent != null && parent.usableSpace > 0L && parent.usableSpace < contentLength * 2L) {
                throw IOException("端末の空き容量が不足しているためダウンロードできません。")
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L
            var lastReportedPct = -1
            val buffer = ByteArray(IO_BUFFER_BYTES)

            connection.inputStream.use { input ->
                FileOutputStream(tmpFile).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        totalBytes += read
                        if (totalBytes > MAX_APK_BYTES) {
                            throw IOException("ダウンロードサイズが上限を超えました。")
                        }
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)

                        if (contentLength > 0L) {
                            val pct = ((totalBytes * 100L) / contentLength).toInt().coerceIn(0, 100)
                            if (pct != lastReportedPct) {
                                lastReportedPct = pct
                                onProgress(pct)
                            }
                        } else if (lastReportedPct != -2) {
                            lastReportedPct = -2
                            onProgress(null)
                        }
                    }
                    output.fd.sync()
                }
            }

            if (expectedSizeBytes > 0L && totalBytes != expectedSizeBytes) {
                tmpFile.delete()
                throw ApkIntegrityException("ダウンロードした APK のサイズが一致しません。")
            }

            val actualBytes = digest.digest()
            if (!MessageDigest.isEqual(actualBytes, expectedBytes)) {
                tmpFile.delete()
                throw ApkIntegrityException("ダウンロードした APK の SHA-256 検証に失敗しました。")
            }

            if (destinationFile.exists()) {
                destinationFile.delete()
            }
            if (!tmpFile.renameTo(destinationFile)) {
                tmpFile.copyTo(destinationFile, overwrite = true)
                tmpFile.delete()
            }
            return destinationFile
        } catch (t: Throwable) {
            tmpFile.delete()
            throw t
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun fetchTextWithRedirects(
        initialUrl: String,
        acceptHeader: String,
    ): String {
        val connection = openAllowedConnection(
            initialUrl = initialUrl,
            acceptHeader = acceptHeader,
            readTimeoutMs = metadataReadTimeoutMs,
        )
        try {
            val bytes = connection.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(IO_BUFFER_BYTES)
                var total = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buf)
                    if (read == -1) break
                    total += read
                    if (total > MAX_METADATA_BYTES) {
                        throw IOException("メタデータサイズが上限を超えました。")
                    }
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            }
            return bytes.toString(Charsets.UTF_8)
        } finally {
            connection.disconnect()
        }
    }

    // Manually follow HTTPS redirects so every hop is checked against the host allowlist.
    private suspend fun openAllowedConnection(
        initialUrl: String,
        acceptHeader: String,
        readTimeoutMs: Int,
    ): HttpURLConnection {
        var currentUrl = initialUrl.trim()
        for (hop in 0..MAX_REDIRECTS) {
            currentCoroutineContext().ensureActive()
            if (!UpdateReleaseParser.isAllowedHttpsUrl(currentUrl)) {
                throw IOException("許可されていないホストへの通信をブロックしました。")
            }
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "GET"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                setRequestProperty("Accept", acceptHeader)
                setRequestProperty("User-Agent", userAgent)
            }
            val code = conn.responseCode
            if (code in HTTP_REDIRECT_CODES) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("リダイレクト先が指定されていません（HTTP $code）。")
                }
                currentUrl = try {
                    URI(currentUrl).resolve(location.trim()).toString().trim()
                } catch (e: IllegalArgumentException) {
                    throw IOException("リダイレクト先 URL が不正です。", e)
                }
                continue
            }
            if (code !in 200..299) {
                conn.disconnect()
                throw IOException("GitHub リリースの取得に失敗しました（HTTP $code）。")
            }
            return conn
        }
        throw IOException("リダイレクト回数が上限を超えました。")
    }

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.length != 64) return null
        val out = ByteArray(32)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi == -1 || lo == -1) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    companion object {
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 8_000
        private const val DEFAULT_METADATA_READ_TIMEOUT_MS = 15_000
        private const val DEFAULT_DOWNLOAD_READ_TIMEOUT_MS = 30_000
        private const val MAX_REDIRECTS = 5
        private const val IO_BUFFER_BYTES = 64 * 1024
        private const val MAX_METADATA_BYTES = 2L * 1024L * 1024L
        private const val MAX_APK_BYTES = 256L * 1024L * 1024L
        private val HTTP_REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}
