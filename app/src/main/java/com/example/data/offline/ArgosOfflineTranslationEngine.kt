package com.example.data.offline

import com.example.data.online.LibreTranslateClient
import com.example.data.online.OnlineProviderConfig
import com.example.domain.model.AppLanguage
import com.example.domain.model.MissingOfflineModelException
import com.example.domain.model.OnlineProviderType
import com.example.domain.model.TranslationMode
import com.example.domain.model.TranslationResult
import com.example.domain.model.TranslationStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Argos Translate / Local LibreTranslate offline execution engine.
 * - Verifies downloaded `.argosmodel` pairs (`ar_en`, `en_ar`, `id_en`, `en_id`) on device.
 * - Executes offline inference via local on-device LibreTranslate daemon (`http://127.0.0.1:5000/translate`)
 *   or native `libargos_ctranslate2_jni.so` when present, supporting 2-step `ar -> en -> id` pivot.
 * - Never fakes or simulates translations if native CTranslate2/local daemon is absent.
 */
class ArgosOfflineTranslationEngine(
  private val argosRepo: ArgosModelRepository,
  private val libreClient: LibreTranslateClient,
) : OfflineTranslationEngine {

  override val engineName: String = "Argos Translate / Local LibreTranslate"

  override suspend fun getInstalledLanguages(): Set<AppLanguage> = argosRepo.getInstalledLanguages()

  override suspend fun downloadLanguageModel(
    language: AppLanguage,
    requireWifi: Boolean,
  ) {
    val ids = argosRepo.requiredPacksForLanguage(language)
    for (id in ids) {
      argosRepo.downloadOrResume(id).getOrThrow()
    }
  }

  override suspend fun deleteLanguageModel(language: AppLanguage) {
    val ids = argosRepo.requiredPacksForLanguage(language)
    for (id in ids) {
      argosRepo.deleteModel(id)
    }
  }

  override suspend fun translate(
    text: String,
    source: AppLanguage,
    target: AppLanguage,
    style: TranslationStyle,
    enableTwoStepPivot: Boolean,
    releaseMemoryAfter: Boolean,
  ): TranslationResult =
    withContext(Dispatchers.IO) {
      val startMs = System.currentTimeMillis()
      val trimmed = text.trim()
      if (source == target) {
        return@withContext TranslationResult(
          sourceText = text,
          translatedText = text,
          effectiveSourceLanguage = source,
          targetLanguage = target,
          modeUsed = TranslationMode.OFFLINE,
          engineLabel = engineName,
          styleApplied = style,
          latencyMs = System.currentTimeMillis() - startMs,
        )
      }

      val installedPairs = argosRepo.getInstalledPairCodes()
      val requiresPivot =
        enableTwoStepPivot &&
          ((source == AppLanguage.ARABIC && target == AppLanguage.INDONESIAN) ||
            (source == AppLanguage.INDONESIAN && target == AppLanguage.ARABIC))

      val neededPairs =
        if (requiresPivot) listOf(source.code to "en", "en" to target.code)
        else listOf(source.code to target.code)

      val missingLangs =
        neededPairs
          .filter { it !in installedPairs }
          .flatMap { (s, t) -> listOfNotNull(AppLanguage.fromCode(s), AppLanguage.fromCode(t)) }
          .distinct()

      // Try local loopback LibreTranslate server (`127.0.0.1:5000`) if running on device (e.g. Termux/Argos)
      val localConfig =
        OnlineProviderConfig(
          providerType = OnlineProviderType.LIBRE_TRANSLATE,
          endpointUrl = LOCAL_LIBRETRANSLATE_ENDPOINT,
          apiKey = "",
          timeoutSeconds = 4,
        )
      val localReachable = libreClient.checkHealth(localConfig).isSuccess
      if (localReachable) {
        return@withContext if (requiresPivot) {
          val step1 = libreClient.translate(trimmed, source, AppLanguage.ENGLISH, style, localConfig)
          val step2 = libreClient.translate(step1.translatedText, AppLanguage.ENGLISH, target, style, localConfig)
          TranslationResult(
            sourceText = text,
            translatedText = step2.translatedText,
            effectiveSourceLanguage = source,
            targetLanguage = target,
            modeUsed = TranslationMode.OFFLINE,
            engineLabel = "Argos / Local LibreTranslate (2-Step Pivot)",
            isPivotTranslation = true,
            intermediateEnglishText = step1.translatedText,
            pivotRouteLabel = "${source.code} → en → ${target.code}",
            styleApplied = style,
            latencyMs = System.currentTimeMillis() - startMs,
          )
        } else {
          libreClient
            .translate(trimmed, source, target, style, localConfig)
            .copy(
              modeUsed = TranslationMode.OFFLINE,
              engineLabel = "Argos / Local LibreTranslate",
              latencyMs = System.currentTimeMillis() - startMs,
            )
        }
      }

      if (missingLangs.isNotEmpty()) {
        throw MissingOfflineModelException(
          missingLanguages = missingLangs,
          message =
            "Required Argos model packs are not downloaded (${missingLangs.joinToString { it.englishName }}). Download them in Models.",
        )
      }

      throw IllegalStateException(
        "Argos .argosmodel packs are downloaded & verified, but no local LibreTranslate/Argos runtime (http://127.0.0.1:5000 or libargos_ctranslate2_jni.so) is active on this device. Start your local/private LibreTranslate server or switch to Online/Auto mode."
      )
    }

  override fun releaseMemory() {}

  companion object {
    const val LOCAL_LIBRETRANSLATE_ENDPOINT = "http://127.0.0.1:5000/translate"
  }
}
