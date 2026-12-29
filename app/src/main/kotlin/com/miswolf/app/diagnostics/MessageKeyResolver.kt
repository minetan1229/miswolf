package com.miswolf.app.diagnostics

import com.miswolf.app.nativebridge.MwStatus
import com.miswolf.domain.contracts.ParamValue
import com.miswolf.domain.contracts.Tier0RejectReason
import com.miswolf.domain.diagnosis.MessageKeyCatalog
import com.miswolf.domain.diagnosis.ParamKind
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/**
 * 7 illustration IDs corresponding 1:1 with `app/src/main/res/drawable/illus_*.xml` (DD-6 §5).
 */
enum class IllustrationId {
    VOCAL_REST,
    PITCH_LANDING,
    PITCH_REGISTER,
    TAIL_SUSTAIN,
    RHYTHM_POCKET,
    DYNAMICS_CORE,
    EXPRESSION_NUANCE,
}

/**
 * Factual correction guide copy displayed inside `CorrectionDetailSheet`.
 */
data class CorrectionGuideCopy(
    val title: String,
    val safetyGuide: String?,
    val nextAction: String,
    val isVocalSafety: Boolean,
)

/**
 * Resolves all 19 DD-4 §7 Japanese `message_key` templates safely without throwing.
 *
 * Numeric formatting uses `BigDecimal.setScale(scale, RoundingMode.HALF_UP)` with `Locale.ROOT`:
 * - `duration_sec`: scale 2
 * - all other `ParamValue.Num`: scale 1
 * - `-0.0` (before or after rounding) is normalized to `0.0` / `0.00`.
 * - `+` signs are controlled from a single source to avoid `++` / `+-`.
 */
class MessageKeyResolver(
    private val logger: DiagnosticRingLogger = DiagnosticRingLogger.shared,
) {
    fun resolve(messageKey: String, params: Map<String, ParamValue>): String {
        return try {
            val spec = MessageKeyCatalog.entries[messageKey]
            if (spec == null) {
                logger.warn(TAG, "Unknown message_key: $messageKey")
                return FALLBACK_MESSAGE
            }

            val errors = MessageKeyCatalog.validateParams(messageKey, params)
            if (errors.isNotEmpty()) {
                logger.warn(TAG, "Invalid params for $messageKey: ${errors.joinToString("; ")}")
                return FALLBACK_MESSAGE
            }

            val renderedValues = HashMap<String, String>(spec.paramSpecs.size)
            for ((key, expectedKind) in spec.paramSpecs) {
                val value = params[key]
                if (value == null) {
                    logger.warn(TAG, "Missing param '$key' for $messageKey")
                    return FALLBACK_MESSAGE
                }
                val formatted = formatParam(
                    paramKey = key,
                    value = value,
                    expectedKind = expectedKind,
                    signedPositive = key in spec.signedPositiveParams,
                ) ?: run {
                    logger.warn(TAG, "Failed to format param '$key' for $messageKey")
                    return FALLBACK_MESSAGE
                }
                renderedValues[key] = formatted
            }

            PLACEHOLDER_REGEX.replace(spec.templateJa) { match ->
                val key = match.groupValues[1]
                renderedValues[key] ?: ""
            }.replace("++", "+").replace("+-", "-")
        } catch (t: Throwable) {
            logger.error(TAG, "Unexpected resolver error for $messageKey: ${t.javaClass.simpleName}")
            FALLBACK_MESSAGE
        }
    }

    /**
     * Format a finite numeric value using `BigDecimal.setScale(scale, RoundingMode.HALF_UP)` + `Locale.ROOT`.
     * Returns `null` if [raw] is non-finite (`NaN` / `Infinity`).
     */
    internal fun formatNumber(
        paramKey: String,
        raw: Double,
        signedPositive: Boolean,
    ): String? {
        if (!raw.isFinite()) {
            return null
        }
        val scale = if (paramKey == PARAM_DURATION_SEC) SCALE_DURATION_SEC else SCALE_DEFAULT
        val normalized = if (raw == 0.0) 0.0 else raw
        val rounded = BigDecimal.valueOf(normalized).setScale(scale, RoundingMode.HALF_UP)
        val zeroNormalized = if (rounded.compareTo(BigDecimal.ZERO) == 0) {
            BigDecimal.ZERO.setScale(scale, RoundingMode.HALF_UP)
        } else {
            rounded
        }
        val plain = zeroNormalized.toPlainString()
        return when {
            zeroNormalized.signum() == 0 -> plain.removePrefix("-").removePrefix("+")
            signedPositive && zeroNormalized.signum() > 0 && !plain.startsWith("+") -> "+$plain"
            else -> plain
        }
    }

    private fun formatParam(
        paramKey: String,
        value: ParamValue,
        expectedKind: ParamKind,
        signedPositive: Boolean,
    ): String? = when (expectedKind) {
        ParamKind.STR -> (value as? ParamValue.Str)?.value
        ParamKind.INT_VAL -> (value as? ParamValue.IntVal)?.value?.toString()
        ParamKind.BOOL -> (value as? ParamValue.Bool)?.value?.toString()
        ParamKind.NUM -> {
            val num = value as? ParamValue.Num ?: return null
            formatNumber(paramKey, num.value, signedPositive)
        }
    }

    /**
     * Maps all 16 diagnosis rule IDs to the 7 16:9 VectorDrawable illustrations (DD-6 §5).
     */
    fun illustrationForRule(ruleId: String): IllustrationId = when (ruleId) {
        "VOC_STRAIN_HIGH",
        "VOC_FALSETTO_PUSH",
        -> IllustrationId.VOCAL_REST

        "PIT_LANDING_UNSTABLE" -> IllustrationId.PITCH_LANDING

        "PIT_HIGH_FLAT",
        "PIT_HIGH_SHARP",
        -> IllustrationId.PITCH_REGISTER

        "PIT_TAIL_DROP" -> IllustrationId.TAIL_SUSTAIN

        "RHY_HIGH_VARIANCE",
        "OPT_GROOVE_LAIDBACK",
        "OPT_GROOVE_AHEAD",
        -> IllustrationId.RHYTHM_POCKET

        "DYN_FLAT_CONTRAST",
        "PRO_CORE_MUDDY",
        "VOC_FALSETTO_AIRY",
        "OPT_HUSKY_TIMBRE",
        "OPT_CENTROID_LIFT",
        -> IllustrationId.DYNAMICS_CORE

        "ADV_REF_VIBRATO",
        "ADV_REF_SCOOP",
        -> IllustrationId.EXPRESSION_NUANCE

        else -> {
            logger.warn(TAG, "Unknown rule_id for illustration: $ruleId")
            IllustrationId.DYNAMICS_CORE
        }
    }

    /**
     * Returns factual, non-flattering correction guide copy for all 16 rules.
     */
    fun guideCopyForRule(ruleId: String): CorrectionGuideCopy = when (ruleId) {
        "VOC_STRAIN_HIGH" -> CorrectionGuideCopy(
            title = "高音域の発声負荷",
            safetyGuide = "喉の痛み・嗄れ・締め付けがある場合は練習を中止し、休息と水分補給を優先してください。",
            nextAction = "キーを半音〜2音下げて、楽に出る音量で該当フレーズを1回確認します。",
            isVocalSafety = true,
        )

        "VOC_FALSETTO_PUSH" -> CorrectionGuideCopy(
            title = "裏声域の押し出し負荷",
            safetyGuide = "裏声域で息が通りにくい・喉に違和感がある場合は無理に張らず休憩してください。",
            nextAction = "音量を半分に下げ、ハミングで同じ音高を短く確認します。",
            isVocalSafety = true,
        )

        "PIT_LANDING_UNSTABLE" -> CorrectionGuideCopy(
            title = "音の入りの着地ブレ",
            safetyGuide = null,
            nextAction = "最初の1音を小さく出し、頭の中で目標音を鳴らしてから入る練習を1回行います。",
            isVocalSafety = false,
        )

        "PIT_HIGH_FLAT" -> CorrectionGuideCopy(
            title = "高音域の低め傾向",
            safetyGuide = null,
            nextAction = "該当フレーズの直前で息を軽く吸い直し、音高の狙いをわずかに上に置きます。",
            isVocalSafety = false,
        )

        "PIT_HIGH_SHARP" -> CorrectionGuideCopy(
            title = "高音域の高め傾向",
            safetyGuide = null,
            nextAction = "顎と肩の力を抜き、音量を少し落として目標バーの中央へ合わせます。",
            isVocalSafety = false,
        )

        "PIT_TAIL_DROP" -> CorrectionGuideCopy(
            title = "語尾の音程低下",
            safetyGuide = null,
            nextAction = "語尾の最後の拍まで息の流れを一定に保つ意識で同じ箇所を再計測します。",
            isVocalSafety = false,
        )

        "RHY_HIGH_VARIANCE" -> CorrectionGuideCopy(
            title = "リズムのばらつき",
            safetyGuide = null,
            nextAction = "拍の頭に合わせて母音の発音位置を揃えるため、テンポを気にせず区間で再確認します。",
            isVocalSafety = false,
        )

        "DYN_FLAT_CONTRAST" -> CorrectionGuideCopy(
            title = "強弱幅の平坦さ",
            safetyGuide = null,
            nextAction = "Aメロを弱めに抑え、サビだけ音量を1段上げる対比で通して歌います。",
            isVocalSafety = false,
        )

        "PRO_CORE_MUDDY" -> CorrectionGuideCopy(
            title = "声の芯の低下（2.5–4kHz）",
            safetyGuide = null,
            nextAction = "口角を軽く上げて母音を明瞭に発音し、マイクとの距離を一定に保ちます。",
            isVocalSafety = false,
        )

        "VOC_FALSETTO_AIRY" -> CorrectionGuideCopy(
            title = "裏声域の息成分増加",
            safetyGuide = null,
            nextAction = "無理に強くせず、中音域から裏声へ移る直前の息の量を一定にします。",
            isVocalSafety = false,
        )

        "OPT_GROOVE_LAIDBACK" -> CorrectionGuideCopy(
            title = "一貫した後ノリの調整（任意）",
            safetyGuide = null,
            nextAction = "個性として残せます。オンビートへ寄せる場合は拍の直前で子音を準備します。",
            isVocalSafety = false,
        )

        "OPT_GROOVE_AHEAD" -> CorrectionGuideCopy(
            title = "一貫した前ノリの調整（任意）",
            safetyGuide = null,
            nextAction = "個性として残せます。オンビートへ寄せる場合は拍を聞いてから母音を置きます。",
            isVocalSafety = false,
        )

        "OPT_HUSKY_TIMBRE" -> CorrectionGuideCopy(
            title = "ハスキー寄りの声質（任意）",
            safetyGuide = null,
            nextAction = "声質として残せます。クリア寄りにする場合は息の押し出しを減らして発声します。",
            isVocalSafety = false,
        )

        "OPT_CENTROID_LIFT" -> CorrectionGuideCopy(
            title = "明るめの声色傾向（任意）",
            safetyGuide = null,
            nextAction = "個性として残せます。落ち着いた響きにする場合は口の縦開きを少し増やします。",
            isVocalSafety = false,
        )

        "ADV_REF_VIBRATO" -> CorrectionGuideCopy(
            title = "原曲ビブラートの参考（任意・加点外）",
            safetyGuide = null,
            nextAction = "ストレートのままでも問題ありません。試す場合は語尾を少し伸ばした後に揺らします。",
            isVocalSafety = false,
        )

        "ADV_REF_SCOOP" -> CorrectionGuideCopy(
            title = "原曲しゃくりの参考（任意・加点外）",
            safetyGuide = null,
            nextAction = "ストレートのままでも問題ありません。試す場合は低い音から短く滑り上がります。",
            isVocalSafety = false,
        )

        else -> {
            logger.warn(TAG, "Unknown rule_id for guide copy: $ruleId")
            CorrectionGuideCopy(
                title = "計測所見のガイド",
                safetyGuide = null,
                nextAction = "該当箇所を短い区間で再計測し、変化を確認してください。",
                isVocalSafety = false,
            )
        }
    }

    /**
     * Maps DD-1 §4.2 `mw_status_t` codes to factual recovery guidance.
     */
    fun recoveryHintForStatus(statusCode: Int): String = when (statusCode) {
        MwStatus.OK -> "処理は正常に完了しました。"
        MwStatus.ERR_INVALID_ARG -> "入力パラメータが不正です。設定を見直して再試行してください。"
        MwStatus.ERR_INVALID_STATE -> "現在の状態では実行できません。画面を戻って再試行してください。"
        MwStatus.ERR_BUFFER_TOO_SMALL -> "内部バッファ容量が不足しました。アプリを再起動して再試行してください。"
        MwStatus.ERR_SONG_TOO_LONG -> "曲の長さが上限（10分）を超えています。別の音源を選択してください。"
        MwStatus.ERR_CANCELLED -> "処理をキャンセルしました。"
        MwStatus.ERR_BUSY -> "別の音声処理が実行中です。完了後に再試行してください。"
        MwStatus.ERR_AUDIO_OPEN_FAILED -> "マイクまたは出力デバイスを開けませんでした。権限と接続を確認してください。"
        MwStatus.ERR_AUDIO_DISCONNECTED -> "オーディオデバイスが切断されました。接続を確認してから再試行してください。"
        MwStatus.ERR_AUDIO_FOCUS_LOST -> "他アプリの音声割り込みにより停止しました。再開する場合は再録音してください。"
        MwStatus.ERR_AUDIO_ZERO_SILENCE -> "無音が継続しました。マイクのミュート状態と入力位置を確認してください。"
        MwStatus.ERR_CALIBRATION_LOW_SNR -> "遅延の自動計測ができませんでした。手動スライダーで調整してください。"
        MwStatus.ERR_AUDIO_TIMEOUT -> "音声デバイスの応答がタイムアウトしました。接続を確認して再試行してください。"
        MwStatus.ERR_CRC_MISMATCH,
        MwStatus.ERR_VERSION_MISMATCH,
        MwStatus.ERR_FORMAT_CORRUPT,
        -> "解析データの整合性を確認できませんでした。特徴データを再生成してください。"
        MwStatus.ERR_NON_FINITE_DETECTED -> "音声データに異常値を検出しました。静かな環境で再録音してください。"
        MwStatus.ERR_IO_FAILED -> "ファイルの読み書きに失敗しました。空き容量を確認して再試行してください。"
        MwStatus.ERR_OUT_OF_MEMORY -> "メモリが不足しています。他のアプリを閉じて再試行してください。"
        MwStatus.ERR_DISK_FULL -> "ストレージの空き容量が不足しています。一時ファイルを削除して再試行してください。"
        MwStatus.ERR_INTERNAL -> "内部エラーが発生しました。アプリを再起動してから再試行してください。"
        else -> "エラーが発生しました（コード: $statusCode）。再試行してください。"
    }

    /**
     * Maps each `Tier0RejectReason` to `(title, actionHint)`.
     */
    fun rejectGuidanceForReason(reason: Tier0RejectReason): Pair<String, String> = when (reason) {
        Tier0RejectReason.SYS_NON_FINITE ->
            "入力データ異常" to "音声信号に無効な値が混入しました。マイク接続を確認して再録音してください。"

        Tier0RejectReason.SYS_CLIPPING ->
            "音割れを検出" to "入力音量が過大です。マイクから少し離れるか音量を下げて再録音してください。"

        Tier0RejectReason.SYS_DISCONTINUITY_REJECT ->
            "音声の途切れを検出" to "処理落ちまたは接続不安定が発生しました。端末の負荷を下げて再録音してください。"

        Tier0RejectReason.SYS_INSUFFICIENT_VOICED_DATA ->
            "有効な歌唱データが不足" to "有声区間が短すぎます。もう少し長く歌うか、校正で環境ノイズを再計測してください。"
    }

    companion object {
        private const val TAG = "MessageKeyResolver"
        private const val PARAM_DURATION_SEC = "duration_sec"
        private const val SCALE_DEFAULT = 1
        private const val SCALE_DURATION_SEC = 2
        private const val FALLBACK_MESSAGE = "計測所見を表示できませんでした。再読み込みまたは再計測をお試しください。"
        private val PLACEHOLDER_REGEX = Regex("""\{([a-zA-Z0-9_]+)\}""")
    }
}
