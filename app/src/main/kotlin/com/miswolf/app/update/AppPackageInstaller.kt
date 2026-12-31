package com.miswolf.app.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.miswolf.app.MiswolfApplication
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors

sealed interface ApkVerificationResult {
    data object Valid : ApkVerificationResult
    data class Invalid(val reason: String, val isSignatureMismatch: Boolean = false) : ApkVerificationResult
}

interface ApkVerifier {
    fun verifyDownloadedApk(apkFile: File): ApkVerificationResult
}

interface ApkInstaller {
    fun canRequestPackageInstalls(): Boolean
    fun installApk(apkFile: File, sessionToken: String): Result<Int>
    fun createInstallPermissionSettingsIntent(): Intent
}

class AndroidApkVerifier(
    private val context: Context,
) : ApkVerifier {

    override fun verifyDownloadedApk(apkFile: File): ApkVerificationResult {
        if (!apkFile.isFile || apkFile.length() <= 0L) {
            return ApkVerificationResult.Invalid("検証対象の APK ファイルが存在しません。")
        }

        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val archiveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
        } ?: return ApkVerificationResult.Invalid("APK パッケージ情報の解析に失敗しました。")

        if (archiveInfo.packageName != context.packageName) {
            return ApkVerificationResult.Invalid("APK のパッケージ名が miswolf と一致しません。")
        }

        val installedInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, flags)
            }
        }.getOrNull() ?: return ApkVerificationResult.Invalid("現在のアプリ情報の取得に失敗しました。")

        if (archiveInfo.longVersionCode <= installedInfo.longVersionCode) {
            return ApkVerificationResult.Invalid("APK のバージョンコードが現在のアプリ以下です。")
        }

        if (!isSigningCompatible(installedInfo.signingInfo, archiveInfo.signingInfo)) {
            return ApkVerificationResult.Invalid(
                reason = "署名が一致しないため上書き更新できません。GitHub Releases から手動で再インストールしてください。",
                isSignatureMismatch = true,
            )
        }

        return ApkVerificationResult.Valid
    }

    private fun isSigningCompatible(installed: SigningInfo?, archive: SigningInfo?): Boolean {
        if (installed == null || archive == null) return false
        val installedCurrent = sha256Set(installed.apkContentsSigners)
        val archiveCurrent = sha256Set(archive.apkContentsSigners)
        if (installedCurrent.isEmpty() || archiveCurrent.isEmpty()) return false

        // Multiple signers require exact signer-set equality per Android PackageManager rules.
        if (installed.hasMultipleSigners() || archive.hasMultipleSigners()) {
            return installedCurrent == archiveCurrent
        }
        if (installedCurrent == archiveCurrent) {
            return true
        }
        // Single-signer key rotation: installed current signer must appear in archive lineage.
        val archiveHistory = sha256Set(archive.signingCertificateHistory)
        return installedCurrent.all { it in archiveHistory }
    }

    private fun sha256Set(signatures: Array<Signature>?): Set<String> {
        if (signatures == null || signatures.isEmpty()) return emptySet()
        val digest = MessageDigest.getInstance("SHA-256")
        return signatures.map { sig ->
            digest.reset()
            digest.digest(sig.toByteArray()).joinToString("") { byte ->
                String.format(Locale.ROOT, "%02x", byte)
            }
        }.toSet()
    }
}

class AndroidApkInstaller(
    private val context: Context,
) : ApkInstaller {

    override fun canRequestPackageInstalls(): Boolean {
        return context.packageManager.canRequestPackageInstalls()
    }

    override fun installApk(apkFile: File, sessionToken: String): Result<Int> = runCatching {
        if (!apkFile.isFile || apkFile.length() <= 0L) {
            throw IOException("インストール対象の APK ファイルが存在しません。")
        }

        val packageInstaller = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apkFile.length())
            // Android 12+ allows silent self-updates when UPDATE_PACKAGES_WITHOUT_USER_ACTION is declared.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                setRequestUpdateOwnership(true)
            }
        }

        val sessionId = packageInstaller.createSession(params)
        var committed = false
        try {
            packageInstaller.openSession(sessionId).use { session ->
                FileInputStream(apkFile).use { input ->
                    session.openWrite(SESSION_ENTRY_NAME, 0L, apkFile.length()).use { output ->
                        val buffer = ByteArray(IO_BUFFER_BYTES)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                        }
                        session.fsync(output)
                    }
                }

                // Explicit Intent is required on Android 14+ when combining with FLAG_MUTABLE.
                val callbackIntent = Intent(context, UpdateInstallResultReceiver::class.java).apply {
                    action = UpdateInstallResultReceiver.ACTION_INSTALL_RESULT
                    putExtra(UpdateInstallResultReceiver.EXTRA_SESSION_TOKEN, sessionToken)
                }
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val pendingIntent = PendingIntent.getBroadcast(
                    context,
                    sessionId,
                    callbackIntent,
                    flags,
                )
                session.commit(pendingIntent.intentSender)
                committed = true
            }
        } finally {
            if (!committed) {
                runCatching { packageInstaller.abandonSession(sessionId) }
            }
        }
        sessionId
    }

    override fun createInstallPermissionSettingsIntent(): Intent {
        return Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        )
    }

    companion object {
        private const val SESSION_ENTRY_NAME = "miswolf_update.apk"
        private const val IO_BUFFER_BYTES = 64 * 1024
    }
}

class UpdateInstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_INSTALL_RESULT) return
        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS,
            PackageInstaller.STATUS_FAILURE,
        )
        val statusMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        val sessionToken = intent.getStringExtra(EXTRA_SESSION_TOKEN).orEmpty()
        val confirmIntent = extractConfirmIntent(intent)

        val coordinator = MiswolfApplication.containerFrom(context).updateCoordinator
        coordinator.onInstallCallback(
            sessionToken = sessionToken,
            status = status,
            statusMessage = statusMessage,
            confirmIntent = confirmIntent,
        )
    }

    private fun extractConfirmIntent(intent: Intent): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }
    }

    companion object {
        const val ACTION_INSTALL_RESULT = "com.miswolf.app.action.UPDATE_INSTALL_RESULT"
        const val EXTRA_SESSION_TOKEN = "com.miswolf.app.extra.SESSION_TOKEN"
    }
}

class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pendingResult = goAsync()
        val updateDir = File(context.cacheDir, AppUpdateCoordinator.UPDATE_CACHE_DIR_NAME)
        CLEANUP_EXECUTOR.execute {
            try {
                runCatching {
                    if (updateDir.exists()) {
                        updateDir.deleteRecursively()
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private val CLEANUP_EXECUTOR = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "miswolf-update-cleanup").apply { isDaemon = true }
        }
    }
}
