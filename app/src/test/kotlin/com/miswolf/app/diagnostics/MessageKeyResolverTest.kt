package com.miswolf.app.diagnostics

import com.miswolf.app.nativebridge.MwStatus
import com.miswolf.domain.contracts.ParamValue
import com.miswolf.domain.contracts.Tier0RejectReason
import com.miswolf.domain.diagnosis.MessageKeyCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pure-Kotlin JVM unit tests for [MessageKeyResolver] and [DiagnosticRingLogger]
 * per DD-6 §6 and §7. Zero `android.*` / `androidx.*` dependencies.
 */
class MessageKeyResolverTest {

    private fun isEmojiCodepoint(cp: Int): Boolean =
        cp == 0x200D ||
            cp == 0x20E3 ||
            cp == 0xFE0F ||
            cp == 0x2934 ||
            cp == 0x2935 ||
            cp in 0x2300..0x23FF ||
            cp in 0x2600..0x27BF ||
            cp in 0x2B00..0x2BFF ||
            cp in 0x1F000..0x1FAFF

    private fun loadBannedFlatteryWords(): List<String> {
        val candidates = listOf(
            File("config/lint/banned_flattery_words.txt"),
            File("../config/lint/banned_flattery_words.txt"),
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate config/lint/banned_flattery_words.txt from ${File(".").absolutePath}")
        return file.readLines(Charsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
    }

    private fun assertNoFlatteryOrEmoji(label: String, text: String, bannedWords: List<String>) {
        for (word in bannedWords) {
            assertFalse("$label contained banned flattery word '$word': $text", text.contains(word))
        }
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            assertFalse(
                "$label contained Unicode emoji U+${cp.toString(16).uppercase()}: $text",
                isEmojiCodepoint(cp),
            )
            i += Character.charCount(cp)
        }
    }

    private fun sampleParamsForAll19Keys(): Map<String, Map<String, ParamValue>> = linkedMapOf(
        "issue.voc_strain_high" to mapOf(
            "note_name" to ParamValue.Str("A4"),
            "stability_drop_pct" to ParamValue.Num(23.45),
        ),
        "issue.voc_falsetto_push" to mapOf(
            "note_name" to ParamValue.Str("E5"),
            "duration_sec" to ParamValue.Num(1.235),
        ),
        "issue.pit_landing_unstable" to mapOf(
            "error_cent" to ParamValue.Num(42.16),
            "phrase_count" to ParamValue.IntVal(3),
        ),
        "issue.rhy_high_variance" to mapOf(
            "rhythm_sd_ms" to ParamValue.Num(38.94),
        ),
        "issue.pit_high_flat" to mapOf(
            "note_name" to ParamValue.Str("G4"),
            "median_error_cent" to ParamValue.Num(-28.75),
            "phrase_count" to ParamValue.IntVal(2),
        ),
        "issue.pit_tail_drop" to mapOf(
            "tail_ms" to ParamValue.IntVal(150),
            "drop_cent" to ParamValue.Num(31.25),
            "phrase_count" to ParamValue.IntVal(4),
        ),
        "issue.pit_high_sharp" to mapOf(
            "note_name" to ParamValue.Str("B4"),
            "median_error_cent" to ParamValue.Num(19.55),
            "phrase_count" to ParamValue.IntVal(2),
        ),
        "issue.voc_falsetto_airy" to mapOf(
            "rms_delta_db" to ParamValue.Num(-6.45),
        ),
        "issue.dyn_flat_contrast" to mapOf(
            "dynamics_range_db" to ParamValue.Num(4.35),
        ),
        "issue.pro_core_muddy" to mapOf(
            "core_delta_db" to ParamValue.Num(-5.25),
        ),
        "timbre.groove_laidback" to mapOf(
            "rhythm_mean_ms" to ParamValue.Num(24.35),
            "rhythm_sd_ms" to ParamValue.Num(8.15),
        ),
        "timbre.groove_ahead" to mapOf(
            "rhythm_mean_ms" to ParamValue.Num(-18.65),
            "rhythm_sd_ms" to ParamValue.Num(7.44),
        ),
        "timbre.husky_stable" to mapOf(
            "stability_score" to ParamValue.Num(84.25),
            "hnr_delta_db" to ParamValue.Num(-3.75),
        ),
        "timbre.centroid_lift" to mapOf(
            "centroid_delta_hz" to ParamValue.Num(312.65),
        ),
        "timbre.core_soft" to mapOf(
            "core_delta_db" to ParamValue.Num(-4.05),
        ),
        "timbre.falsetto_airy_opt" to mapOf(
            "rms_delta_db" to ParamValue.Num(-5.55),
        ),
        "advice.ref_vibrato_tail" to mapOf(
            "note_name" to ParamValue.Str("C5"),
            "ref_rate_hz" to ParamValue.Num(5.45),
            "ref_extent_cent" to ParamValue.Num(45.24),
        ),
        "advice.ref_scoop_onset" to mapOf(
            "note_name" to ParamValue.Str("D4"),
            "ref_depth_cent" to ParamValue.Num(60.05),
        ),
        "suppress.strain_root_cause" to mapOf(
            "primary_rule_id" to ParamValue.Str("VOC_STRAIN_HIGH"),
        ),
    )

    @Test
    fun resolvesAll19MessageKeysCleanly() {
        val logger = DiagnosticRingLogger()
        val resolver = MessageKeyResolver(logger)
        val samples = sampleParamsForAll19Keys()

        assertEquals(19, MessageKeyCatalog.entries.size)
        assertEquals(MessageKeyCatalog.entries.keys, samples.keys)

        for ((key, params) in samples) {
            val resolved = resolver.resolve(key, params)
            assertTrue("Resolved message for $key must not be blank", resolved.isNotBlank())
            assertFalse("Unresolved placeholder left in $key: $resolved", resolved.contains('{'))
            assertFalse("Unresolved placeholder left in $key: $resolved", resolved.contains('}'))
            assertFalse("Duplicate plus sign in $key: $resolved", resolved.contains("++"))
            assertFalse("Conflicting plus-minus sign in $key: $resolved", resolved.contains("+-"))
        }

        assertEquals(0, logger.size())

        // Spot-check exact HALF_UP formatting values
        assertTrue(
            resolver.resolve("issue.voc_strain_high", samples.getValue("issue.voc_strain_high"))
                .contains("23.5%"),
        )
        assertTrue(
            resolver.resolve("issue.voc_falsetto_push", samples.getValue("issue.voc_falsetto_push"))
                .contains("1.24秒"),
        )
        assertTrue(
            resolver.resolve("issue.pit_high_sharp", samples.getValue("issue.pit_high_sharp"))
                .contains("+19.6 cent"),
        )
    }

    @Test
    fun durationSecUses2DecimalsAndOthersUse1DecimalHalfUp() {
        val resolver = MessageKeyResolver(DiagnosticRingLogger())

        // duration_sec -> 2 decimals, HALF_UP
        assertEquals("1.24", resolver.formatNumber("duration_sec", 1.235, signedPositive = false))
        assertEquals("0.01", resolver.formatNumber("duration_sec", 0.005, signedPositive = false))
        assertEquals("2.00", resolver.formatNumber("duration_sec", 2.0, signedPositive = false))
        assertEquals("+1.50", resolver.formatNumber("duration_sec", 1.5, signedPositive = true))

        // other params -> 1 decimal, HALF_UP
        assertEquals("1.3", resolver.formatNumber("error_cent", 1.25, signedPositive = false))
        assertEquals("1.2", resolver.formatNumber("error_cent", 1.24, signedPositive = false))
        assertEquals("-1.3", resolver.formatNumber("median_error_cent", -1.25, signedPositive = true))
        assertEquals("+1.3", resolver.formatNumber("median_error_cent", 1.25, signedPositive = true))
    }

    @Test
    fun negativeZeroNormalizesToPositiveZero() {
        val resolver = MessageKeyResolver(DiagnosticRingLogger())

        assertEquals("0.0", resolver.formatNumber("error_cent", -0.0, signedPositive = false))
        assertEquals("0.0", resolver.formatNumber("error_cent", -0.0, signedPositive = true))
        assertEquals("0.0", resolver.formatNumber("error_cent", -0.04, signedPositive = false))
        assertEquals("0.0", resolver.formatNumber("error_cent", -0.04, signedPositive = true))
        assertEquals("0.00", resolver.formatNumber("duration_sec", -0.0, signedPositive = false))
        assertEquals("0.00", resolver.formatNumber("duration_sec", -0.004, signedPositive = true))

        val rendered = resolver.resolve(
            "issue.pit_high_sharp",
            mapOf(
                "note_name" to ParamValue.Str("A4"),
                "median_error_cent" to ParamValue.Num(-0.04),
                "phrase_count" to ParamValue.IntVal(1),
            ),
        )
        assertFalse("Must never render -0.0: $rendered", rendered.contains("-0.0"))
        assertTrue("Expected normalized 0.0 cent: $rendered", rendered.contains("0.0 cent"))
    }

    @Test
    fun singleSourcePlusSignFormattingNeverProducesDoubleSign() {
        val resolver = MessageKeyResolver(DiagnosticRingLogger())

        val positiveSharp = resolver.resolve(
            "issue.pit_high_sharp",
            mapOf(
                "note_name" to ParamValue.Str("C5"),
                "median_error_cent" to ParamValue.Num(15.2),
                "phrase_count" to ParamValue.IntVal(2),
            ),
        )
        assertTrue(positiveSharp.contains("+15.2 cent"))
        assertFalse(positiveSharp.contains("++"))

        val negativeSharp = resolver.resolve(
            "issue.pit_high_sharp",
            mapOf(
                "note_name" to ParamValue.Str("C5"),
                "median_error_cent" to ParamValue.Num(-15.2),
                "phrase_count" to ParamValue.IntVal(2),
            ),
        )
        assertTrue(negativeSharp.contains("-15.2 cent"))
        assertFalse(negativeSharp.contains("+-"))

        val laidbackPositive = resolver.resolve(
            "timbre.groove_laidback",
            mapOf(
                "rhythm_mean_ms" to ParamValue.Num(22.0),
                "rhythm_sd_ms" to ParamValue.Num(5.0),
            ),
        )
        assertTrue(laidbackPositive.contains("+22.0 ms"))
        assertFalse(laidbackPositive.contains("++"))
    }

    @Test
    fun invalidInputsNeverThrowAndLogWarning() {
        val logger = DiagnosticRingLogger()
        val resolver = MessageKeyResolver(logger)

        // Unknown key
        val unknown = resolver.resolve("unknown.key", emptyMap())
        assertTrue(unknown.isNotBlank())
        assertEquals(1, logger.size())

        // Missing param
        val missing = resolver.resolve(
            "issue.rhy_high_variance",
            emptyMap(),
        )
        assertTrue(missing.isNotBlank())
        assertEquals(2, logger.size())

        // Type mismatch
        val mismatch = resolver.resolve(
            "issue.rhy_high_variance",
            mapOf("rhythm_sd_ms" to ParamValue.Str("not-a-number")),
        )
        assertTrue(mismatch.isNotBlank())
        assertEquals(3, logger.size())

        // Non-finite numbers: ParamValue.Num enforces finiteness at construction, and
        // MessageKeyResolver.formatNumber returns null without throwing.
        assertNull(resolver.formatNumber("rhythm_sd_ms", Double.NaN, signedPositive = false))
        assertNull(resolver.formatNumber("rhythm_sd_ms", Double.POSITIVE_INFINITY, signedPositive = false))
        assertNull(resolver.formatNumber("rhythm_sd_ms", Double.NEGATIVE_INFINITY, signedPositive = false))

        var nonFiniteRejected = false
        try {
            ParamValue.Num(Double.NaN)
        } catch (_: IllegalArgumentException) {
            nonFiniteRejected = true
        }
        assertTrue("ParamValue.Num must reject NaN", nonFiniteRejected)

        // All fallback messages should be identical Japanese non-blank strings
        assertEquals(unknown, missing)
        assertEquals(missing, mismatch)

        val entries = logger.snapshot()
        assertEquals(3, entries.size)
        assertTrue(entries.all { it.level == DiagnosticLevel.WARN })
    }

    @Test
    fun all16RuleIdsMapToExpectedIllustrationAndGuideCopy() {
        val logger = DiagnosticRingLogger()
        val resolver = MessageKeyResolver(logger)

        val expectedIllustrations = linkedMapOf(
            "VOC_STRAIN_HIGH" to IllustrationId.VOCAL_REST,
            "VOC_FALSETTO_PUSH" to IllustrationId.VOCAL_REST,
            "PIT_LANDING_UNSTABLE" to IllustrationId.PITCH_LANDING,
            "PIT_HIGH_FLAT" to IllustrationId.PITCH_REGISTER,
            "PIT_HIGH_SHARP" to IllustrationId.PITCH_REGISTER,
            "PIT_TAIL_DROP" to IllustrationId.TAIL_SUSTAIN,
            "RHY_HIGH_VARIANCE" to IllustrationId.RHYTHM_POCKET,
            "OPT_GROOVE_LAIDBACK" to IllustrationId.RHYTHM_POCKET,
            "OPT_GROOVE_AHEAD" to IllustrationId.RHYTHM_POCKET,
            "DYN_FLAT_CONTRAST" to IllustrationId.DYNAMICS_CORE,
            "PRO_CORE_MUDDY" to IllustrationId.DYNAMICS_CORE,
            "VOC_FALSETTO_AIRY" to IllustrationId.DYNAMICS_CORE,
            "OPT_HUSKY_TIMBRE" to IllustrationId.DYNAMICS_CORE,
            "OPT_CENTROID_LIFT" to IllustrationId.DYNAMICS_CORE,
            "ADV_REF_VIBRATO" to IllustrationId.EXPRESSION_NUANCE,
            "ADV_REF_SCOOP" to IllustrationId.EXPRESSION_NUANCE,
        )

        assertEquals(16, expectedIllustrations.size)

        for ((ruleId, expectedIllus) in expectedIllustrations) {
            assertEquals("Illustration mismatch for $ruleId", expectedIllus, resolver.illustrationForRule(ruleId))
            val guide = resolver.guideCopyForRule(ruleId)
            assertTrue("Title blank for $ruleId", guide.title.isNotBlank())
            assertTrue("NextAction blank for $ruleId", guide.nextAction.isNotBlank())
            if (expectedIllus == IllustrationId.VOCAL_REST) {
                assertTrue("Expected isVocalSafety=true for $ruleId", guide.isVocalSafety)
                assertNotNull("Expected safetyGuide for $ruleId", guide.safetyGuide)
                assertTrue(guide.safetyGuide!!.isNotBlank())
            } else {
                assertFalse("Expected isVocalSafety=false for $ruleId", guide.isVocalSafety)
                assertNull("Expected safetyGuide=null for $ruleId", guide.safetyGuide)
            }
        }

        assertEquals(0, logger.size())
    }

    @Test
    fun noBannedFlatteryWordsOrEmojisAcrossAllCopy() {
        val bannedWords = loadBannedFlatteryWords()
        assertTrue("banned_flattery_words.txt should not be empty", bannedWords.isNotEmpty())

        val resolver = MessageKeyResolver(DiagnosticRingLogger())

        // 1. All 19 resolved templates
        for ((key, params) in sampleParamsForAll19Keys()) {
            assertNoFlatteryOrEmoji("template:$key", resolver.resolve(key, params), bannedWords)
        }

        // 2. All 16 rule guide copies
        val ruleIds = listOf(
            "VOC_STRAIN_HIGH", "VOC_FALSETTO_PUSH", "PIT_LANDING_UNSTABLE",
            "PIT_HIGH_FLAT", "PIT_HIGH_SHARP", "PIT_TAIL_DROP",
            "RHY_HIGH_VARIANCE", "OPT_GROOVE_LAIDBACK", "OPT_GROOVE_AHEAD",
            "DYN_FLAT_CONTRAST", "PRO_CORE_MUDDY", "VOC_FALSETTO_AIRY",
            "OPT_HUSKY_TIMBRE", "OPT_CENTROID_LIFT", "ADV_REF_VIBRATO", "ADV_REF_SCOOP",
        )
        for (ruleId in ruleIds) {
            val guide = resolver.guideCopyForRule(ruleId)
            assertNoFlatteryOrEmoji("guide.title:$ruleId", guide.title, bannedWords)
            assertNoFlatteryOrEmoji("guide.nextAction:$ruleId", guide.nextAction, bannedWords)
            guide.safetyGuide?.let {
                assertNoFlatteryOrEmoji("guide.safetyGuide:$ruleId", it, bannedWords)
            }
        }

        // 3. Status hints
        val statusCodes = listOf(
            MwStatus.OK,
            MwStatus.ERR_INVALID_ARG,
            MwStatus.ERR_INVALID_STATE,
            MwStatus.ERR_BUFFER_TOO_SMALL,
            MwStatus.ERR_SONG_TOO_LONG,
            MwStatus.ERR_CANCELLED,
            MwStatus.ERR_AUDIO_OPEN_FAILED,
            MwStatus.ERR_AUDIO_DISCONNECTED,
            MwStatus.ERR_AUDIO_FOCUS_LOST,
            MwStatus.ERR_AUDIO_ZERO_SILENCE,
            MwStatus.ERR_CALIBRATION_LOW_SNR,
            MwStatus.ERR_CRC_MISMATCH,
            MwStatus.ERR_VERSION_MISMATCH,
            MwStatus.ERR_FORMAT_CORRUPT,
            MwStatus.ERR_NON_FINITE_DETECTED,
            MwStatus.ERR_IO_FAILED,
            MwStatus.ERR_DISK_FULL,
            MwStatus.ERR_INTERNAL,
            -999,
        )
        for (code in statusCodes) {
            assertNoFlatteryOrEmoji("status:$code", resolver.recoveryHintForStatus(code), bannedWords)
        }

        // 4. Tier-0 reject messages
        for (reason in Tier0RejectReason.entries) {
            val (title, hint) = resolver.rejectGuidanceForReason(reason)
            assertNoFlatteryOrEmoji("reject.title:${reason.name}", title, bannedWords)
            assertNoFlatteryOrEmoji("reject.hint:${reason.name}", hint, bannedWords)
        }
    }

    @Test
    fun diagnosticRingLoggerWrapsAroundAtCapacity256() {
        val logger = DiagnosticRingLogger()
        assertEquals(256, logger.capacity)

        val total = 300
        for (i in 1..total) {
            logger.info("TestTag", "msg-$i")
        }

        assertEquals(256, logger.size())
        assertEquals(total.toLong(), logger.totalWritten())

        val snapshot = logger.snapshot()
        assertEquals(256, snapshot.size)
        // Oldest retained should be seq 45 (300 - 256 + 1)
        assertEquals(45L, snapshot.first().seq)
        assertEquals("msg-45", snapshot.first().message)
        // Newest retained should be seq 300
        assertEquals(300L, snapshot.last().seq)
        assertEquals("msg-300", snapshot.last().message)

        // Verify strictly increasing seq order
        for (idx in 1 until snapshot.size) {
            assertEquals(snapshot[idx - 1].seq + 1L, snapshot[idx].seq)
        }

        logger.clear()
        assertEquals(0, logger.size())
        assertTrue(logger.snapshot().isEmpty())
    }
}
