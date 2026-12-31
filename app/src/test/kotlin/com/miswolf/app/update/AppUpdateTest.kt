package com.miswolf.app.update

import android.content.Intent
import android.content.pm.PackageInstaller
import java.io.File
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppUpdateTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun semVer_comparesMajorMinorPatchAndPreReleasePerSemVer2() {
        val v010 = SemVer.parseOrNull("v0.1.0")!!
        val v020 = SemVer.parseOrNull("0.2.0")!!
        val v020Rc2 = SemVer.parseOrNull("v0.2.0-rc.2")!!
        val v020Rc10 = SemVer.parseOrNull("v0.2.0-rc.10")!!
        val v020Alpha = SemVer.parseOrNull("0.2.0-alpha")!!
        val v020Alpha1 = SemVer.parseOrNull("0.2.0-alpha.1")!!
        val v020Num = SemVer.parseOrNull("0.2.0-1")!!

        assertTrue(v020 > v010)
        assertTrue(v020 > v020Rc10)
        assertTrue(v020Rc10 > v020Rc2)
        assertTrue(v020Alpha1 > v020Alpha)
        assertTrue(v020Alpha > v020Num)
        assertNull(SemVer.parseOrNull("not-a-version"))
        assertNull(SemVer.parseOrNull("01.2.3"))
        assertNull(SemVer.parseOrNull("1.0.0-alpha..1"))
        assertNull(SemVer.parseOrNull("1.0.0-01"))
    }

    @Test
    fun isAllowedHttpsUrl_enforcesHttpsHostNoUserInfoAndStandardPort() {
        assertTrue(UpdateReleaseParser.isAllowedHttpsUrl("https://github.com/minetan1229/miswolf/releases/download/v0.2.0/a.apk"))
        assertTrue(UpdateReleaseParser.isAllowedHttpsUrl("https://github.com:443/minetan1229/miswolf/a.apk"))
        assertTrue(UpdateReleaseParser.isAllowedHttpsUrl("https://objects.githubusercontent.com/github-production-release-asset/123"))
        assertTrue(UpdateReleaseParser.isAllowedHttpsUrl("https://release-assets.githubusercontent.com/asset"))
        assertFalse(UpdateReleaseParser.isAllowedHttpsUrl("http://github.com/minetan1229/miswolf/a.apk"))
        assertFalse(UpdateReleaseParser.isAllowedHttpsUrl("https://user:pass@github.com/minetan1229/miswolf/a.apk"))
        assertFalse(UpdateReleaseParser.isAllowedHttpsUrl("https://github.com:8443/minetan1229/miswolf/a.apk"))
        assertFalse(UpdateReleaseParser.isAllowedHttpsUrl("https://evil-github.com/a.apk"))
        assertFalse(UpdateReleaseParser.isAllowedHttpsUrl("https://example.com/a.apk"))
    }

    @Test
    fun parseSha256Sums_failsClosedOnConflictingDuplicates() {
        val sha1 = "a".repeat(64)
        val sha2 = "b".repeat(64)
        val conflicting = "$sha1  miswolf-v0.2.0-arm64-v8a.apk\n$sha2  miswolf-v0.2.0-arm64-v8a.apk\n"
        val parsed = UpdateReleaseParser.parseSha256Sums(conflicting)
        assertNull(parsed["miswolf-v0.2.0-arm64-v8a.apk"])
    }

    @Test
    fun evaluateFromManifest_selectsMatchingAbiAndRejectsNonPositiveBaseVersionCode() {
        val shaArm = "a".repeat(64)
        val shaUni = "b".repeat(64)
        val release = GitHubReleaseDto(
            tagName = "v0.2.0",
            body = "Mentioning [FORCE_UPDATE] in prose does not hijack manifest",
            assets = listOf(
                GitHubAssetDto(
                    name = "miswolf-v0.2.0-arm64-v8a.apk",
                    browserDownloadUrl = "https://github.com/minetan1229/miswolf/releases/download/v0.2.0/miswolf-v0.2.0-arm64-v8a.apk",
                    size = 10_000L,
                ),
                GitHubAssetDto(
                    name = "miswolf-v0.2.0-universal.apk",
                    browserDownloadUrl = "https://github.com/minetan1229/miswolf/releases/download/v0.2.0/miswolf-v0.2.0-universal.apk",
                    size = 15_000L,
                ),
            ),
        )
        val manifest = UpdateManifestDto(
            tagName = "v0.2.0",
            versionName = "0.2.0",
            baseVersionCode = 2,
            minSupportedBaseVersionCode = 2,
            forceUpdate = false,
            releaseNotes = "Audio stability improvements",
            apks = listOf(
                UpdateApkAssetDto(abi = "arm64-v8a", fileName = "miswolf-v0.2.0-arm64-v8a.apk", sha256 = shaArm, sizeBytes = 10_000L),
                UpdateApkAssetDto(abi = "universal", fileName = "miswolf-v0.2.0-universal.apk", sha256 = shaUni, sizeBytes = 15_000L),
            ),
        )

        val result = UpdateReleaseParser.evaluateFromManifest(
            installed = InstalledAppVersion(versionName = "0.1.0", baseVersionCode = 1),
            release = release,
            manifest = manifest,
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
        )
        assertTrue(result is UpdateCheckResult.Available)
        val candidate = (result as UpdateCheckResult.Available).candidate
        assertEquals("miswolf-v0.2.0-arm64-v8a.apk", candidate.apkFileName)
        assertEquals(shaArm, candidate.expectedSha256)
        assertTrue(candidate.isForceUpdate)

        // Same baseVersionCode must be treated as UpToDate so Android does not reject install.
        val sameCodeResult = UpdateReleaseParser.evaluateFromManifest(
            installed = InstalledAppVersion(versionName = "0.1.0", baseVersionCode = 2),
            release = release,
            manifest = manifest,
            supportedAbis = listOf("arm64-v8a"),
        )
        assertEquals(UpdateCheckResult.UpToDate, sameCodeResult)

        // Non-positive baseVersionCode in manifest must fail closed.
        val invalidCodeResult = UpdateReleaseParser.evaluateFromManifest(
            installed = InstalledAppVersion(versionName = "0.1.0", baseVersionCode = 1),
            release = release,
            manifest = manifest.copy(baseVersionCode = 0),
            supportedAbis = listOf("arm64-v8a"),
        )
        assertTrue(invalidCodeResult is UpdateCheckResult.Failed)
    }

    @Test
    fun evaluateFromGitHubRelease_enforcesAbiTokenBoundariesUnsignedAndMissingSha256() {
        val sha = "c".repeat(64)
        val x8664OnlyRelease = GitHubReleaseDto(
            tagName = "v0.2.0",
            body = "[FORCE_UPDATE]",
            assets = listOf(
                GitHubAssetDto(
                    name = "miswolf-v0.2.0-x86_64.apk",
                    browserDownloadUrl = "https://github.com/minetan1229/miswolf/releases/download/v0.2.0/miswolf-v0.2.0-x86_64.apk",
                    size = 10_000L,
                ),
            ),
        )
        // x86 device must NOT match x86_64 APK via substring matching.
        val x86Mismatch = UpdateReleaseParser.evaluateFromGitHubRelease(
            installed = InstalledAppVersion("0.1.0", 1),
            release = x8664OnlyRelease,
            sha256Map = mapOf("miswolf-v0.2.0-x86_64.apk" to sha),
            supportedAbis = listOf("x86"),
        )
        assertTrue(x86Mismatch is UpdateCheckResult.Failed)

        val signedArmRelease = GitHubReleaseDto(
            tagName = "v0.2.0",
            body = "[FORCE_UPDATE]",
            assets = listOf(
                GitHubAssetDto(
                    name = "miswolf-v0.2.0-arm64-v8a.apk",
                    browserDownloadUrl = "https://github.com/minetan1229/miswolf/releases/download/v0.2.0/miswolf-v0.2.0-arm64-v8a.apk",
                    size = 10_000L,
                ),
            ),
        )
        val missingSha = UpdateReleaseParser.evaluateFromGitHubRelease(
            installed = InstalledAppVersion("0.1.0", 1),
            release = signedArmRelease,
            sha256Map = emptyMap(),
            supportedAbis = listOf("arm64-v8a"),
        )
        assertTrue(missingSha is UpdateCheckResult.Failed)

        val validResult = UpdateReleaseParser.evaluateFromGitHubRelease(
            installed = InstalledAppVersion("0.1.0", 1),
            release = signedArmRelease,
            sha256Map = UpdateReleaseParser.parseSha256Sums("$sha  miswolf-v0.2.0-arm64-v8a.apk\n"),
            supportedAbis = listOf("arm64-v8a"),
        )
        assertTrue(validResult is UpdateCheckResult.Available)
        assertTrue((validResult as UpdateCheckResult.Available).candidate.isForceUpdate)
    }

    @Test
    fun coordinator_startupOffline_staysIdleWithoutBlocking() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeClient = FakeUpdateNetworkClient(
            releaseResult = Result.failure(IOException("offline")),
        )
        val fakeInstaller = FakeApkInstaller(canInstall = true)
        val coordinator = AppUpdateCoordinator(
            installedVersion = InstalledAppVersion("0.1.0", 1),
            supportedAbis = listOf("arm64-v8a"),
            cacheRootDir = tempFolder.newFolder("cache"),
            networkClient = fakeClient,
            apkInstaller = fakeInstaller,
            apkVerifier = FakeApkVerifier(ApkVerificationResult.Valid),
            scope = this,
            ioDispatcher = dispatcher,
        )

        coordinator.checkOnStartupOnce()
        advanceUntilIdle()

        assertEquals(AppUpdateState.Idle, coordinator.state.value)
        assertEquals(0, fakeInstaller.installCalls)
    }

    @Test
    fun coordinator_startupForceUpdate_autoDownloadsVerifiesAndInstallsWithoutPrompt() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sha = "d".repeat(64)
        val release = forceRelease(sha)
        val fakeClient = FakeUpdateNetworkClient(
            releaseResult = Result.success(release),
            textAssets = mapOf(
                SHA_URL to "$sha  miswolf-v0.2.0-arm64-v8a.apk\n",
            ),
        )
        val fakeInstaller = FakeApkInstaller(canInstall = true)
        val coordinator = AppUpdateCoordinator(
            installedVersion = InstalledAppVersion("0.1.0", 1),
            supportedAbis = listOf("arm64-v8a"),
            cacheRootDir = tempFolder.newFolder("cache"),
            networkClient = fakeClient,
            apkInstaller = fakeInstaller,
            apkVerifier = FakeApkVerifier(ApkVerificationResult.Valid),
            scope = this,
            ioDispatcher = dispatcher,
        )

        coordinator.checkOnStartupOnce()
        advanceUntilIdle()

        assertTrue(coordinator.state.value is AppUpdateState.Installing)
        assertTrue(coordinator.state.value.isForceBlocking)
        assertEquals(1, fakeInstaller.installCalls)
    }

    @Test
    fun coordinator_audioBusyDuringForceUpdate_defersUntilAudioIdleWithoutDeadlock() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sha = "d".repeat(64)
        val release = forceRelease(sha)
        val fakeClient = FakeUpdateNetworkClient(
            releaseResult = Result.success(release),
            textAssets = mapOf(SHA_URL to "$sha  miswolf-v0.2.0-arm64-v8a.apk\n"),
        )
        val fakeInstaller = FakeApkInstaller(canInstall = true)
        var audioBusy = true
        val coordinator = AppUpdateCoordinator(
            installedVersion = InstalledAppVersion("0.1.0", 1),
            supportedAbis = listOf("arm64-v8a"),
            cacheRootDir = tempFolder.newFolder("cache"),
            networkClient = fakeClient,
            apkInstaller = fakeInstaller,
            apkVerifier = FakeApkVerifier(ApkVerificationResult.Valid),
            scope = this,
            ioDispatcher = dispatcher,
            isBusyWithAudio = { audioBusy },
        )

        coordinator.checkOnStartupOnce()
        advanceUntilIdle()
        assertFalse(coordinator.state.value.isForceBlocking)
        assertEquals(0, fakeInstaller.installCalls)

        audioBusy = false
        coordinator.onAudioBecameIdle()
        advanceUntilIdle()
        assertTrue(coordinator.state.value is AppUpdateState.Installing)
        assertTrue(coordinator.state.value.isForceBlocking)
        assertEquals(1, fakeInstaller.installCalls)
    }

    @Test
    fun coordinator_manifestParseError_failsClosedInsteadOfSilentlyDroppingForceFlag() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val release = GitHubReleaseDto(
            tagName = "v0.2.0",
            body = "regular notes",
            assets = listOf(
                GitHubAssetDto(
                    name = "update-manifest.json",
                    browserDownloadUrl = "https://github.com/minetan1229/miswolf/releases/download/v0.2.0/update-manifest.json",
                    size = 64L,
                ),
            ),
        )
        val fakeClient = FakeUpdateNetworkClient(
            releaseResult = Result.success(release),
            textAssets = mapOf(
                "https://github.com/minetan1229/miswolf/releases/download/v0.2.0/update-manifest.json" to "{broken json",
            ),
        )
        val coordinator = AppUpdateCoordinator(
            installedVersion = InstalledAppVersion("0.1.0", 1),
            supportedAbis = listOf("arm64-v8a"),
            cacheRootDir = tempFolder.newFolder("cache"),
            networkClient = fakeClient,
            apkInstaller = FakeApkInstaller(canInstall = true),
            apkVerifier = FakeApkVerifier(ApkVerificationResult.Valid),
            scope = this,
            ioDispatcher = dispatcher,
        )

        coordinator.checkManually()
        advanceUntilIdle()
        assertTrue(coordinator.state.value is AppUpdateState.Error)
    }

    @Test
    fun coordinator_installCallback_enforcesTokenBlocksManualCheckDuringConfirmAndExposesManualUrl() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sha = "1".repeat(64)
        val candidate = UpdateCandidate(
            tagName = "v0.2.0",
            versionName = "0.2.0",
            baseVersionCode = 2,
            apkFileName = "miswolf-v0.2.0-arm64-v8a.apk",
            apkDownloadUrl = APK_URL,
            expectedSha256 = sha,
            expectedSizeBytes = 4L,
            releaseNotes = "",
            isForceUpdate = true,
        )
        val fakeClient = FakeUpdateNetworkClient(releaseResult = Result.failure(IOException("unused")))
        val fakeInstaller = FakeApkInstaller(canInstall = true)
        val coordinator = AppUpdateCoordinator(
            installedVersion = InstalledAppVersion("0.1.0", 1),
            supportedAbis = listOf("arm64-v8a"),
            cacheRootDir = tempFolder.newFolder("cache"),
            networkClient = fakeClient,
            apkInstaller = fakeInstaller,
            apkVerifier = FakeApkVerifier(ApkVerificationResult.Valid),
            scope = this,
            ioDispatcher = dispatcher,
        )

        coordinator.startUpdate(candidate)
        advanceUntilIdle()
        val token = fakeInstaller.lastSessionToken!!

        // Empty or wrong token must be ignored (fail-closed).
        coordinator.onInstallCallback(
            sessionToken = "",
            status = PackageInstaller.STATUS_FAILURE_ABORTED,
            statusMessage = "",
            confirmIntent = null,
        )
        assertTrue(coordinator.state.value is AppUpdateState.Installing)

        coordinator.onInstallCallback(
            sessionToken = token,
            status = PackageInstaller.STATUS_PENDING_USER_ACTION,
            statusMessage = "",
            confirmIntent = Intent("test.confirm"),
        )
        assertTrue(coordinator.state.value is AppUpdateState.AwaitingUserConfirmation)
        // Manual check must not clobber AwaitingUserConfirmation.
        coordinator.checkManually()
        advanceUntilIdle()
        assertTrue(coordinator.state.value is AppUpdateState.AwaitingUserConfirmation)

        assertNotNull(coordinator.takeAutoLaunchConfirmIntent())
        assertNull(coordinator.takeAutoLaunchConfirmIntent())
        assertNotNull(coordinator.peekPendingConfirmIntent())

        coordinator.onInstallCallback(
            sessionToken = token,
            status = PackageInstaller.STATUS_FAILURE_CONFLICT,
            statusMessage = "INSTALL_FAILED_UPDATE_INCOMPATIBLE",
            confirmIntent = null,
        )
        val errState = coordinator.state.value
        assertTrue(errState is AppUpdateState.Error)
        assertTrue((errState as AppUpdateState.Error).isForce)
        assertNull(errState.retryCandidate)
        assertEquals("https://github.com/minetan1229/miswolf/releases/tag/v0.2.0", errState.manualDownloadUrl)
    }

    @Test
    fun coordinator_preInstallSignatureMismatch_abortsBeforeInstallerWithManualUrl() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sha = "2".repeat(64)
        val candidate = UpdateCandidate(
            tagName = "v0.2.0",
            versionName = "0.2.0",
            baseVersionCode = 2,
            apkFileName = "miswolf-v0.2.0-arm64-v8a.apk",
            apkDownloadUrl = APK_URL,
            expectedSha256 = sha,
            expectedSizeBytes = 4L,
            releaseNotes = "",
            isForceUpdate = true,
        )
        val fakeInstaller = FakeApkInstaller(canInstall = true)
        val coordinator = AppUpdateCoordinator(
            installedVersion = InstalledAppVersion("0.1.0", 1),
            supportedAbis = listOf("arm64-v8a"),
            cacheRootDir = tempFolder.newFolder("cache"),
            networkClient = FakeUpdateNetworkClient(Result.failure(IOException("unused"))),
            apkInstaller = fakeInstaller,
            apkVerifier = FakeApkVerifier(ApkVerificationResult.Invalid("署名が一致しません。", isSignatureMismatch = true)),
            scope = this,
            ioDispatcher = dispatcher,
        )

        coordinator.startUpdate(candidate)
        advanceUntilIdle()

        assertEquals(0, fakeInstaller.installCalls)
        val err = coordinator.state.value as AppUpdateState.Error
        assertTrue(err.isForce)
        assertNull(err.retryCandidate)
        assertEquals("https://github.com/minetan1229/miswolf/releases/tag/v0.2.0", err.manualDownloadUrl)
    }

    @Test
    fun coordinator_duplicateStartUpdateWhileActiveSession_doesNotInvokeInstallerTwice() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sha = "3".repeat(64)
        val candidate = UpdateCandidate(
            tagName = "v0.2.0",
            versionName = "0.2.0",
            baseVersionCode = 2,
            apkFileName = "miswolf-v0.2.0-arm64-v8a.apk",
            apkDownloadUrl = APK_URL,
            expectedSha256 = sha,
            expectedSizeBytes = 4L,
            releaseNotes = "",
            isForceUpdate = false,
        )
        val fakeInstaller = FakeApkInstaller(canInstall = true)
        val coordinator = AppUpdateCoordinator(
            installedVersion = InstalledAppVersion("0.1.0", 1),
            supportedAbis = listOf("arm64-v8a"),
            cacheRootDir = tempFolder.newFolder("cache"),
            networkClient = FakeUpdateNetworkClient(Result.failure(IOException("unused"))),
            apkInstaller = fakeInstaller,
            apkVerifier = FakeApkVerifier(ApkVerificationResult.Valid),
            scope = this,
            ioDispatcher = dispatcher,
        )

        coordinator.startUpdate(candidate)
        advanceUntilIdle()
        assertEquals(1, fakeInstaller.installCalls)
        assertTrue(coordinator.state.value is AppUpdateState.Installing)
        val token = fakeInstaller.lastSessionToken!!

        // Duplicate tap while Installing must be ignored.
        coordinator.startUpdate(candidate)
        advanceUntilIdle()
        assertEquals(1, fakeInstaller.installCalls)

        // Duplicate tap while AwaitingUserConfirmation must also be ignored.
        coordinator.onInstallCallback(
            sessionToken = token,
            status = PackageInstaller.STATUS_PENDING_USER_ACTION,
            statusMessage = "",
            confirmIntent = Intent("test.confirm"),
        )
        assertTrue(coordinator.state.value is AppUpdateState.AwaitingUserConfirmation)
        coordinator.startUpdate(candidate)
        advanceUntilIdle()
        assertEquals(1, fakeInstaller.installCalls)
    }

    private fun forceRelease(sha: String): GitHubReleaseDto = GitHubReleaseDto(
        tagName = "v0.2.0",
        body = "[FORCE_UPDATE]",
        assets = listOf(
            GitHubAssetDto(
                name = "miswolf-v0.2.0-arm64-v8a.apk",
                browserDownloadUrl = APK_URL,
                size = 4L,
            ),
            GitHubAssetDto(
                name = "SHA256SUMS.txt",
                browserDownloadUrl = SHA_URL,
                size = 128L,
            ),
        ),
    )

    private class FakeUpdateNetworkClient(
        private val releaseResult: Result<GitHubReleaseDto>,
        private val textAssets: Map<String, String> = emptyMap(),
    ) : UpdateNetworkClient {
        override suspend fun fetchLatestRelease(owner: String, repo: String): GitHubReleaseDto =
            releaseResult.getOrThrow()

        override suspend fun fetchTextAsset(downloadUrl: String): String =
            textAssets[downloadUrl] ?: throw IOException("Not found: $downloadUrl")

        override suspend fun downloadVerifiedApk(
            downloadUrl: String,
            destinationFile: File,
            expectedSha256: String,
            expectedSizeBytes: Long,
            onProgress: (Int?) -> Unit,
        ): File {
            destinationFile.parentFile?.mkdirs()
            destinationFile.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
            onProgress(100)
            return destinationFile
        }
    }

    private class FakeApkInstaller(
        var canInstall: Boolean,
    ) : ApkInstaller {
        var installCalls: Int = 0
        var lastSessionToken: String? = null

        override fun canRequestPackageInstalls(): Boolean = canInstall

        override fun installApk(apkFile: File, sessionToken: String): Result<Int> {
            installCalls += 1
            lastSessionToken = sessionToken
            return Result.success(installCalls)
        }

        override fun createInstallPermissionSettingsIntent(): Intent = Intent("test.settings")
    }

    private class FakeApkVerifier(
        private val result: ApkVerificationResult,
    ) : ApkVerifier {
        override fun verifyDownloadedApk(apkFile: File): ApkVerificationResult = result
    }

    companion object {
        private const val APK_URL =
            "https://github.com/minetan1229/miswolf/releases/download/v0.2.0/miswolf-v0.2.0-arm64-v8a.apk"
        private const val SHA_URL =
            "https://github.com/minetan1229/miswolf/releases/download/v0.2.0/SHA256SUMS.txt"
    }
}
