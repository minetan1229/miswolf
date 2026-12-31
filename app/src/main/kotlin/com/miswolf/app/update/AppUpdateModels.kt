package com.miswolf.app.update

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class UpdateManifestDto(
    @SerialName("schema_version")
    val schemaVersion: Int = 1,
    @SerialName("tag_name")
    val tagName: String,
    @SerialName("version_name")
    val versionName: String,
    @SerialName("base_version_code")
    val baseVersionCode: Int,
    @SerialName("min_supported_base_version_code")
    val minSupportedBaseVersionCode: Int = 0,
    @SerialName("force_update")
    val forceUpdate: Boolean = false,
    @SerialName("release_notes")
    val releaseNotes: String = "",
    @SerialName("apks")
    val apks: List<UpdateApkAssetDto> = emptyList(),
)

@Serializable
data class UpdateApkAssetDto(
    @SerialName("abi")
    val abi: String,
    @SerialName("file_name")
    val fileName: String,
    @SerialName("sha256")
    val sha256: String,
    @SerialName("size_bytes")
    val sizeBytes: Long = 0L,
)

@Serializable
data class GitHubReleaseDto(
    @SerialName("tag_name")
    val tagName: String = "",
    @SerialName("name")
    val name: String = "",
    @SerialName("body")
    val body: String = "",
    @SerialName("draft")
    val draft: Boolean = false,
    @SerialName("prerelease")
    val prerelease: Boolean = false,
    @SerialName("assets")
    val assets: List<GitHubAssetDto> = emptyList(),
)

@Serializable
data class GitHubAssetDto(
    @SerialName("name")
    val name: String = "",
    @SerialName("browser_download_url")
    val browserDownloadUrl: String = "",
    @SerialName("size")
    val size: Long = 0L,
)

data class SemVer(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val preRelease: String? = null,
) : Comparable<SemVer> {
    override fun compareTo(other: SemVer): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        return comparePreRelease(preRelease, other.preRelease)
    }

    companion object {
        // Strict SemVer 2.0.0 grammar (no leading zeros on numeric identifiers, no empty dot segments).
        private val SEMVER_REGEX = Regex(
            """^[vV]?(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)""" +
                """(?:-((?:0|[1-9]\d*|\d*[A-Za-z-][0-9A-Za-z-]*)(?:\.(?:0|[1-9]\d*|\d*[A-Za-z-][0-9A-Za-z-]*))*))?""" +
                """(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?$""",
        )
        private val DIGITS_ONLY = Regex("""^\d+$""")

        fun parseOrNull(raw: String): SemVer? {
            val match = SEMVER_REGEX.matchEntire(raw.trim()) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].toIntOrNull() ?: return null
            val pre = match.groupValues[4].takeIf { it.isNotEmpty() }
            return SemVer(major = major, minor = minor, patch = patch, preRelease = pre)
        }

        // SemVer 2.0.0 §11.4 dot-separated prerelease identifier comparison.
        private fun comparePreRelease(a: String?, b: String?): Int {
            if (a == null && b == null) return 0
            if (a == null) return 1
            if (b == null) return -1

            val partsA = a.split('.')
            val partsB = b.split('.')
            val limit = minOf(partsA.size, partsB.size)
            for (i in 0 until limit) {
                val idA = partsA[i]
                val idB = partsB[i]
                if (idA == idB) continue
                val aIsNum = DIGITS_ONLY.matches(idA)
                val bIsNum = DIGITS_ONLY.matches(idB)
                return when {
                    aIsNum && bIsNum -> idA.toBigInteger().compareTo(idB.toBigInteger())
                    aIsNum -> -1
                    bIsNum -> 1
                    else -> idA.compareTo(idB)
                }
            }
            return partsA.size.compareTo(partsB.size)
        }
    }
}

data class InstalledAppVersion(
    val versionName: String,
    val baseVersionCode: Int,
)

data class UpdateCandidate(
    val tagName: String,
    val versionName: String,
    val baseVersionCode: Int?,
    val apkFileName: String,
    val apkDownloadUrl: String,
    val expectedSha256: String,
    val expectedSizeBytes: Long,
    val releaseNotes: String,
    val isForceUpdate: Boolean,
)

sealed interface UpdateCheckResult {
    data object UpToDate : UpdateCheckResult
    data class Available(val candidate: UpdateCandidate) : UpdateCheckResult
    data class Failed(val reason: String, val isNetworkError: Boolean) : UpdateCheckResult
}

sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data class Checking(val isManual: Boolean) : AppUpdateState
    data class UpToDate(val currentVersionName: String) : AppUpdateState
    data class Available(val candidate: UpdateCandidate) : AppUpdateState
    data class Downloading(
        val candidate: UpdateCandidate,
        val progressPercent: Int?,
    ) : AppUpdateState

    data class Verifying(val candidate: UpdateCandidate) : AppUpdateState
    data class Installing(val candidate: UpdateCandidate) : AppUpdateState
    data class NeedsInstallPermission(val candidate: UpdateCandidate) : AppUpdateState
    data class AwaitingUserConfirmation(val candidate: UpdateCandidate) : AppUpdateState
    data class Error(
        val message: String,
        val isForce: Boolean,
        val retryCandidate: UpdateCandidate? = null,
        val manualDownloadUrl: String? = null,
    ) : AppUpdateState

    val isForceBlocking: Boolean
        get() = when (this) {
            is Downloading -> candidate.isForceUpdate
            is Verifying -> candidate.isForceUpdate
            is Installing -> candidate.isForceUpdate
            is NeedsInstallPermission -> candidate.isForceUpdate
            is AwaitingUserConfirmation -> candidate.isForceUpdate
            is Error -> isForce
            Idle, is Checking, is UpToDate, is Available -> false
        }
}
