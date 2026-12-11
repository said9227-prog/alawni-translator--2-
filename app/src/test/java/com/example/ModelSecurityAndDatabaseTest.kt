package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AlawniDatabase
import com.example.data.local.HistoryRepository
import com.example.data.local.SecureKeyVault
import com.example.data.offline.ArgosModelRepository
import com.example.data.offline.Sha256Verifier
import com.example.data.online.LibreTranslateClient
import com.example.data.online.OnlineProviderConfig
import com.example.domain.model.AppLanguage
import com.example.domain.model.CorruptedModelException
import com.example.domain.model.DownloadTelemetryFormatter
import com.example.domain.model.ModelDownloadStatus
import com.example.domain.model.OfflineBackendType
import com.example.domain.model.OfflineModelPack
import com.example.domain.model.OnlineProviderType
import com.example.domain.model.TranslationMode
import com.example.domain.model.TranslationResult
import com.example.domain.model.TranslationStyle
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ModelSecurityAndDatabaseTest {

  private lateinit var context: Context
  private lateinit var db: AlawniDatabase
  private lateinit var historyRepo: HistoryRepository

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    db = Room.inMemoryDatabaseBuilder(context, AlawniDatabase::class.java).allowMainThreadQueries().build()
    historyRepo = HistoryRepository(db.translationDao())
  }

  @After
  fun tearDown() {
    db.close()
  }

  private fun createValidArgosZipBytes(payloadSize: Int = 4096): ByteArray {
    val baos = ByteArrayOutputStream()
    ZipOutputStream(baos).use { zos ->
      zos.putNextEntry(ZipEntry("translate-ar_en-1_0/metadata.json"))
      zos.write("""{"package_version":"1.0","from_code":"ar","to_code":"en"}""".toByteArray())
      zos.closeEntry()

      zos.putNextEntry(ZipEntry("translate-ar_en-1_0/model/model.bin"))
      zos.write(ByteArray(payloadSize) { idx -> (idx % 251).toByte() })
      zos.closeEntry()
    }
    return baos.toByteArray()
  }

  @Test
  fun `SHA-256 verification detects valid and corrupted model files`() {
    val tempFile = File(context.cacheDir, "test_argos.argosmodel")
    val payload = createValidArgosZipBytes(512)
    tempFile.writeBytes(payload)

    val expectedHash =
      MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }

    assertTrue(Sha256Verifier.verifyFile(tempFile, expectedHash))
    assertFalse(Sha256Verifier.verifyFile(tempFile, "00000000000000000000000000000000"))

    payload[0] = (payload[0].toInt() xor 0xFF).toByte()
    tempFile.writeBytes(payload)
    assertFalse(Sha256Verifier.verifyFile(tempFile, expectedHash))
    tempFile.delete()
  }

  @Test
  fun `Argospm index json parser extracts ar_en, en_ar, id_en, en_id packs`() {
    val repo = ArgosModelRepository(context)
    val sampleJson =
      """
      [
        {
          "package_version": "1.0",
          "argos_version": "1.0",
          "from_code": "ar",
          "to_code": "en",
          "code": "translate-ar_en",
          "links": ["https://argos-net.com/v1/translate-ar_en-1_0.argosmodel"]
        },
        {
          "package_version": "1.0",
          "argos_version": "1.0",
          "from_code": "en",
          "to_code": "ar",
          "code": "translate-en_ar",
          "links": ["https://argos-net.com/v1/translate-en_ar-1_0.argosmodel"]
        },
        {
          "package_version": "1.9",
          "argos_version": "1.9",
          "from_code": "id",
          "to_code": "en",
          "code": "translate-id_en",
          "links": ["https://argos-net.com/v1/translate-id_en-1_9.argosmodel"]
        },
        {
          "package_version": "1.9",
          "argos_version": "1.9",
          "from_code": "en",
          "to_code": "id",
          "code": "translate-en_id",
          "links": ["https://argos-net.com/v1/translate-en_id-1_9.argosmodel"]
        },
        {
          "package_version": "1.0",
          "argos_version": "1.0",
          "from_code": "fr",
          "to_code": "es",
          "code": "translate-fr_es",
          "links": ["https://argos-net.com/v1/translate-fr_es-1_0.argosmodel"]
        }
      ]
      """.trimIndent()

    val parsed = repo.parseArgosIndexJson(sampleJson)
    assertEquals(4, parsed.size)
    assertEquals("translate-ar_en", parsed["argos-ar_en"]?.packageCode)
    assertEquals(
      "https://data.argosopentech.com/argospm/v1/translate-ar_en-1_0.argosmodel",
      parsed["argos-ar_en"]?.downloadUrl,
    )
    assertTrue(
      parsed["argos-ar_en"]?.downloadUrls?.contains("https://argos-net.com/v1/translate-ar_en-1_0.argosmodel") == true
    )
    assertEquals("1.9", parsed["argos-en_id"]?.packageVersion)
    assertTrue(repo.requiredPacksForLanguage(AppLanguage.ARABIC).containsAll(listOf("argos-ar_en", "argos-en_ar")))
    assertTrue(repo.requiredPacksForLanguage(AppLanguage.INDONESIAN).containsAll(listOf("argos-id_en", "argos-en_id")))
  }

  @Test
  fun `downloadOrResume fails over cleanly from broken host to healthy mirror`() = runBlocking {
    val fullBytes = createValidArgosZipBytes(4096)
    val expectedHash =
      MessageDigest.getInstance("SHA-256").digest(fullBytes).joinToString("") { "%02x".format(it) }

    val server = ServerSocket(0)
    val port = server.localPort
    val serverThread =
      Thread {
        runCatching {
          server.accept().use { s ->
            val reader = s.getInputStream().bufferedReader()
            while (true) {
              val line = reader.readLine() ?: break
              if (line.isEmpty()) break
            }
            val out = s.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nContent-Length: ${fullBytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(fullBytes)
            out.flush()
          }
        }
      }
    serverThread.start()

    val repo = ArgosModelRepository(context)
    val packId = "test-failover-ar_en"
    repo.registerPackForTest(
      OfflineModelPack(
        id = packId,
        packageCode = "translate-ar_en",
        title = "Failover Test",
        subtitle = "Test",
        engineType = OfflineBackendType.ARGOS_TRANSLATE,
        sourceCode = "ar",
        targetCode = "en",
        estimatedSizeBytes = fullBytes.size.toLong(),
        sha256Expected = expectedHash,
        downloadUrl = "http://invalid-host.localhost/missing.argosmodel",
        downloadUrls =
          listOf(
            "http://invalid-host.localhost/missing.argosmodel",
            "http://127.0.0.1:$port/translate-ar_en.argosmodel",
          ),
      )
    )

    val result = repo.downloadOrResume(packId)
    assertTrue("Expected failover mirror to succeed", result.isSuccess)
    assertEquals(ModelDownloadStatus.INSTALLED, repo.packs.value.first { it.id == packId }.status)

    server.close()
    serverThread.join(1000)
  }

  @Test
  fun `DownloadTelemetryFormatter formats bytes, speed, and remaining ETA cleanly`() {
    assertEquals("512 KB/s", DownloadTelemetryFormatter.formatSpeed(512L * 1024L))
    assertEquals("2.50 MB/s", DownloadTelemetryFormatter.formatSpeed((2.5 * 1024 * 1024).toLong()))
    assertEquals("45s left", DownloadTelemetryFormatter.formatEta(45L))
    assertEquals("2m 5s left", DownloadTelemetryFormatter.formatEta(125L))
    assertEquals("Calculating...", DownloadTelemetryFormatter.formatEta(null))
  }

  @Test
  fun `resumable HTTP Range download completes with telemetry, verifies argosmodel ZIP & SHA-256, and detects failures`() =
    runBlocking {
      val fullBytes = createValidArgosZipBytes(8192)
      val expectedHash =
        MessageDigest.getInstance("SHA-256").digest(fullBytes).joinToString("") { "%02x".format(it) }

      val server = ServerSocket(0)
      val port = server.localPort
      val serverThread =
        Thread {
          // Request 1: partial resume 206; Request 2: full download for wrong hash; Request 3: HTTP 500 failure
          for (attempt in 1..3) {
            runCatching {
              val socket = server.accept()
              socket.use { s ->
                val reader = s.getInputStream().bufferedReader()
                var rangeStart = 0
                while (true) {
                  val line = reader.readLine() ?: break
                  if (line.isEmpty()) break
                  if (line.lowercase().startsWith("range: bytes=")) {
                    rangeStart = line.substringAfter("bytes=").substringBefore("-").toIntOrNull() ?: 0
                  }
                }
                val out = s.getOutputStream()
                if (attempt == 3) {
                  val errBody = "Server error".toByteArray()
                  out.write(
                    "HTTP/1.1 500 Internal Server Error\r\nContent-Length: ${errBody.size}\r\nConnection: close\r\n\r\n".toByteArray()
                  )
                  out.write(errBody)
                } else {
                  val slice = fullBytes.copyOfRange(rangeStart, fullBytes.size)
                  val status = if (rangeStart > 0) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
                  out.write(
                    "$status\r\nContent-Length: ${slice.size}\r\nConnection: close\r\n\r\n".toByteArray()
                  )
                  out.write(slice)
                }
                out.flush()
              }
            }
          }
        }
      serverThread.start()

      val repo = ArgosModelRepository(context)
      val testPackId = "test-argos-ar_en"
      val partFile =
        File(context.filesDir, "argos_models/$testPackId.argosmodel.part").apply {
          parentFile?.mkdirs()
          writeBytes(fullBytes.copyOfRange(0, 400))
        }

      // 1. Paused state accurately computes partial percentage
      repo.registerPackForTest(
        OfflineModelPack(
          id = testPackId,
          packageCode = "translate-ar_en",
          title = "Test Argos AR -> EN",
          subtitle = "Test",
          engineType = OfflineBackendType.ARGOS_TRANSLATE,
          sourceCode = "ar",
          targetCode = "en",
          estimatedSizeBytes = fullBytes.size.toLong(),
          sha256Expected = expectedHash,
          downloadUrl = "http://127.0.0.1:$port/translate-ar_en.argosmodel",
        )
      )
      val pausedPack = repo.packs.value.first { it.id == testPackId }
      assertEquals(ModelDownloadStatus.PAUSED, pausedPack.status)
      assertTrue(pausedPack.healthStatusLabel.contains("%"))

      val resumeResult = repo.downloadOrResume(testPackId)
      assertTrue("Resumed Argos download should succeed", resumeResult.isSuccess)
      val installedPack = repo.packs.value.first { it.id == testPackId }
      assertEquals(ModelDownloadStatus.INSTALLED, installedPack.status)
      assertEquals(100, installedPack.progressPercent)
      assertTrue(installedPack.archiveVerified)
      assertTrue(installedPack.isHealthy)
      assertFalse(partFile.exists())

      // 2. Delete and verify corrupted SHA-256 rejection marks CORRUPTED + unhealthy
      repo.deleteModel(testPackId)
      assertEquals(
        ModelDownloadStatus.NOT_INSTALLED,
        repo.packs.value.first { it.id == testPackId }.status,
      )

      repo.registerPackForTest(
        OfflineModelPack(
          id = testPackId,
          packageCode = "translate-ar_en",
          title = "Test Corrupted",
          subtitle = "Test",
          engineType = OfflineBackendType.ARGOS_TRANSLATE,
          sourceCode = "ar",
          targetCode = "en",
          estimatedSizeBytes = fullBytes.size.toLong(),
          sha256Expected = "deadbeef00000000000000000000000000000000000000000000000000000000",
          downloadUrl = "http://127.0.0.1:$port/translate-ar_en.argosmodel",
        )
      )
      val corruptedResult = repo.downloadOrResume(testPackId)
      assertTrue(corruptedResult.isFailure)
      assertTrue(corruptedResult.exceptionOrNull() is CorruptedModelException)
      val corruptedPack = repo.packs.value.first { it.id == testPackId }
      assertEquals(ModelDownloadStatus.CORRUPTED, corruptedPack.status)
      assertFalse(corruptedPack.isHealthy)

      // 3. HTTP 500 server failure marks ERROR + Download Failed
      val errorResult = repo.downloadOrResume(testPackId)
      assertTrue(errorResult.isFailure)
      val failedPack = repo.packs.value.first { it.id == testPackId }
      assertEquals(ModelDownloadStatus.ERROR, failedPack.status)
      assertFalse(failedPack.isHealthy)
      assertEquals("Download Failed", failedPack.healthStatusLabel)

      server.close()
      serverThread.join(1000)
    }

  @Test
  fun `LibreTranslateClient handles endpoints, languages health check, and two-step pivot fallback`() =
    runBlocking {
      assertFalse(LibreTranslateClient.isEndpointSecureOrPrivate("http://example.com/translate"))
      assertTrue(LibreTranslateClient.isEndpointSecureOrPrivate("https://libretranslate.com/translate"))
      assertTrue(LibreTranslateClient.isEndpointSecureOrPrivate("http://127.0.0.1:5000/translate"))
      assertTrue(LibreTranslateClient.isEndpointSecureOrPrivate("http://192.168.1.50:5000/translate"))
      assertEquals(
        "http://127.0.0.1:5000/translate",
        LibreTranslateClient.normalizeTranslateEndpoint("http://127.0.0.1:5000/"),
      )

      val server = ServerSocket(0)
      val port = server.localPort
      val serverThread =
        Thread {
          // 1: GET /languages
          // 2: POST /translate ar->id -> HTTP 400 (triggers 2-step pivot)
          // 3: POST /translate ar->en -> "Hello friend"
          // 4: POST /translate en->id -> "Halo teman"
          for (step in 1..4) {
            runCatching {
              val socket = server.accept()
              socket.use { s ->
                val reader = s.getInputStream().bufferedReader()
                var contentLength = 0
                while (true) {
                  val line = reader.readLine() ?: break
                  if (line.isEmpty()) break
                  if (line.lowercase().startsWith("content-length:")) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                  }
                }
                if (contentLength > 0) {
                  val chars = CharArray(contentLength)
                  reader.read(chars, 0, contentLength)
                }
                val (status, jsonBody) =
                  when (step) {
                    1 -> "200 OK" to """[{"code":"ar","name":"Arabic"},{"code":"en","name":"English"},{"code":"id","name":"Indonesian"}]"""
                    2 -> "400 Bad Request" to """{"error":"ar to id is not supported"}"""
                    3 -> "200 OK" to """{"translatedText":"Hello friend"}"""
                    else -> "200 OK" to """{"translatedText":"Halo teman"}"""
                  }
                val bytes = jsonBody.toByteArray()
                val out = s.getOutputStream()
                out.write("HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(bytes)
                out.flush()
              }
            }
          }
        }
      serverThread.start()

      val client = LibreTranslateClient()
      val config =
        OnlineProviderConfig(
          endpointUrl = "http://127.0.0.1:$port",
          apiKey = "user-test-key",
          timeoutSeconds = 5,
        )

      val health = client.checkHealth(config)
      assertTrue("Health check should succeed", health.isSuccess)
      assertEquals(listOf("ar", "en", "id"), health.getOrNull())

      val result =
        client.translate(
          text = "مرحبا يا صديقي",
          source = AppLanguage.ARABIC,
          target = AppLanguage.INDONESIAN,
          style = TranslationStyle.NATURAL,
          config = config,
        )
      assertTrue("Should use 2-step pivot on 400", result.isPivotTranslation)
      assertEquals("Hello friend", result.intermediateEnglishText)
      assertEquals("Halo teman", result.translatedText)
      assertEquals("ar → en → id", result.pivotRouteLabel)

      server.close()
      serverThread.join(1000)
    }

  @Test
  fun `SQLite Room history persists Arabic RTL, search, favorites, delete, and cache`() = runBlocking {
    val result =
      TranslationResult(
        sourceText = "صباح الخير يا صديقي",
        translatedText = "Good morning my friend",
        effectiveSourceLanguage = AppLanguage.ARABIC,
        targetLanguage = AppLanguage.ENGLISH,
        modeUsed = TranslationMode.ONLINE,
        engineLabel = "LibreTranslate (Argos Engine)",
        styleApplied = TranslationStyle.CONVERSATIONAL,
      )

    val id = historyRepo.saveTranslation(result)
    val all = historyRepo.allHistory.first()
    assertEquals(1, all.size)
    assertEquals("صباح الخير يا صديقي", all.first().sourceText)

    val searchHit = historyRepo.searchHistory("صديقي").first()
    assertEquals(1, searchHit.size)

    historyRepo.setFavorite(id, true)
    assertEquals(1, historyRepo.favorites.first().size)

    historyRepo.saveCache(
      sourceText = "Hello",
      translatedText = "مرحبا",
      sourceCode = "en",
      targetCode = "ar",
      styleName = TranslationStyle.NATURAL.name,
      providerName = "LibreTranslate (Argos Engine)",
    )
    val cached =
      historyRepo.lookupCache("Hello", "en", "ar", TranslationStyle.NATURAL.name)
    assertEquals("مرحبا", cached?.translatedText)

    historyRepo.deleteEntry(id)
    assertTrue(historyRepo.allHistory.first().isEmpty())
    historyRepo.clearCache()
    assertEquals(null, historyRepo.lookupCache("Hello", "en", "ar", TranslationStyle.NATURAL.name))
  }

  @Test
  fun `SecureKeyVault saves, retrieves, and clears LibreTranslate API key`() {
    val vault = SecureKeyVault(context)
    vault.clearAllKeys()
    assertFalse(vault.hasApiKey(OnlineProviderType.LIBRE_TRANSLATE))

    vault.saveApiKey(OnlineProviderType.LIBRE_TRANSLATE, "test-libretranslate-key-999")
    assertTrue(vault.hasApiKey(OnlineProviderType.LIBRE_TRANSLATE))
    assertEquals("test-libretranslate-key-999", vault.getApiKey(OnlineProviderType.LIBRE_TRANSLATE))

    vault.clearApiKey(OnlineProviderType.LIBRE_TRANSLATE)
    assertFalse(vault.hasApiKey(OnlineProviderType.LIBRE_TRANSLATE))
  }

  @Test
  fun `downloadOrResume recovers cleanly from HTTP 416 stale partial file`() = runBlocking {
    val fullBytes = createValidArgosZipBytes(2048)
    val expectedHash =
      MessageDigest.getInstance("SHA-256").digest(fullBytes).joinToString("") { "%02x".format(it) }

    val server = ServerSocket(0)
    val port = server.localPort
    val serverThread =
      Thread {
        for (reqNum in 1..2) {
          runCatching {
            server.accept().use { s ->
              val reader = s.getInputStream().bufferedReader()
              var hasRange = false
              while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.lowercase().startsWith("range:")) hasRange = true
              }
              val out = s.getOutputStream()
              if (hasRange) {
                out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
              } else {
                out.write("HTTP/1.1 200 OK\r\nContent-Length: ${fullBytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(fullBytes)
              }
              out.flush()
            }
          }
        }
      }
    serverThread.start()

    val repo = ArgosModelRepository(context)
    val packId = "test-416-ar_en"
    File(context.filesDir, "argos_models/$packId.argosmodel.part").apply {
      parentFile?.mkdirs()
      writeBytes(ByteArray(9999))
    }
    repo.registerPackForTest(
      OfflineModelPack(
        id = packId,
        packageCode = "translate-ar_en",
        title = "416 Recovery Test",
        subtitle = "Test",
        engineType = OfflineBackendType.ARGOS_TRANSLATE,
        sourceCode = "ar",
        targetCode = "en",
        estimatedSizeBytes = fullBytes.size.toLong(),
        sha256Expected = expectedHash,
        downloadUrl = "http://127.0.0.1:$port/translate-ar_en.argosmodel",
      )
    )

    val result = repo.downloadOrResume(packId)
    assertTrue("Should recover from HTTP 416 by restarting clean download", result.isSuccess)
    assertEquals(ModelDownloadStatus.INSTALLED, repo.packs.value.first { it.id == packId }.status)

    server.close()
    serverThread.join(1000)
  }

  @Test
  fun `LibreTranslateClient does not trigger pivot on HTTP 400 API key error`() = runBlocking {
    val server = ServerSocket(0)
    val port = server.localPort
    var requestCount = 0
    val serverThread =
      Thread {
        runCatching {
          server.accept().use { s ->
            requestCount++
            val reader = s.getInputStream().bufferedReader()
            var contentLength = 0
            while (true) {
              val line = reader.readLine() ?: break
              if (line.isEmpty()) break
              if (line.lowercase().startsWith("content-length:")) {
                contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
              }
            }
            if (contentLength > 0) reader.read(CharArray(contentLength), 0, contentLength)
            val errJson = """{"error":"Get an API key at portal.libretranslate.com"}""".toByteArray()
            val out = s.getOutputStream()
            out.write("HTTP/1.1 400 Bad Request\r\nContent-Length: ${errJson.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(errJson)
            out.flush()
          }
        }
      }
    serverThread.start()

    val client = LibreTranslateClient()
    val ex =
      runCatching {
        client.translate(
          text = "مرحبا",
          source = AppLanguage.ARABIC,
          target = AppLanguage.INDONESIAN,
          style = TranslationStyle.NATURAL,
          config = OnlineProviderConfig(endpointUrl = "http://127.0.0.1:$port", timeoutSeconds = 5),
        )
      }.exceptionOrNull()

    assertNotNull(ex)
    assertTrue(ex?.message?.contains("Get an API key") == true)
    assertEquals(1, requestCount)

    server.close()
    serverThread.join(1000)
  }
}
