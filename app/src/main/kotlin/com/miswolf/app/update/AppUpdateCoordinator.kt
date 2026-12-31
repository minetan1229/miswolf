package com.miswolf.app.update

import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

class AppUpdateCoordinator(
    private val installedVersion: InstalledAppVersion,
    private val supportedAbis: List<String>,
    private val cacheRootDir: File,
    private val networkClient: UpdateNetworkClient,
    private val apkInstaller: ApkInstaller,
    private val apkVerifier: ApkVerifier,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val repoOwner: String = DEFAULT_REPO_OWNER,
    private val repoName: String = DEFAULT_REPO_NAME,
    private val isBusyWithAudio: () -> Boolean = { false },
) {
    private val json = Json {
        ignoreUnknownKeys = true
    }
    private val opMutex = Mutex()
    private val stateLock = Any()
    private val startupChecked = AtomicBoolean(false)

    private var inFlightCheck: Deferred<UpdateCheckResult>? = null
    private var activeSessionToken: String? = null
    private var activeCandidate: UpdateCandidate? = null
    private var pendingConfirmIntent: Intent? = null
    private var autoLaunchedConfirmToken: String? = null
    private var deferredForceCandidate: UpdateCandidate? = null

    private val _state = MutableStateFlow<AppUpdateState>(AppUpdateState.Idle)
    val state: StateFlow<AppUpdateState> = _state.asStateFlow()

    val currentVersionName: String
        get() = installedVersion.versionName

    fun checkOnStartupOnce() {
        if (!startupChecked.compareAndSet(false, true)) return
        scope.launch {
            val result = getOrStartReleaseCheck()
            opMutex.withLock {
                if (_state.value.isForceBlocking) return@withLock
                when (result) {
                    is UpdateCheckResult.Available -> {
                        if (result.candidate.isForceUpdate) {
                            beginInstallLocked(result.candidate)
                        }
                    }

                    // Offline or non-force failures are intentionally ignored at startup.
                    UpdateCheckResult.UpToDate,
                    is UpdateCheckResult.Failed,
                    -> Unit
                }
            }
        }
    }

    fun checkManually() {
        scope.launch {
            val accepted = synchronized(stateLock) {
                val current = _state.value
                if (isManualCheckBlocked(current) || current is AppUpdateState.Checking) {
                    false
                } else {
                    _state.value = AppUpdateState.Checking(isManual = true)
                    true
                }
            }
            if (!accepted) return@launch

            val result = getOrStartReleaseCheck()
            opMutex.withLock {
                val blocked = synchronized(stateLock) { isManualCheckBlocked(_state.value) }
                if (blocked) return@withLock
                when (result) {
                    UpdateCheckResult.UpToDate -> {
                        _state.value = AppUpdateState.UpToDate(installedVersion.versionName)
                    }

                    is UpdateCheckResult.Available -> {
                        if (result.candidate.isForceUpdate) {
                            beginInstallLocked(result.candidate)
                        } else {
                            _state.value = AppUpdateState.Available(result.candidate)
                        }
                    }

                    is UpdateCheckResult.Failed -> {
                        _state.value = AppUpdateState.Error(
                            message = result.reason,
                            isForce = false,
                            retryCandidate = null,
                        )
                    }
                }
            }
        }
    }

    fun startUpdate(candidate: UpdateCandidate) {
        scope.launch {
            opMutex.withLock {
                beginInstallLocked(candidate)
            }
        }
    }

    fun dismissOptionalUpdate() {
        synchronized(stateLock) {
            val current = _state.value
            if (current.isForceBlocking) return
            if (current is AppUpdateState.Available ||
                current is AppUpdateState.UpToDate ||
                current is AppUpdateState.Error
            ) {
                pendingConfirmIntent = null
                autoLaunchedConfirmToken = null
                _state.value = AppUpdateState.Idle
            }
        }
    }

    fun onHostResumed() {
        val resumeCandidate = synchronized(stateLock) {
            val current = _state.value
            when {
                current is AppUpdateState.NeedsInstallPermission && apkInstaller.canRequestPackageInstalls() ->
                    current.candidate
                deferredForceCandidate != null && !isBusyWithAudio() -> {
                    val pending = deferredForceCandidate
                    deferredForceCandidate = null
                    pending
                }
                else -> null
            }
        }
        if (resumeCandidate != null) {
            startUpdate(resumeCandidate)
        }
    }

    fun onAudioBecameIdle() {
        val pending = synchronized(stateLock) {
            val candidate = deferredForceCandidate
            if (candidate != null && !isBusyWithAudio()) {
                deferredForceCandidate = null
                candidate
            } else {
                null
            }
        }
        if (pending != null) {
            startUpdate(pending)
        }
    }

    fun createInstallPermissionIntent(): Intent = apkInstaller.createInstallPermissionSettingsIntent()

    fun takeAutoLaunchConfirmIntent(): Intent? = synchronized(stateLock) {
        val token = activeSessionToken ?: return null
        if (autoLaunchedConfirmToken == token) return null
        val intent = pendingConfirmIntent ?: return null
        autoLaunchedConfirmToken = token
        intent
    }

    fun peekPendingConfirmIntent(): Intent? = synchronized(stateLock) { pendingConfirmIntent }

    internal fun onInstallCallback(
        sessionToken: String,
        status: Int,
        statusMessage: String,
        confirmIntent: Intent?,
    ) {
        val shouldCleanupCache: Boolean
        synchronized(stateLock) {
            val expectedToken = activeSessionToken ?: return
            if (sessionToken.isEmpty() || sessionToken != expectedToken) {
                return
            }
            val candidate = activeCandidate ?: return

            when (status) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    pendingConfirmIntent = confirmIntent
                    _state.value = AppUpdateState.AwaitingUserConfirmation(candidate)
                    shouldCleanupCache = false
                }

                PackageInstaller.STATUS_SUCCESS -> {
                    clearActiveSessionLocked()
                    _state.value = AppUpdateState.Idle
                    shouldCleanupCache = true
                }

                PackageInstaller.STATUS_FAILURE_ABORTED -> {
                    clearActiveSessionLocked()
                    if (candidate.isForceUpdate) {
                        _state.value = AppUpdateState.Error(
                            message = "必須アップデートのインストールがキャンセルされました。再試行してください。",
                            isForce = true,
                            retryCandidate = candidate,
                        )
                    } else {
                        _state.value = AppUpdateState.Available(candidate)
                    }
                    shouldCleanupCache = false
                }

                PackageInstaller.STATUS_FAILURE_CONFLICT -> {
                    clearActiveSessionLocked()
                    _state.value = AppUpdateState.Error(
                        message = "署名が一致しないため上書き更新できません。GitHub Releases から手動で再インストールしてください。",
                        isForce = candidate.isForceUpdate,
                        retryCandidate = null,
                        manualDownloadUrl = releaseTagUrl(candidate.tagName),
                    )
                    shouldCleanupCache = true
                }

                PackageInstaller.STATUS_FAILURE_STORAGE -> {
                    clearActiveSessionLocked()
                    _state.value = AppUpdateState.Error(
                        message = "端末の空き容量が不足しているため更新できません。空き容量を確保してから再試行してください。",
                        isForce = candidate.isForceUpdate,
                        retryCandidate = candidate,
                    )
                    shouldCleanupCache = true
                }

                else -> {
                    clearActiveSessionLocked()
                    val detail = statusMessage.ifBlank { "code=$status" }
                    _state.value = AppUpdateState.Error(
                        message = "アップデートのインストールに失敗しました（$detail）。",
                        isForce = candidate.isForceUpdate,
                        retryCandidate = candidate,
                    )
                    shouldCleanupCache = true
                }
            }
        }
        if (shouldCleanupCache) {
            scope.launch(ioDispatcher) {
                deletePendingApkFile()
            }
        }
    }

    private suspend fun getOrStartReleaseCheck(): UpdateCheckResult {
        val deferred = synchronized(stateLock) {
            val existing = inFlightCheck
            if (existing != null && existing.isActive) {
                existing
            } else {
                var created: Deferred<UpdateCheckResult>? = null
                val next = scope.async(ioDispatcher) {
                    try {
                        fetchAndEvaluateRelease()
                    } finally {
                        synchronized(stateLock) {
                            if (inFlightCheck === created) {
                                inFlightCheck = null
                            }
                        }
                    }
                }
                created = next
                inFlightCheck = next
                next
            }
        }
        return deferred.await()
    }

    private suspend fun beginInstallLocked(candidate: UpdateCandidate) {
        val hasActiveSession = synchronized(stateLock) {
            activeSessionToken != null ||
                _state.value is AppUpdateState.Installing ||
                _state.value is AppUpdateState.AwaitingUserConfirmation
        }
        if (hasActiveSession) return

        if (isBusyWithAudio()) {
            synchronized(stateLock) {
                if (candidate.isForceUpdate) {
                    // Defer force update until audio finishes so the user can stop recording/separation.
                    deferredForceCandidate = candidate
                }
                _state.value = AppUpdateState.Error(
                    message = "録音または音源分離の実行中は更新できません。終了後に自動で再開または再試行できます。",
                    isForce = false,
                    retryCandidate = candidate,
                )
            }
            return
        }

        if (!apkInstaller.canRequestPackageInstalls()) {
            synchronized(stateLock) {
                activeSessionToken = null
                pendingConfirmIntent = null
                autoLaunchedConfirmToken = null
                activeCandidate = candidate
                _state.value = AppUpdateState.NeedsInstallPermission(candidate)
            }
            return
        }

        synchronized(stateLock) {
            activeSessionToken = null
            activeCandidate = candidate
            pendingConfirmIntent = null
            autoLaunchedConfirmToken = null
            deferredForceCandidate = null
            _state.value = AppUpdateState.Downloading(candidate = candidate, progressPercent = 0)
        }

        val apkFile = pendingApkFile()
        val hasValidCachedApk = withContext(ioDispatcher) {
            isCachedApkValid(apkFile, candidate)
        }

        val downloadedFile = if (hasValidCachedApk) {
            apkFile
        } else {
            try {
                withContext(ioDispatcher) {
                    networkClient.downloadVerifiedApk(
                        downloadUrl = candidate.apkDownloadUrl,
                        destinationFile = apkFile,
                        expectedSha256 = candidate.expectedSha256,
                        expectedSizeBytes = candidate.expectedSizeBytes,
                        onProgress = { pct ->
                            _state.value = AppUpdateState.Downloading(
                                candidate = candidate,
                                progressPercent = pct,
                            )
                        },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApkIntegrityException) {
                _state.value = AppUpdateState.Error(
                    message = e.message ?: "APK の改ざん検証に失敗しました。",
                    isForce = candidate.isForceUpdate,
                    retryCandidate = candidate,
                )
                return
            } catch (_: IOException) {
                _state.value = AppUpdateState.Error(
                    message = "APK のダウンロードに失敗しました。通信環境を確認して再試行してください。",
                    isForce = candidate.isForceUpdate,
                    retryCandidate = candidate,
                )
                return
            } catch (e: Exception) {
                _state.value = AppUpdateState.Error(
                    message = e.message ?: "APK の取得中に予期しないエラーが発生しました。",
                    isForce = candidate.isForceUpdate,
                    retryCandidate = candidate,
                )
                return
            }
        }

        _state.value = AppUpdateState.Verifying(candidate)
        val verification = withContext(ioDispatcher) {
            apkVerifier.verifyDownloadedApk(downloadedFile)
        }
        if (verification is ApkVerificationResult.Invalid) {
            withContext(ioDispatcher) { deletePendingApkFile() }
            _state.value = AppUpdateState.Error(
                message = verification.reason,
                isForce = candidate.isForceUpdate,
                retryCandidate = if (verification.isSignatureMismatch) null else candidate,
                manualDownloadUrl = if (verification.isSignatureMismatch) releaseTagUrl(candidate.tagName) else null,
            )
            return
        }

        val token = UUID.randomUUID().toString()
        synchronized(stateLock) {
            activeSessionToken = token
            _state.value = AppUpdateState.Installing(candidate)
        }

        val installResult = withContext(ioDispatcher) {
            apkInstaller.installApk(downloadedFile, sessionToken = token)
        }
        installResult.onFailure { err ->
            synchronized(stateLock) {
                activeSessionToken = null
                _state.value = AppUpdateState.Error(
                    message = err.message ?: "インストーラの起動に失敗しました。",
                    isForce = candidate.isForceUpdate,
                    retryCandidate = candidate,
                )
            }
        }
    }

    private suspend fun fetchAndEvaluateRelease(): UpdateCheckResult = withContext(ioDispatcher) {
        val release = try {
            networkClient.fetchLatestRelease(repoOwner, repoName)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            return@withContext UpdateCheckResult.Failed(
                reason = "最新バージョンの確認に失敗しました（オフラインまたは通信エラー）。",
                isNetworkError = true,
            )
        } catch (_: Exception) {
            return@withContext UpdateCheckResult.Failed(
                reason = "リリース情報の解析に失敗しました。",
                isNetworkError = false,
            )
        }

        if (release.draft || release.prerelease) {
            return@withContext UpdateCheckResult.UpToDate
        }

        val manifestAsset = release.assets.firstOrNull {
            it.name.equals(UpdateReleaseParser.MANIFEST_ASSET_NAME, ignoreCase = true)
        }
        if (manifestAsset != null) {
            if (!UpdateReleaseParser.isAllowedHttpsUrl(manifestAsset.browserDownloadUrl)) {
                return@withContext UpdateCheckResult.Failed(
                    reason = "マニフェスト URL が許可されたホスト外です。",
                    isNetworkError = false,
                )
            }
            val manifest = try {
                val raw = networkClient.fetchTextAsset(manifestAsset.browserDownloadUrl)
                json.decodeFromString(UpdateManifestDto.serializer(), raw)
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                return@withContext UpdateCheckResult.Failed(
                    reason = "更新マニフェストの取得に失敗しました。",
                    isNetworkError = true,
                )
            } catch (_: Exception) {
                return@withContext UpdateCheckResult.Failed(
                    reason = "更新マニフェストの解析に失敗しました。",
                    isNetworkError = false,
                )
            }
            return@withContext UpdateReleaseParser.evaluateFromManifest(
                installed = installedVersion,
                release = release,
                manifest = manifest,
                supportedAbis = supportedAbis,
            )
        }

        val shaAsset = release.assets.firstOrNull {
            it.name.equals(UpdateReleaseParser.SHA256SUMS_ASSET_NAME, ignoreCase = true)
        }
        val sha256Map = if (shaAsset != null) {
            if (!UpdateReleaseParser.isAllowedHttpsUrl(shaAsset.browserDownloadUrl)) {
                return@withContext UpdateCheckResult.Failed(
                    reason = "チェックサム URL が許可されたホスト外です。",
                    isNetworkError = false,
                )
            }
            try {
                UpdateReleaseParser.parseSha256Sums(
                    networkClient.fetchTextAsset(shaAsset.browserDownloadUrl),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                return@withContext UpdateCheckResult.Failed(
                    reason = "チェックサムファイルの取得に失敗しました。",
                    isNetworkError = true,
                )
            } catch (_: Exception) {
                return@withContext UpdateCheckResult.Failed(
                    reason = "チェックサムファイルの解析に失敗しました。",
                    isNetworkError = false,
                )
            }
        } else {
            emptyMap()
        }

        UpdateReleaseParser.evaluateFromGitHubRelease(
            installed = installedVersion,
            release = release,
            sha256Map = sha256Map,
            supportedAbis = supportedAbis,
        )
    }

    private fun clearActiveSessionLocked() {
        activeSessionToken = null
        activeCandidate = null
        pendingConfirmIntent = null
        autoLaunchedConfirmToken = null
    }

    private fun releaseTagUrl(tagName: String): String =
        "https://github.com/$repoOwner/$repoName/releases/tag/${Uri.encode(tagName.trim())}"

    private fun pendingApkFile(): File =
        File(File(cacheRootDir, UPDATE_CACHE_DIR_NAME), PENDING_APK_FILE_NAME)

    private fun deletePendingApkFile() {
        val file = pendingApkFile()
        if (file.exists()) {
            file.delete()
        }
    }

    private fun isCachedApkValid(file: File, candidate: UpdateCandidate): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        if (candidate.expectedSizeBytes > 0L && file.length() != candidate.expectedSizeBytes) {
            return false
        }
        val expected = candidate.expectedSha256.trim().lowercase(Locale.ROOT)
        val actual = runCatching { computeSha256Hex(file) }.getOrNull() ?: return false
        return actual == expected
    }

    private fun computeSha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { String.format(Locale.ROOT, "%02x", it) }
    }

    private fun isManualCheckBlocked(state: AppUpdateState): Boolean =
        state.isForceBlocking ||
            isInstallInProgress(state) ||
            state is AppUpdateState.NeedsInstallPermission ||
            state is AppUpdateState.AwaitingUserConfirmation

    private fun isInstallInProgress(state: AppUpdateState): Boolean = when (state) {
        is AppUpdateState.Downloading,
        is AppUpdateState.Verifying,
        is AppUpdateState.Installing,
        -> true

        else -> false
    }

    companion object {
        const val DEFAULT_REPO_OWNER = "minetan1229"
        const val DEFAULT_REPO_NAME = "miswolf"
        const val UPDATE_CACHE_DIR_NAME = "miswolf_updates"
        const val PENDING_APK_FILE_NAME = "pending_update.apk"
    }
}
