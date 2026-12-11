package com.example.data.offline

import com.example.domain.model.AppLanguage
import com.example.domain.model.LanguageDetectionResult

interface LanguageDetector {
  suspend fun detect(text: String): LanguageDetectionResult

  fun release()
}

/**
 * Pure open-source on-device language detector (zero proprietary SDKs).
 * Combines deterministic Arabic Unicode block inspection with Indonesian/English lexical scoring.
 */
class HybridLanguageDetector : LanguageDetector {

  override suspend fun detect(text: String): LanguageDetectionResult {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) {
      return LanguageDetectionResult(
        language = null,
        rawTag = "und",
        confidence = 0f,
        method = "empty",
      )
    }

    if (containsSignificantArabicScript(trimmed)) {
      return LanguageDetectionResult(
        language = AppLanguage.ARABIC,
        rawTag = "ar",
        confidence = 0.99f,
        method = "unicode-arabic-script",
      )
    }

    return detectIndonesianOrEnglishHeuristic(trimmed)
  }

  override fun release() {}

  companion object {
    private val INDONESIAN_COMMON_WORDS =
      setOf(
        "saya",
        "aku",
        "kamu",
        "anda",
        "tidak",
        "bukan",
        "yang",
        "dan",
        "dengan",
        "untuk",
        "dari",
        "ini",
        "itu",
        "apa",
        "bagaimana",
        "kabar",
        "terima",
        "kasih",
        "selamat",
        "pagi",
        "siang",
        "malam",
        "tolong",
        "maaf",
        "sudah",
        "belum",
        "bisa",
        "akan",
        "ada",
        "di",
        "ke",
        "pada",
        "kami",
        "kita",
        "mereka",
        "juga",
        "sangat",
        "sekali",
        "halo",
        "hai",
        "ya",
      )

    private val ENGLISH_COMMON_WORDS =
      setOf(
        "the",
        "is",
        "are",
        "am",
        "was",
        "were",
        "and",
        "with",
        "for",
        "from",
        "this",
        "that",
        "what",
        "how",
        "thank",
        "thanks",
        "please",
        "sorry",
        "good",
        "morning",
        "evening",
        "hello",
        "you",
        "your",
        "we",
        "they",
        "have",
        "has",
        "will",
        "would",
        "can",
        "not",
        "in",
        "on",
        "to",
      )

    fun containsSignificantArabicScript(text: String): Boolean {
      var arabicCount = 0
      var letterCount = 0
      for (ch in text) {
        if (ch.isLetter()) {
          letterCount++
          val code = ch.code
          if (
            code in 0x0600..0x06FF ||
              code in 0x0750..0x077F ||
              code in 0x08A0..0x08FF ||
              code in 0xFB50..0xFDFF ||
              code in 0xFE70..0xFEFF
          ) {
            arabicCount++
          }
        }
      }
      return arabicCount > 0 && (arabicCount * 100f / maxOf(1, letterCount)) >= 25f
    }

    fun detectIndonesianOrEnglishHeuristic(text: String): LanguageDetectionResult {
      val tokens =
        text
          .lowercase()
          .split(Regex("[^a-zA-Z]+"))
          .filter { it.isNotBlank() }

      if (tokens.isEmpty()) {
        return LanguageDetectionResult(
          language = AppLanguage.ENGLISH,
          rawTag = "en",
          confidence = 0.25f,
          method = "default-latin",
        )
      }

      var idScore = 0
      var enScore = 0
      for (token in tokens) {
        if (token in INDONESIAN_COMMON_WORDS) idScore += 2
        if (token in ENGLISH_COMMON_WORDS) enScore += 2
        if (token.startsWith("meng") || token.startsWith("ber") || token.endsWith("nya")) {
          idScore += 1
        }
      }

      return if (idScore > enScore) {
        LanguageDetectionResult(
          language = AppLanguage.INDONESIAN,
          rawTag = "id",
          confidence = (0.55f + (idScore - enScore) * 0.08f).coerceAtMost(0.95f),
          method = "lexical-heuristic",
        )
      } else {
        LanguageDetectionResult(
          language = AppLanguage.ENGLISH,
          rawTag = "en",
          confidence = (0.55f + (enScore - idScore) * 0.08f).coerceAtMost(0.95f),
          method = "lexical-heuristic",
        )
      }
    }
  }
}
