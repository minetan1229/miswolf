package com.miswolf.app.ui.components

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.miswolf.app.ui.theme.MiswolfTokens

/**
 * Factual rationale / settings redirect dialog for runtime `RECORD_AUDIO` permission.
 */
@Composable
fun RecordAudioPermissionDialog(
    permanentlyDenied: Boolean,
    onRequestAgain: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        title = {
            Text(
                text = "マイク権限が必要です",
                style = typography.section,
                color = colors.ink,
            )
        },
        text = {
            Text(
                text = if (permanentlyDenied) {
                    "歌唱の録音と音程計測にはマイク権限が必要です。端末のアプリ設定からマイクを許可してください。"
                } else {
                    "歌唱の録音とリアルタイム音程計測を行うために、マイクへのアクセスを許可してください。音声は端末内のみで処理されます。"
                },
                style = typography.body,
                color = colors.inkMuted,
            )
        },
        confirmButton = {
            TextButton(
                onClick = if (permanentlyDenied) onOpenAppSettings else onRequestAgain,
            ) {
                Text(
                    text = if (permanentlyDenied) "設定を開く" else "許可する",
                    style = typography.sub,
                    color = colors.accent,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = "キャンセル",
                    style = typography.sub,
                    color = colors.inkMuted,
                )
            }
        },
    )
}

fun openAppPermissionSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    ).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
}
