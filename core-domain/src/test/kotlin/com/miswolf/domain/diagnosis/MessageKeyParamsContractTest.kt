package com.miswolf.domain.diagnosis

import com.miswolf.domain.contracts.ParamValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageKeyParamsContractTest {
    private val expectedKeys = setOf(
        "issue.voc_strain_high",
        "issue.voc_falsetto_push",
        "issue.pit_landing_unstable",
        "issue.rhy_high_variance",
        "issue.pit_high_flat",
        "issue.pit_tail_drop",
        "issue.pit_high_sharp",
        "issue.voc_falsetto_airy",
        "issue.dyn_flat_contrast",
        "issue.pro_core_muddy",
        "timbre.groove_laidback",
        "timbre.groove_ahead",
        "timbre.husky_stable",
        "timbre.centroid_lift",
        "timbre.core_soft",
        "timbre.falsetto_airy_opt",
        "advice.ref_vibrato_tail",
        "advice.ref_scoop_onset",
        "suppress.strain_root_cause",
    )

    private fun hasEmoji(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val isEmoji = (cp in 0x1F300..0x1FAFF) ||
                (cp in 0x2600..0x27BF) ||
                (cp in 0xFE00..0xFE0F)
            if (isEmoji) return true
            i += Character.charCount(cp)
        }
        return false
    }

    private fun sampleParamsFor(spec: MessageTemplateSpec): Map<String, ParamValue> {
        val params = LinkedHashMap<String, ParamValue>()
        for ((key, kind) in spec.paramSpecs) {
            params[key] = when (kind) {
                ParamKind.STR -> ParamValue.Str("C5")
                ParamKind.NUM -> if (key in spec.signedPositiveParams) {
                    ParamValue.Num(25.5)
                } else {
                    ParamValue.Num(-12.3)
                }
                ParamKind.INT_VAL -> ParamValue.IntVal(3L)
                ParamKind.BOOL -> ParamValue.Bool(true)
            }
        }
        return params
    }

    @Test
    fun all19MessageKeysExist() {
        assertEquals(19, expectedKeys.size)
        assertEquals(expectedKeys, MessageKeyCatalog.entries.keys)
    }

    @Test
    fun everyTemplateMatchesParamSpecsAndFormattingContracts() {
        val japaneseRegex = Regex("""[\u3040-\u30FF\u4E00-\u9FFF]""")
        for ((key, spec) in MessageKeyCatalog.entries) {
            val placeholders = MessageKeyCatalog.extractPlaceholders(spec.templateJa)
            assertEquals("Placeholder mismatch for $key", spec.paramSpecs.keys, placeholders)
            assertFalse("Emoji found in template for $key", hasEmoji(spec.templateJa))
            assertFalse("Hardcoded '+{' found in template for $key", spec.templateJa.contains("+{"))

            val sampleParams = sampleParamsFor(spec)
            val validationErrors = MessageKeyCatalog.validateParams(key, sampleParams)
            assertTrue("Unexpected validation errors for $key: $validationErrors", validationErrors.isEmpty())

            val formatted = MessageKeyCatalog.format(key, sampleParams)
            assertTrue("Formatted string empty for $key", formatted.isNotBlank())
            assertTrue("Formatted string lacks Japanese text for $key: $formatted", japaneseRegex.containsMatchIn(formatted))
            assertFalse("Leftover '{' in formatted text for $key: $formatted", formatted.contains('{'))
            assertFalse("Leftover '}' in formatted text for $key: $formatted", formatted.contains('}'))
            assertFalse("Duplicate '++' in formatted text for $key: $formatted", formatted.contains("++"))
        }
    }

    @Test
    fun signedPositiveParamsRenderSinglePlusSign() {
        val formatted = MessageKeyCatalog.format(
            "issue.pit_high_sharp",
            mapOf(
                "note_name" to ParamValue.Str("A4"),
                "median_error_cent" to ParamValue.Num(38.5),
                "phrase_count" to ParamValue.IntVal(4L),
            ),
        )
        assertTrue(formatted.contains("+38.5 cent"))
        assertFalse(formatted.contains("++"))
    }

    @Test
    fun scratchMemoryBudgetIsUnder500KiB() {
        val scratch = PhraseStatsScratch()
        assertTrue(
            "Expected scratch.estimatedBytes (${scratch.estimatedBytes}) < ${500 * 1024}",
            scratch.estimatedBytes < 500 * 1024,
        )
    }
}
