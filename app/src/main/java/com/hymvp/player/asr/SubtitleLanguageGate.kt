package com.hymvp.player.asr

import java.util.Locale

/**
 * Post-ASR language continuity + noise gate.
 *
 * SenseVoice runs with `language = "auto"` on purpose: films contain mixed
 * Chinese/English/Japanese/Korean dialogue and locking the decoder to one
 * language would break those scenes. The cost is that short or noisy segments
 * occasionally flip the language token (zh <-> ja/ko/en) or hallucinate a few
 * characters from background music.
 *
 * This gate keeps the recognizer unrestricted but filters its output using two
 * independent signals: the language tag reported by the model and the script
 * that was actually decoded. Rules are deliberately conservative so genuine
 * language switches survive:
 *
 *  - empty / punctuation-only / `nospeech` results are dropped;
 *  - text that is physically too dense (or far too sparse) for the audio
 *    duration is dropped;
 *  - the same very short line repeated 3+ times within 8 s is treated as a loop;
 *  - the session language is inferred from script, not only from the model tag;
 *  - once a session language is established, a short result in a different
 *    script (< 4 reading units) is dropped — the classic stray "네" / "はい" /
 *    "the" produced by noise;
 *  - longer results in another language are kept and switch the session language
 *    only after confirmed evidence (a second line or a long monologue), so real
 *    foreign dialogue still works while one hallucinated segment cannot flip it;
 *  - short same-script variants (zh/yue, en/fr, ...) keep the session tag so a
 *    one-word tag flip cannot change the translation source language.
 *
 * Not thread-safe: each recognition pipeline owns one instance and calls it
 * from its single worker thread.
 */
class SubtitleLanguageGate {
    data class Decision(
        val accept: Boolean,
        val text: String,
        val lang: String,
        /** Language inferred from script + model tag before continuity rules. */
        val observedLang: String,
        val reason: String,
    )

    private var dominantLang: String = ""
    private var dominantWeight: Double = 0.0
    private var candidateLang: String = ""
    private var candidateWeight: Double = 0.0
    private var candidateCount: Int = 0

    private var lastRepeatKey: String = ""
    private var lastRepeatAtMs: Long = 0L
    private var repeatCount: Int = 0
    private var hasRepeat: Boolean = false

    /** Current session language, empty until the first accepted utterance. */
    val sessionLang: String get() = dominantLang

    fun reset() {
        dominantLang = ""
        dominantWeight = 0.0
        candidateLang = ""
        candidateWeight = 0.0
        candidateCount = 0
        lastRepeatKey = ""
        lastRepeatAtMs = 0L
        repeatCount = 0
        hasRepeat = false
    }

    /**
     * @param durationMs speech duration of this utterance/segment; <= 0 disables
     *                   the speech-rate plausibility check (streaming partials).
     * @param nowMs monotonic clock used only for repeated-hallucination detection;
     *              pass the media position or elapsedRealtime.
     */
    fun evaluate(
        text: String,
        rawLang: String,
        durationMs: Long = 0L,
        nowMs: Long = 0L,
    ): Decision {
        val clean = cleanText(text)
        val profile = profileOf(clean)
        val raw = normalizeLang(rawLang)
        if (profile.units <= 0.0 || clean.none { it.isLetterOrDigit() }) {
            return Decision(false, clean, "", raw, "no-content")
        }
        if (raw == "nospeech") {
            return Decision(false, clean, "nospeech", "nospeech", "nospeech")
        }
        if (durationMs >= MIN_RATE_DURATION_MS) {
            val seconds = durationMs / 1000.0
            val limit = maxOf(MIN_RATE_UNITS, seconds * MAX_UNITS_PER_SECOND)
            if (profile.units > limit) {
                return Decision(false, clean, "", raw, "rate")
            }
        }
        if (durationMs >= SPARSE_MIN_DURATION_MS) {
            val density = profile.units / (durationMs / 1000.0)
            if (density < MIN_UNITS_PER_SECOND) {
                return Decision(false, clean, "", raw, "sparse")
            }
        }
        if (isRepeatedShortLine(clean, profile.units, nowMs)) {
            return Decision(false, clean, "", raw, "repeat")
        }

        // Pure digits/symbols carry no language signal; keep them under the
        // current session language instead of treating them as a foreign script.
        if (profile.family == ScriptFamily.NONE) {
            val lang = dominantLang.ifEmpty { raw.ifEmpty { "und" } }
            return Decision(true, clean, lang, lang, "numeric")
        }

        val observed = observeLanguage(profile, raw)
        val observedFamily = familyOfLang(observed)
        val dom = dominantLang
        if (dom.isEmpty()) {
            dominantLang = observed
            dominantWeight = profile.units.coerceAtMost(MAX_DOMINANT_WEIGHT)
            candidateLang = ""
            candidateWeight = 0.0
            candidateCount = 0
            return Decision(true, clean, observed, observed, "seed")
        }

        val domFamily = familyOfLang(dom)
        val established = dominantWeight >= ESTABLISHED_WEIGHT

        if (!established && observedFamily != domFamily && profile.units >= RESEED_MIN_UNITS) {
            // The previous language came from one short/noisy line. Let real
            // speech replace that weak seed instead of treating it as foreign.
            dominantLang = observed
            dominantWeight = profile.units.coerceAtMost(MAX_DOMINANT_WEIGHT)
            candidateLang = ""
            candidateWeight = 0.0
            candidateCount = 0
            return Decision(true, clean, observed, observed, "reseed")
        }

        if (observedFamily == domFamily) {
            if (observed == dom) {
                strengthen(profile.units)
                candidateLang = ""
                candidateWeight = 0.0
                candidateCount = 0
                return Decision(true, clean, dom, observed, "same")
            }
            // Same script family, different language tag (zh/yue, en/fr, ...).
            if (profile.units < SHORT_VARIANT_UNITS) {
                if (candidateLang == observed && candidateWeight > 0.0) {
                    accumulateCandidate(observed, profile.units * 0.5)
                    return Decision(true, clean, observed, observed, "variant-candidate")
                }
                strengthen(profile.units)
                return Decision(true, clean, dom, observed, "variant-short")
            }
            strengthen(profile.units * 0.5)
            val switched = accumulateCandidate(observed, profile.units)
            return Decision(true, clean, observed, observed, if (switched) "switch" else "variant")
        }

        // Different script family: this is where stray other-language tokens
        // and noise hallucinations appear.
        if (established && profile.units < DROP_FOREIGN_UNITS) {
            // While a genuine foreign scene is already being confirmed, short
            // lines in that same language are evidence, not stray noise.
            if (candidateLang == observed && candidateWeight > 0.0) {
                accumulateCandidate(observed, profile.units)
                return Decision(true, clean, observed, observed, "foreign-candidate")
            }
            return Decision(false, clean, observed, observed, "foreign-short")
        }
        if (profile.units >= SWITCH_MIN_UNITS) {
            val switched = accumulateCandidate(observed, profile.units)
            return Decision(true, clean, observed, observed, if (switched) "switch" else "foreign")
        }
        // A short but complete foreign phrase above the drop threshold (e.g.
        // "Hello.") stays visible as mixed-language content but must not flip
        // the session language.
        return Decision(true, clean, observed, observed, "foreign-short-kept")
    }

    private fun strengthen(units: Double) {
        dominantWeight = (dominantWeight + units).coerceAtMost(MAX_DOMINANT_WEIGHT)
    }

    private fun accumulateCandidate(lang: String, weight: Double): Boolean {
        if (candidateLang == lang) {
            candidateWeight += weight
            candidateCount++
        } else {
            candidateLang = lang
            candidateWeight = weight
            candidateCount = 1
        }
        // A single moderate foreign line can be a hallucination; require either
        // a second confirming line or an unmistakably long foreign monologue.
        val confirmed = candidateCount >= 2 && candidateWeight >= SWITCH_CONFIRM_WEIGHT
        val overwhelming = candidateWeight >= SWITCH_IMMEDIATE_UNITS
        if (confirmed || overwhelming) {
            dominantLang = lang
            dominantWeight = candidateWeight.coerceAtMost(MAX_DOMINANT_WEIGHT)
            candidateLang = ""
            candidateWeight = 0.0
            candidateCount = 0
            return true
        }
        return false
    }

    private fun isRepeatedShortLine(text: String, units: Double, nowMs: Long): Boolean {
        val key = repeatKey(text)
        if (units > REPEAT_MAX_UNITS || key.isEmpty()) {
            hasRepeat = false
            lastRepeatKey = ""
            repeatCount = 0
            return false
        }
        val withinWindow = hasRepeat && lastRepeatKey == key && nowMs >= lastRepeatAtMs &&
            nowMs - lastRepeatAtMs <= REPEAT_WINDOW_MS
        repeatCount = if (withinWindow) repeatCount + 1 else 1
        lastRepeatKey = key
        lastRepeatAtMs = nowMs
        hasRepeat = true
        return repeatCount >= REPEAT_DROP_COUNT
    }

    private fun observeLanguage(profile: Profile, raw: String): String {
        return when (profile.family) {
            ScriptFamily.HAN -> when {
                raw == "yue" -> "yue"
                raw == "ja" && dominantLang == "ja" -> "ja"
                raw == "zh" -> "zh"
                dominantLang in HAN_LANGS -> dominantLang
                else -> "zh"
            }
            ScriptFamily.JAPANESE -> "ja"
            ScriptFamily.KOREAN -> "ko"
            ScriptFamily.LATIN -> when {
                raw in LATIN_LANGS -> raw
                dominantLang in LATIN_LANGS -> dominantLang
                else -> "en"
            }
            ScriptFamily.CYRILLIC -> when {
                raw in CYRILLIC_LANGS -> raw
                else -> "ru"
            }
            ScriptFamily.GREEK -> "el"
            ScriptFamily.OTHER, ScriptFamily.NONE -> raw.ifEmpty { "und" }
        }
    }

    private fun profileOf(text: String): Profile {
        var han = 0
        var kana = 0
        var hangul = 0
        var latin = 0
        var cyrillic = 0
        var greek = 0
        var otherLetters = 0
        var units = 0.0
        for (c in text) {
            val code = c.code
            when {
                isHan(c) -> {
                    han++
                    units += 1.0
                }
                isKana(c) -> {
                    kana++
                    units += 1.0
                }
                isHangul(c) -> {
                    hangul++
                    units += 1.0
                }
                isLatinLetter(c) -> {
                    latin++
                    units += 0.5
                }
                c.isLetter() && code in 0x0400..0x052F -> {
                    cyrillic++
                    units += 0.5
                }
                c.isLetter() && code in 0x0370..0x03FF -> {
                    greek++
                    units += 0.5
                }
                c.isLetter() -> {
                    otherLetters++
                    units += 0.5
                }
                c.isDigit() -> units += 0.5
            }
        }
        val cjkWeight = han + kana + hangul.toDouble()
        val latinWeight = latin * 0.5
        val cyrillicWeight = cyrillic * 0.5
        val greekWeight = greek * 0.5
        val otherWeight = otherLetters * 0.5
        val nonCjkWeight = latinWeight + cyrillicWeight + greekWeight + otherWeight
        val family = when {
            cjkWeight > 0.0 && cjkWeight >= nonCjkWeight -> when {
                hangul > 0 && hangul >= han && hangul >= kana -> ScriptFamily.KOREAN
                kana > 0 && (kana >= 2 || kana * 4 >= han) -> ScriptFamily.JAPANESE
                else -> ScriptFamily.HAN
            }
            cyrillicWeight > 0.0 && cyrillicWeight >= nonCjkWeight - 1e-9 -> ScriptFamily.CYRILLIC
            greekWeight > 0.0 && greekWeight >= nonCjkWeight - 1e-9 -> ScriptFamily.GREEK
            latinWeight > 0.0 && latinWeight >= nonCjkWeight - 1e-9 -> ScriptFamily.LATIN
            otherWeight > 0.0 -> ScriptFamily.OTHER
            else -> ScriptFamily.NONE
        }
        return Profile(han, kana, hangul, latin, cyrillic, greek, otherLetters, units, family)
    }

    private data class Profile(
        val han: Int,
        val kana: Int,
        val hangul: Int,
        val latin: Int,
        val cyrillic: Int,
        val greek: Int,
        val otherLetters: Int,
        val units: Double,
        val family: ScriptFamily,
    )

    private enum class ScriptFamily { HAN, JAPANESE, KOREAN, LATIN, CYRILLIC, GREEK, OTHER, NONE }

    companion object {
        private const val ESTABLISHED_WEIGHT = 3.0
        private const val RESEED_MIN_UNITS = 2.0
        private const val DROP_FOREIGN_UNITS = 4.0
        private const val SWITCH_MIN_UNITS = 6.0
        private const val SWITCH_CONFIRM_WEIGHT = 10.0
        private const val SWITCH_IMMEDIATE_UNITS = 20.0
        private const val SHORT_VARIANT_UNITS = 5.0
        private const val MAX_DOMINANT_WEIGHT = 60.0
        private const val MIN_RATE_DURATION_MS = 200L
        private const val MIN_RATE_UNITS = 3.0
        private const val MAX_UNITS_PER_SECOND = 12.0
        private const val SPARSE_MIN_DURATION_MS = 2_000L
        private const val MIN_UNITS_PER_SECOND = 0.5
        private const val REPEAT_MAX_UNITS = 6.0
        private const val REPEAT_WINDOW_MS = 8_000L
        private const val REPEAT_DROP_COUNT = 3

        private val TAG_REGEX = Regex("<\\|[^|]*\\|>")
        private val SPACE_REGEX = Regex("\\s+")

        private val HAN_LANGS = setOf("zh", "yue", "cmn")
        private val LATIN_LANGS = setOf(
            "en", "fr", "de", "es", "it", "pt", "nl", "sv", "no", "nb", "nn", "da", "fi",
            "pl", "cs", "sk", "hu", "ro", "hr", "sl", "et", "lv", "lt", "is", "mt", "tr",
            "vi", "id", "ms", "ca", "gl", "eu", "af", "sq",
        )
        private val CYRILLIC_LANGS = setOf("ru", "uk", "be", "bg", "sr", "mk", "kk", "ky", "mn")

        private val NON_SPEECH_EVENTS = setOf(
            "bgm", "applause", "laughter", "crying", "sneeze", "breath", "cough",
        )

        /** True when a SenseVoice event tag describes non-speech audio. */
        fun isNonSpeechEvent(rawEvent: String): Boolean {
            val tokens = rawEvent
                .replace("<|", " ")
                .replace("|>", " ")
                .trim()
                .lowercase(Locale.ROOT)
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() }
            if (tokens.isEmpty()) return false
            val hasSpeech = tokens.any { it == "speech" }
            val hasNonSpeech = tokens.any { it in NON_SPEECH_EVENTS }
            return hasNonSpeech && !hasSpeech
        }

        fun cleanText(text: String): String {
            return text.replace(TAG_REGEX, " ").replace(SPACE_REGEX, " ").trim()
        }

        fun normalizeLang(rawLang: String): String {
            val tokens = rawLang
                .replace("<|", " ")
                .replace("|>", " ")
                .trim()
                .lowercase(Locale.ROOT)
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() }
            val token = tokens.firstOrNull { it in KNOWN_TAGS } ?: tokens.firstOrNull() ?: return ""
            val base = token.substringBefore('-').substringBefore('_')
            return when (token) {
                "zh-cn", "zh_cn", "zh-tw", "zh_tw", "zh-hans", "zh-hant", "cmn", "mandarin" -> "zh"
                "cantonese", "yue" -> "yue"
                "jp", "jpn", "japanese" -> "ja"
                "kr", "kor", "korean" -> "ko"
                "eng", "english" -> "en"
                "no_speech", "none", "silence" -> "nospeech"
                else -> base.ifEmpty { token }
            }
        }

        private val KNOWN_TAGS = setOf(
            "zh", "en", "ja", "ko", "yue", "nospeech",
            "zh-cn", "zh_cn", "zh-tw", "zh_tw", "zh-hans", "zh-hant", "cmn", "mandarin",
            "cantonese", "jp", "jpn", "japanese", "kr", "kor", "korean", "eng", "english",
            "no_speech", "none", "silence",
            "fr", "de", "es", "it", "pt", "nl", "ru", "uk", "el",
        )

        private fun familyOfLang(lang: String): ScriptFamily {
            return when (lang) {
                "zh", "yue", "cmn" -> ScriptFamily.HAN
                "ja" -> ScriptFamily.JAPANESE
                "ko" -> ScriptFamily.KOREAN
                "el" -> ScriptFamily.GREEK
                in CYRILLIC_LANGS -> ScriptFamily.CYRILLIC
                in LATIN_LANGS -> ScriptFamily.LATIN
                else -> ScriptFamily.OTHER
            }
        }

        private fun isHan(c: Char): Boolean {
            val code = c.code
            return code in 0x3400..0x9FFF || code in 0xF900..0xFAFF
        }

        private fun isKana(c: Char): Boolean {
            val code = c.code
            return code in 0x3040..0x30FF || code in 0x31F0..0x31FF || code in 0xFF66..0xFF9D
        }

        private fun isHangul(c: Char): Boolean {
            val code = c.code
            return code in 0xAC00..0xD7AF || code in 0x1100..0x11FF || code in 0x3130..0x318F
        }

        private fun isLatinLetter(c: Char): Boolean {
            val code = c.code
            return code in 0x0041..0x005A || code in 0x0061..0x007A ||
                code in 0x00C0..0x024F || code in 0x1E00..0x1EFF
        }

        private fun repeatKey(text: String): String {
            val sb = StringBuilder()
            for (c in text.lowercase(Locale.ROOT)) {
                if (c.isLetterOrDigit()) sb.append(c)
            }
            return sb.toString()
        }
    }
}
