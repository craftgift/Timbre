package voice.core.extension

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import voice.core.extension.engine.JsSourceEngine
import voice.core.online.OnlineSourceInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExtensionSourceBackendTest {

  private val manifest = voice.core.extension.engine.ExtensionManifest(
    id = "com.test.demo",
    name = "演示包",
    version = "1.0.0",
    sources = listOf(
      voice.core.extension.engine.ExtensionSourceMeta(id = "demo", name = "演示源", script = "demo.js"),
    ),
  )

  private val pkg = InstalledExtensionPackage(manifest, installedAtMillis = 42L)

  private val subtitlePkg = InstalledExtensionPackage(
    manifest.copy(
      sources = listOf(
        voice.core.extension.engine.ExtensionSourceMeta(
          id = "demo",
          name = "演示源",
          script = "demo.js",
          capabilities = listOf(voice.core.extension.engine.ExtensionSourceMeta.CAP_SUBTITLES),
        ),
      ),
    ),
    installedAtMillis = 42L,
  )

  private class RecordedEngine(val responses: Map<String, String>) {
    val paramsByStage = HashMap<String, String>()

    fun engine(): JsSourceEngine {
      val engine = mockk<JsSourceEngine>()
      coEvery { engine.invoke(any(), any(), any()) } coAnswers {
        val stage = firstArg<String>()
        paramsByStage[stage] = secondArg()
        responses.getValue(stage)
      }
      return engine
    }
  }

  private fun backendWith(
    responses: Map<String, String>,
    recorded: RecordedEngine,
    pkg: InstalledExtensionPackage = this.pkg,
  ): ExtensionSourceBackend {
    val engineProvider = mockk<ExtensionEngineProvider>()
    coEvery { engineProvider.useEngine<Any>(any(), any()) } coAnswers {
      secondArg<suspend (JsSourceEngine) -> Any>().invoke(recorded.engine())
    }
    val manager = mockk<ExtensionManager>()
    coEvery { manager.installed() } returns listOf(pkg)
    coEvery { manager.packageFor(any()) } returns pkg
    return ExtensionSourceBackend(engineProvider, manager)
  }

  @Test
  fun subtitlesRequireManifestCapability() = runTest {
    val recorded = RecordedEngine(emptyMap())
    val backend = backendWith(recorded.responses, recorded)
    assertFalse(backend.subtitlesSupported("jdr:demo", "b1"))
    assertEquals(emptyList(), backend.subtitles("jdr:demo", "b1", "c1"))
    assertTrue(recorded.paramsByStage.isEmpty())
  }

  @Test
  fun subtitlesParseCuesAndFillMissingEnds() = runTest {
    val recorded = RecordedEngine(
      mapOf(
        "subtitles" to
          """[{"start":1000,"text":"你好"},{"start":3000,"end":5000,"text":"世界"},
              {"start":6000,"text":"尾声"}]""",
      ),
    )
    val backend = backendWith(recorded.responses, recorded, subtitlePkg)
    assertTrue(backend.subtitlesSupported("jdr:demo", "b1"))

    val cues = backend.subtitles("jdr:demo", "b1", "c1")

    assertEquals(
      listOf(
        voice.core.online.OnlineSubtitleCue(1_000, 3_000, "你好"),
        voice.core.online.OnlineSubtitleCue(3_000, 5_000, "世界"),
        voice.core.online.OnlineSubtitleCue(6_000, 10_000, "尾声"),
      ),
      cues,
    )
    val params = recorded.paramsByStage.getValue("subtitles")
    assertTrue(params.contains("\"chapterId\":\"c1\""), params)
    assertTrue(params.contains("\"bookId\":\"b1\""), params)
  }

  @Test
  fun handlesOnlyJdrSources() {
    val backend = backendWith(emptyMap(), RecordedEngine(emptyMap()))
    assertTrue(backend.handles("jdr:demo"))
    assertFalse(backend.handles("A"))
    assertFalse(backend.handles("server:B"))
  }

  @Test
  fun chapterPagingOptionsUseManifestOrLegacyDefaults() = runTest {
    val recorded = RecordedEngine(emptyMap())
    val defaults = voice.core.online.OnlineChapterPagingOptions(30, 5)
    assertEquals(defaults, backendWith(recorded.responses, recorded).chapterPagingOptions("jdr:demo"))
    val configured = pkg.copy(
      manifest = manifest.copy(
        sources = listOf(
          manifest.sources.single().copy(
            capabilities = listOf(voice.core.extension.engine.ExtensionSourceMeta.CAP_CHAPTER_PAGING),
            chapterPagingOptions = voice.core.extension.engine.ExtensionChapterPagingOptions(1, 0),
          ),
        ),
      ),
    )
    val backend = backendWith(recorded.responses, recorded, configured)
    assertEquals(voice.core.online.OnlineChapterPagingOptions(1, 0), backend.chapterPagingOptions("jdr:demo"))
    assertEquals(defaults, backend.chapterPagingOptions("jdr:missing"))
  }

  @Test
  fun chapterPagingIsOptInAndForwardsCursorAndExtras() = runTest {
    val recorded = RecordedEngine(
      mapOf(
        "search" to """[{"id":"b","bookTitle":"Book","cursor":"searchOnly","album":"test"}]""",
        "chapters" to
          """{"items":[{"id":"c","title":"Track","mediaMid":"media","anchor":"Singer","cover":"https://cdn.example.com/c.jpg"}],"nextCursor":"next"}""",
        "audio" to """"https://cdn.example.com/c.mp3"""",
      ),
    )
    val pagingPkg = pkg.copy(
      manifest = manifest.copy(
        sources = listOf(
          manifest.sources.single().copy(capabilities = listOf(voice.core.extension.engine.ExtensionSourceMeta.CAP_CHAPTER_PAGING)),
        ),
      ),
    )
    val backend = backendWith(recorded.responses, recorded, pagingPkg)
    assertTrue(backend.supportsChapterPaging("jdr:demo"))
    assertEquals(1, backend.search("jdr:demo", "Book").size)
    assertEquals(1, backend.chapterPage("jdr:demo", "b", 1, 30, null).items.size)
    val first = recorded.paramsByStage.getValue("chapters")
    assertTrue(first.contains("\"album\":\"test\""), first)
    assertFalse(first.contains("\"cursor\""), first)
    val result = backend.chapterPage("jdr:demo", "b", 2, 30, "opaque")
    assertEquals("next", result.nextCursor)
    assertEquals(31, result.items.single().order)
    assertEquals("Singer", result.items.single().artist)
    assertEquals("https://cdn.example.com/c.jpg", result.items.single().cover)
    assertTrue(recorded.paramsByStage.getValue("chapters").contains("\"cursor\":\"opaque\""))
    val _ = backend.resolveDirectUrl("jdr:demo", "b", "c")
    assertTrue(recorded.paramsByStage.getValue("audio").contains("media"))
  }

  @Test
  fun capturedTrackRetainsAudioAndSubtitleExtrasAcrossChapterRefresh() = runTest {
    val responses = mutableMapOf(
      "chapters" to """[{"id":"c","title":"Track","artist":"A","mediaMid":"original"}]""",
      "audio" to """"https://cdn.example.com/c.mp3"""",
      "subtitles" to """[{"start":0,"text":"line"}]""",
    )
    val recorded = RecordedEngine(responses)
    val backend = backendWith(responses, recorded, subtitlePkg)
    val chapter = backend.chapters("jdr:demo", "b").single()
    assertEquals("A", chapter.artist)
    assertEquals("", chapter.cover)
    val captured = backend.captureTrack("jdr:demo", "b", "c", 9)
    responses["chapters"] = """[{"id":"c","title":"Track","mediaMid":"updated"}]"""
    assertEquals("", backend.chapters("jdr:demo", "b").single().artist)

    assertEquals("https://cdn.example.com/c.mp3", captured.audio()?.url)
    assertEquals("line", captured.subtitles().single().text)
    for (stage in listOf("audio", "subtitles")) {
      assertTrue(recorded.paramsByStage.getValue(stage).contains("\"mediaMid\":\"original\""))
    }
    assertTrue(recorded.paramsByStage.getValue("audio").contains("\"order\":9"))
    val _ = backend.resolveDirectUrl("jdr:demo", "b", "c")
    assertTrue(recorded.paramsByStage.getValue("audio").contains("\"mediaMid\":\"updated\""))
  }

  @Test
  fun sourceChipsArePrefixed() = runTest {
    val backend = backendWith(emptyMap(), RecordedEngine(emptyMap()))
    assertEquals(true, backend.hasEnabledSources())
    val infos = backend.enabledSourceInfos()
    assertEquals(listOf(OnlineSourceInfo(name = "jdr:demo", displayName = "演示源", enabled = true)), infos)
  }

  @Test
  fun searchMapsStandardFields() = runTest {
    val recorded = RecordedEngine(
      mapOf(
        "search" to
          """[{"id":"7","bookTitle":"斗罗大陆","bookAnchor":"唐三","bookImage":"http://c/7.jpg",
              "bookDesc":"简介","count":323,"albumId":"7","custom":"keep"}]""",
      ),
    )
    val backend = backendWith(recorded.responses, recorded)
    val results = backend.search("jdr:demo", "斗罗")
    assertEquals(1, results.size)
    val result = results.single()
    assertEquals("jdr:demo", result.source)
    assertEquals("7", result.bookId)
    assertEquals("斗罗大陆", result.title)
    assertEquals("唐三", result.author)
    assertEquals(323, result.trackCount)
    assertTrue(recorded.paramsByStage.getValue("search").contains(""""keyword":"斗罗""""))
  }

  @Test
  fun chaptersAndAudioCarryForwardedFields() = runTest {
    val recorded = RecordedEngine(
      mapOf(
        "search" to """[{"id":"7","bookTitle":"斗罗大陆","albumId":"AL-7"}]""",
        "chapters" to """[{"chapter_id":"10","title":"第一章","order":1,"albumId":"AL-7"}]""",
        "audio" to """"https://cdn.example.com/10.mp3"""",
      ),
    )
    val backend = backendWith(recorded.responses, recorded)
    val searchResults = backend.search("jdr:demo", "斗罗")
    assertEquals(1, searchResults.size)
    val chapterList = backend.chapters("jdr:demo", "7")
    assertEquals(1, chapterList.size)
    val stream = backend.resolveDirectUrl("jdr:demo", "7", "10")

    assertEquals("https://cdn.example.com/10.mp3", stream?.url)
    val chaptersParams = recorded.paramsByStage.getValue("chapters")
    assertTrue(chaptersParams.contains("AL-7"), chaptersParams)
    assertTrue(chaptersParams.contains(""""bookId":"7""""))
    val audioParams = recorded.paramsByStage.getValue("audio")
    assertTrue(audioParams.contains("AL-7"), audioParams)
    assertTrue(audioParams.contains(""""chapterId":"10""""))
    assertTrue(audioParams.contains(""""order":1"""), audioParams)
  }

  @Test
  fun audioGetsThePersistedOrderWhenTheForwardedFieldsAreGone() = runTest {
    // 冷启动后 chapterExtras 是空的（进程内 LRU 活不过进程），集号只能靠 App
    // 持久化的 order 补上，否则源得自己从头一页页翻找
    val recorded = RecordedEngine(mapOf("audio" to """"https://cdn.example.com/10.mp3""""))
    val backend = backendWith(recorded.responses, recorded)

    val stream = backend.resolveDirectUrl("jdr:demo", "7", "10", 10)

    assertEquals("https://cdn.example.com/10.mp3", stream?.url)
    val audioParams = recorded.paramsByStage.getValue("audio")
    assertTrue(audioParams.contains(""""order":10"""), audioParams)
  }

  @Test
  fun theSourcesOwnOrderWinsOverTheFallback() = runTest {
    // 源自己声明过 order 就必须以源为准，App 的兜底值不能覆盖它
    val recorded = RecordedEngine(
      mapOf(
        "chapters" to """[{"chapter_id":"10","title":"第一章","order":3}]""",
        "audio" to """"https://cdn.example.com/10.mp3"""",
      ),
    )
    val backend = backendWith(recorded.responses, recorded)
    val _ = backend.chapters("jdr:demo", "7")

    val _ = backend.resolveDirectUrl("jdr:demo", "7", "10", 99)

    val audioParams = recorded.paramsByStage.getValue("audio")
    assertTrue(audioParams.contains(""""order":3"""), audioParams)
    assertFalse(audioParams.contains("99"), audioParams)
  }

  @Test
  fun missingSearchTitleFailsTheContract() = runTest {
    val recorded = RecordedEngine(mapOf("search" to """[{"id":"7"}]"""))
    val backend = backendWith(recorded.responses, recorded)
    val e = runCatching { backend.search("jdr:demo", "kw") }.exceptionOrNull()
    assertTrue(e is voice.core.extension.engine.SourceContractException, e?.toString())
  }
}
