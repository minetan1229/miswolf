package com.miswolf.app.update

import java.net.URI
import java.util.Locale

object UpdateReleaseParser {
    const val MANIFEST_ASSET_NAME = "update-manifest.json"
    const val SHA256SUMS_ASSET_NAME = "SHA256SUMS.txt"

    private val SHA256_HEX_REGEX = Regex("""^[0-9a-fA-F]{64}$""")
    private val SHA256SUM_LINE_REGEX = Regex("""^\s*([0-9a-fA-F]{64})\s+\*?(.+?)\s*$""")
    private val FORCE_TAG_REGEX = Regex("""(?im)^\s*(\[FORCE_UPDATE]|force_update\s*:\s*true)\s*$""")
    private val MIN_VERSION_CODE_REGEX = Regex("""(?im)^min_version_code\s*:\s*(\d+)\s*$""")
    private val MIN_VERSION_NAME_REGEX = Regex("""(?im)^min_version\s*:\s*([^\s]+)\s*$""")

    private val ALLOWED_HOSTS = setOf(
        "api.github.com",
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
    )

    fun isAllowedHttpsUrl(rawUrl: String): Boolean {
        val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.userInfo != null) return false
        if (uri.port != -1 && uri.port != 443) return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return host in ALLOWED_HOSTS
    }

    fun parseSha256Sums(content: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        val conflictingFiles = hashSetOf<String>()
        for (line in content.lineSequence()) {
            val match = SHA256SUM_LINE_REGEX.matchEntire(line) ?: continue
            val hash = match.groupValues[1].lowercase(Locale.ROOT)
            val fileName = match.groupValues[2].trim().substringAfterLast('/')
            if (fileName.isEmpty()) continue
            val existing = result[fileName]
            if (existing != null && existing != hash) {
                conflictingFiles.add(fileName)
            } else {
                result[fileName] = hash
            }
        }
        // Fail closed on duplicate filenames with conflicting digests.
        for (conflict in conflictingFiles) {
            result.remove(conflict)
        }
        return result
    }

    fun isNewerRelease(
        installed: InstalledAppVersion,
        remoteVersionName: String,
        remoteBaseVersionCode: Int?,
    ): Boolean {
        // Android PackageInstaller rejects equal or lower versionCode updates, so baseVersionCode is authoritative.
        if (remoteBaseVersionCode != null && remoteBaseVersionCode > 0 && installed.baseVersionCode > 0) {
            return remoteBaseVersionCode > installed.baseVersionCode
        }
        val installedVer = SemVer.parseOrNull(installed.versionName)
        val remoteVer = SemVer.parseOrNull(remoteVersionName)
        if (installedVer != null && remoteVer != null) {
            return remoteVer > installedVer
        }
        return false
    }

    fun evaluateFromManifest(
        installed: InstalledAppVersion,
        release: GitHubReleaseDto,
        manifest: UpdateManifestDto,
        supportedAbis: List<String>,
    ): UpdateCheckResult {
        if (release.draft || release.prerelease) {
            return UpdateCheckResult.UpToDate
        }
        if (manifest.baseVersionCode <= 0) {
            return UpdateCheckResult.Failed(
                reason = "更新マニフェストの base_version_code が不正です。",
                isNetworkError = false,
            )
        }
        val remoteVersion = manifest.versionName.ifBlank { manifest.tagName.removePrefix("v").removePrefix("V") }
        val newer = isNewerRelease(
            installed = installed,
            remoteVersionName = remoteVersion,
            remoteBaseVersionCode = manifest.baseVersionCode,
        )
        if (!newer) return UpdateCheckResult.UpToDate

        val selectedApk = selectManifestApk(manifest.apks, supportedAbis)
            ?: return UpdateCheckResult.Failed(
                reason = "この端末の CPU アーキテクチャに対応する APK が見つかりません。",
                isNetworkError = false,
            )

        val sha256 = selectedApk.sha256.trim().lowercase(Locale.ROOT)
        if (!SHA256_HEX_REGEX.matches(sha256)) {
            return UpdateCheckResult.Failed(
                reason = "リリースの整合性ハッシュ形式が不正です。",
                isNetworkError = false,
            )
        }

        val matchingAsset = release.assets.firstOrNull { it.name == selectedApk.fileName }
            ?: return UpdateCheckResult.Failed(
                reason = "リリースに対象の APK アセット（${selectedApk.fileName}）が存在しません。",
                isNetworkError = false,
            )

        if (!isAllowedHttpsUrl(matchingAsset.browserDownloadUrl)) {
            return UpdateCheckResult.Failed(
                reason = "ダウンロード URL が許可されたホスト外です。",
                isNetworkError = false,
            )
        }

        // Structured manifest fields are authoritative when update-manifest.json is present.
        val isForce = manifest.forceUpdate ||
            (manifest.minSupportedBaseVersionCode > 0 &&
                installed.baseVersionCode < manifest.minSupportedBaseVersionCode)

        return UpdateCheckResult.Available(
            UpdateCandidate(
                tagName = manifest.tagName.ifBlank { release.tagName },
                versionName = remoteVersion,
                baseVersionCode = manifest.baseVersionCode,
                apkFileName = matchingAsset.name,
                apkDownloadUrl = matchingAsset.browserDownloadUrl,
                expectedSha256 = sha256,
                expectedSizeBytes = selectedApk.sizeBytes.takeIf { it > 0L } ?: matchingAsset.size,
                releaseNotes = manifest.releaseNotes.ifBlank { release.body }.trim(),
                isForceUpdate = isForce,
            ),
        )
    }

    fun evaluateFromGitHubRelease(
        installed: InstalledAppVersion,
        release: GitHubReleaseDto,
        sha256Map: Map<String, String>,
        supportedAbis: List<String>,
    ): UpdateCheckResult {
        if (release.draft || release.prerelease) {
            return UpdateCheckResult.UpToDate
        }
        val remoteVersion = release.tagName.trim().removePrefix("v").removePrefix("V")
        val newer = isNewerRelease(
            installed = installed,
            remoteVersionName = remoteVersion,
            remoteBaseVersionCode = null,
        )
        if (!newer) return UpdateCheckResult.UpToDate

        val selectedAsset = selectReleaseAssetApk(release.assets, supportedAbis)
            ?: return UpdateCheckResult.Failed(
                reason = "この端末に対応する署名済み APK がリリースに含まれていません。",
                isNetworkError = false,
            )

        if (!isAllowedHttpsUrl(selectedAsset.browserDownloadUrl)) {
            return UpdateCheckResult.Failed(
                reason = "ダウンロード URL が許可されたホスト外です。",
                isNetworkError = false,
            )
        }

        val expectedSha256 = sha256Map[selectedAsset.name]?.lowercase(Locale.ROOT)
            ?: return UpdateCheckResult.Failed(
                reason = "SHA256SUMS.txt に対象 APK の検証ハッシュが見つかりません。",
                isNetworkError = false,
            )

        if (!SHA256_HEX_REGEX.matches(expectedSha256)) {
            return UpdateCheckResult.Failed(
                reason = "リリースの整合性ハッシュ形式が不正です。",
                isNetworkError = false,
            )
        }

        val isForce = hasForceBodyDirective(release.body, installed)

        return UpdateCheckResult.Available(
            UpdateCandidate(
                tagName = release.tagName.trim(),
                versionName = remoteVersion,
                baseVersionCode = null,
                apkFileName = selectedAsset.name,
                apkDownloadUrl = selectedAsset.browserDownloadUrl,
                expectedSha256 = expectedSha256,
                expectedSizeBytes = selectedAsset.size,
                releaseNotes = release.body.trim(),
                isForceUpdate = isForce,
            ),
        )
    }

    internal fun hasForceBodyDirective(body: String, installed: InstalledAppVersion): Boolean {
        if (body.isBlank()) return false
        if (FORCE_TAG_REGEX.containsMatchIn(body)) return true

        val minCodeMatch = MIN_VERSION_CODE_REGEX.find(body)
        val minCode = minCodeMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (minCode != null && minCode > 0 && installed.baseVersionCode < minCode) {
            return true
        }

        val minVerMatch = MIN_VERSION_NAME_REGEX.find(body)
        val minVerRaw = minVerMatch?.groupValues?.getOrNull(1)
        if (minVerRaw != null) {
            val minVer = SemVer.parseOrNull(minVerRaw)
            val installedVer = SemVer.parseOrNull(installed.versionName)
            if (minVer != null && installedVer != null && installedVer < minVer) {
                return true
            }
        }
        return false
    }

    private fun selectManifestApk(
        apks: List<UpdateApkAssetDto>,
        supportedAbis: List<String>,
    ): UpdateApkAssetDto? {
        val signedOnly = apks.filterNot { isUnsignedApkName(it.fileName) }
        for (abi in supportedAbis) {
            val match = signedOnly.firstOrNull { it.abi.equals(abi, ignoreCase = true) }
            if (match != null) return match
        }
        return signedOnly.firstOrNull { it.abi.equals("universal", ignoreCase = true) }
    }

    private fun selectReleaseAssetApk(
        assets: List<GitHubAssetDto>,
        supportedAbis: List<String>,
    ): GitHubAssetDto? {
        val apkAssets = assets.filter { asset ->
            val lower = asset.name.lowercase(Locale.ROOT)
            lower.endsWith(".apk") && !isUnsignedApkName(lower)
        }
        for (abi in supportedAbis) {
            val tokenRegex = abiTokenRegex(abi)
            val match = apkAssets.firstOrNull { tokenRegex.containsMatchIn(it.name) }
            if (match != null) return match
        }
        val universalRegex = abiTokenRegex("universal")
        return apkAssets.firstOrNull { universalRegex.containsMatchIn(it.name) }
    }

    private fun abiTokenRegex(abi: String): Regex =
        Regex("(^|[^A-Za-z0-9_])${Regex.escape(abi)}([^A-Za-z0-9_]|$)", RegexOption.IGNORE_CASE)

    private fun isUnsignedApkName(fileName: String): Boolean =
        fileName.lowercase(Locale.ROOT).contains("unsigned")
}
