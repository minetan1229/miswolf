package com.miswolf.domain.diagnosis

import com.miswolf.domain.contracts.ParamValue
import java.math.BigDecimal

enum class ParamKind {
    STR,
    NUM,
    INT_VAL,
    BOOL,
}

data class MessageTemplateSpec(
    val messageKey: String,
    val group: String,
    val paramSpecs: Map<String, ParamKind>,
    val signedPositiveParams: Set<String>,
    val templateJa: String,
)

object MessageKeyCatalog {
    private val PLACEHOLDER_REGEX = Regex("""\{([a-zA-Z0-9_]+)\}""")

    val entries: Map<String, MessageTemplateSpec> = linkedMapOf(
        "issue.voc_strain_high" to MessageTemplateSpec(
            messageKey = "issue.voc_strain_high",
            group = "priority",
            paramSpecs = linkedMapOf(
                "note_name" to ParamKind.STR,
                "stability_drop_pct" to ParamKind.NUM,
            ),
            signedPositiveParams = emptySet(),
            templateJa = "高音域（{note_name} 付近）で波形揺らぎとピッチ不安定（{stability_drop_pct}%）を観測。喉に痛みや嗄れがある場合は休憩を優先してください。",
        ),
        "issue.voc_falsetto_push" to MessageTemplateSpec(
            messageKey = "issue.voc_falsetto_push",
            group = "priority",
            paramSpecs = linkedMapOf(
                "note_name" to ParamKind.STR,
                "duration_sec" to ParamKind.NUM,
            ),
            signedPositiveParams = emptySet(),
            templateJa = "裏声域（{note_name} 付近）で倍音明瞭度の低下と不安定化を観測（{duration_sec}秒）。喉に違和感がある場合は無理をせず休憩してください。",
        ),
        "issue.pit_landing_unstable" to MessageTemplateSpec(
            messageKey = "issue.pit_landing_unstable",
            group = "priority",
            paramSpecs = linkedMapOf(
                "error_cent" to ParamKind.NUM,
                "phrase_count" to ParamKind.INT_VAL,
            ),
            signedPositiveParams = emptySet(),
            templateJa = "音の入り（アタック 100ms）で目標から平均 {error_cent} cent のズレを {phrase_count}箇所 で観測。",
        ),
        "issue.rhy_high_variance" to MessageTemplateSpec(
            messageKey = "issue.rhy_high_variance",
            group = "priority",
            paramSpecs = linkedMapOf(
                "rhythm_sd_ms" to ParamKind.NUM,
            ),
            signedPositiveParams = emptySet(),
            templateJa = "母音核のリズムばらつきが大きめ（標準偏差 {rhythm_sd_ms} ms）。拍の着地点を一定に揃えると安定します。",
        ),
        "issue.pit_high_flat" to MessageTemplateSpec(
            messageKey = "issue.pit_high_flat",
            group = "priority",
            paramSpecs = linkedMapOf(
                "note_name" to ParamKind.STR,
                "median_error_cent" to ParamKind.NUM,
                "phrase_count" to ParamKind.INT_VAL,
            ),
            signedPositiveParams = emptySet(),
            templateJa = "高音域（{note_name} 付近）で音程が平均 {median_error_cent} cent 低めになる傾向を {phrase_count}箇所 で観測。",
        ),
        "issue.pit_tail_drop" to MessageTemplateSpec(
            messageKey = "issue.pit_tail_drop",
            group = "priority",
            paramSpecs = linkedMapOf(
                "tail_ms" to ParamKind.INT_VAL,
                "drop_cent" to ParamKind.NUM,
                "phrase_count" to ParamKind.INT_VAL,
            ),
            signedPositiveParams = emptySet(),
            templateJa = "語尾（末尾 {tail_ms} ms）で平均 {drop_cent} cent の音程低下を {phrase_count}箇所 で観測。",
        ),
        "issue.pit_high_sharp" to MessageTemplateSpec(
            messageKey = "issue.pit_high_sharp",
            group = "priority",
            paramSpecs = linkedMapOf(
                "note_name" to ParamKind.STR,
                "median_error_cent" to ParamKind.NUM,
                "phrase_count" to ParamKind.INT_VAL,
            ),
            signedPositiveParams = setOf("median_error_cent"),
            templateJa = "高音域（{note_name} 付近）で音程が平均 {median_error_cent} cent 高めになる傾向を {phrase_count}箇所 で観測。",
        ),
        "issue.voc_falsetto_airy" to MessageTemplateSpec(
            messageKey = "issue.voc_falsetto_airy",
            group = "priority",
            paramSpecs = linkedMapOf(
                "rms_delta_db" to ParamKind.NUM,
            ),
            signedPositiveParams = emptySet(),
            templateJa = "裏声域で息成分が増え音量が中音域比 {rms_delta_db} dB 低下しています。",
        ),
        "issue.dyn_flat_contrast" to MessageTemplateSpec(
            messageKey = "issue.dyn_flat_contrast",
            group = "priority",
            paramSpecs = linkedMapOf(
                "dynamics_range_db" to ParamKind.NUM,
            ),
            signedPositiveParams = emptySet(),
            templateJa = "曲全体の強弱幅が {dynamics_range_db} dB と平坦です。サビと A メロの音圧差をつけると輪郭が出ます。",
        ),
        "issue.pro_core_muddy" to MessageTemplateSpec(
            messageKey = "issue.pro_core_muddy",
            group = "priority",
            paramSpecs = linkedMapOf(
                "core_delta_db" to ParamKind.NUM,
            ),
            signedPositiveParams = emptySet(),
            templateJa = "2.5–4kHz の声の芯が基準比 {core_delta_db} dB 低下しています。",
        ),
        "timbre.groove_laidback" to MessageTemplateSpec(
            messageKey = "timbre.groove_laidback",
            group = "timbre",
            paramSpecs = linkedMapOf(
                "rhythm_mean_ms" to ParamKind.NUM,
                "rhythm_sd_ms" to ParamKind.NUM,
            ),
            signedPositiveParams = setOf("rhythm_mean_ms"),
            templateJa = "平均 {rhythm_mean_ms} ms で一貫した後ノリ（ばらつき {rhythm_sd_ms} ms）。個性としてそのまま残すか、任意でオンビート寄りへ調整できます。",
        ),
        "timbre.groove_ahead" to MessageTemplateSpec(
            messageKey = "timbre.groove_ahead",
            group = "timbre",
            paramSpecs = linkedMapOf(
                "rhythm_mean_ms" to ParamKind.NUM,
                "rhythm_sd_ms" to ParamKind.NUM,
            ),
            signedPositiveParams = emptySet(),
            templateJa = "平均 {rhythm_mean_ms} ms で一貫した前ノリ（ばらつき {rhythm_sd_ms} ms）。個性としてそのまま残すか、任意でオンビート寄りへ調整できます。",
        ),
        "timbre.husky_stable" to MessageTemplateSpec(
            messageKey = "timbre.husky_stable",
            group = "timbre",
            paramSpecs = linkedMapOf(
                "stability_score" to ParamKind.NUM,
                "hnr_delta_db" to ParamKind.NUM,
            ),
            signedPositiveParams = emptySet(),
            templateJa = "音程安定（{stability_score}）を保ったままハスキー寄りの倍音構成（基準比 {hnr_delta_db} dB）です。声質として残すか、任意でクリア寄りに調整できます。",
        ),
        "timbre.centroid_lift" to MessageTemplateSpec(
            messageKey = "timbre.centroid_lift",
            group = "timbre",
            paramSpecs = linkedMapOf(
                "centroid_delta_hz" to ParamKind.NUM,
            ),
            signedPositiveParams = setOf("centroid_delta_hz"),
            templateJa = "明るめの声色傾向（重心 {centroid_delta_hz} Hz）です。個性として残すか、任意で落ち着いた響きへ調整できます。",
        ),
        "timbre.core_soft" to MessageTemplateSpec(
            messageKey = "timbre.core_soft",
            group = "timbre",
            paramSpecs = linkedMapOf(
                "core_delta_db" to ParamKind.NUM,
            ),
            signedPositiveParams = emptySet(),
            templateJa = "2.5–4kHz 帯が柔らかめの響き（基準比 {core_delta_db} dB）です。柔らかな声質として残すか、任意で芯を強める調整ができます。",
        ),
        "timbre.falsetto_airy_opt" to MessageTemplateSpec(
            messageKey = "timbre.falsetto_airy_opt",
            group = "timbre",
            paramSpecs = linkedMapOf(
                "rms_delta_db" to ParamKind.NUM,
            ),
            signedPositiveParams = emptySet(),
            templateJa = "高音・裏声域が息混じりの柔らかな響き（中音域比 {rms_delta_db} dB）です。繊細な表現として残すか、任意で輪郭を強められます。",
        ),
        "advice.ref_vibrato_tail" to MessageTemplateSpec(
            messageKey = "advice.ref_vibrato_tail",
            group = "advice",
            paramSpecs = linkedMapOf(
                "note_name" to ParamKind.STR,
                "ref_rate_hz" to ParamKind.NUM,
                "ref_extent_cent" to ParamKind.NUM,
            ),
            signedPositiveParams = emptySet(),
            templateJa = "任意ヒント（加点対象外）: 原曲は {note_name} 付近でビブラート（{ref_rate_hz} Hz / ±{ref_extent_cent} cent）を使用。真似したい場合は語尾から試せます。",
        ),
        "advice.ref_scoop_onset" to MessageTemplateSpec(
            messageKey = "advice.ref_scoop_onset",
            group = "advice",
            paramSpecs = linkedMapOf(
                "note_name" to ParamKind.STR,
                "ref_depth_cent" to ParamKind.NUM,
            ),
            signedPositiveParams = setOf("ref_depth_cent"),
            templateJa = "任意ヒント（加点対象外）: 原曲は {note_name} の入りでしゃくり（{ref_depth_cent} cent）を使用。ストレートでも問題なく、ニュアンスを寄せたい時だけ試せます。",
        ),
        "suppress.strain_root_cause" to MessageTemplateSpec(
            messageKey = "suppress.strain_root_cause",
            group = "suppress",
            paramSpecs = linkedMapOf(
                "primary_rule_id" to ParamKind.STR,
            ),
            signedPositiveParams = emptySet(),
            templateJa = "高音域の発声不安定（{primary_rule_id}）が一次要因のため、副次の音程/声色所見を統合しました。",
        ),
    )

    fun extractPlaceholders(template: String): Set<String> {
        val placeholders = LinkedHashSet<String>()
        for (match in PLACEHOLDER_REGEX.findAll(template)) {
            placeholders.add(match.groupValues[1])
        }
        return placeholders
    }

    fun validateParams(messageKey: String, params: Map<String, ParamValue>): List<String> {
        val spec = entries[messageKey]
            ?: return listOf("Unknown message_key: $messageKey")
        val errors = ArrayList<String>()

        for ((key, expectedKind) in spec.paramSpecs) {
            val actual = params[key]
            if (actual == null) {
                errors.add("Missing param '$key' for message_key '$messageKey'")
                continue
            }
            val actualKind = kindOf(actual)
            if (actualKind != expectedKind) {
                errors.add(
                    "Type mismatch for param '$key' in '$messageKey': expected $expectedKind, got $actualKind"
                )
            }
        }
        for (key in params.keys) {
            if (key !in spec.paramSpecs) {
                errors.add("Unexpected param '$key' for message_key '$messageKey'")
            }
        }
        return errors
    }

    fun format(messageKey: String, params: Map<String, ParamValue>): String {
        val spec = entries[messageKey]
            ?: throw IllegalArgumentException("Unknown message_key: $messageKey")
        val errors = validateParams(messageKey, params)
        require(errors.isEmpty()) { errors.joinToString("; ") }

        return PLACEHOLDER_REGEX.replace(spec.templateJa) { match ->
            val key = match.groupValues[1]
            val value = params.getValue(key)
            val useSignedPositive = key in spec.signedPositiveParams
            formatParamValue(value, useSignedPositive)
        }
    }

    private fun kindOf(value: ParamValue): ParamKind = when (value) {
        is ParamValue.Str -> ParamKind.STR
        is ParamValue.Num -> ParamKind.NUM
        is ParamValue.IntVal -> ParamKind.INT_VAL
        is ParamValue.Bool -> ParamKind.BOOL
    }

    private fun formatParamValue(value: ParamValue, signedPositive: Boolean): String = when (value) {
        is ParamValue.Str -> value.value
        is ParamValue.IntVal -> value.value.toString()
        is ParamValue.Bool -> value.value.toString()
        is ParamValue.Num -> {
            if (!value.value.isFinite()) {
                "0"
            } else {
                val normalized = if (value.value == 0.0) 0.0 else value.value
                val body = BigDecimal.valueOf(normalized).stripTrailingZeros().toPlainString()
                if (signedPositive && normalized > 0.0 && !body.startsWith("+")) {
                    "+$body"
                } else {
                    body
                }
            }
        }
    }
}
