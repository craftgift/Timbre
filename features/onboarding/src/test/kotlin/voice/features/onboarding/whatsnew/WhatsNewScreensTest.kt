package voice.features.onboarding.whatsnew

import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import voice.core.ui.VoiceTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class WhatsNewScreensTest {

  @get:Rule
  val composeRule = createComposeRule()

  private fun pages() = WhatsNewContent.load(ApplicationProvider.getApplicationContext<Context>())

  @Test
  fun `bundled config has three pages with distinct artwork and filled items`() {
    val pages = pages()
    assertEquals(3, pages.size)
    assertEquals(3, pages.map { it.artwork }.toSet().size)
    pages.forEach { page ->
      assertTrue(page.tag.isNotBlank())
      assertTrue(page.title.isNotBlank())
      assertTrue(page.lead.isNotBlank())
      assertTrue(page.note.isNotBlank())
      assertEquals(3, page.items.size)
      page.items.forEach { item ->
        assertTrue(item.icon != 0)
        assertTrue(item.title.isNotBlank())
        assertTrue(item.description.isNotBlank())
      }
    }
  }

  @Test
  @Config(qualifiers = "zh-rCN")
  fun `localized chinese config loads`() {
    val pages = pages()
    assertEquals("接口源能听歌和电台了", pages[0].title)
    assertEquals("接口源支持登录了", pages[1].title)
    assertEquals("把单集收藏到文件夹", pages[2].title)
  }

  @Test
  fun `malformed config yields no pages`() {
    assertTrue(WhatsNewContent.parse("{not json").isEmpty())
  }

  @Test
  fun `empty config finishes instead of getting stuck`() {
    var finished = 0
    composeRule.setContent {
      VoiceTheme {
        WhatsNew(pages = emptyList(), onFinish = { finished++ })
      }
    }
    composeRule.waitForIdle()
    assertEquals(1, finished)
  }

  @Test
  fun `first page lists music radio and stream without buttons`() {
    val pages = pages()
    composeRule.setContent {
      VoiceTheme {
        WhatsNewPageContent(
          page = pages[0],
          pageIndex = 0,
          pageCount = pages.size,
          onFinish = {},
        )
      }
    }

    composeRule.onNodeWithText("Online sources can play music and radio now").assertExists()
    composeRule.onNodeWithText("Music sources").assertExists()
    composeRule.onNodeWithText("Live radio").assertExists()
    composeRule.onNodeWithText("Load as you listen").assertExists()
    composeRule.onNodeWithText("Next").assertDoesNotExist()
    composeRule.onNodeWithText("Skip").assertDoesNotExist()
    composeRule.onNodeWithText("Get Started").assertDoesNotExist()
  }

  @Test
  fun `last page offers start button only`() {
    val pages = pages()
    var started = 0
    composeRule.setContent {
      VoiceTheme {
        WhatsNewPageContent(
          page = pages.last(),
          pageIndex = pages.lastIndex,
          pageCount = pages.size,
          onFinish = { started++ },
        )
      }
    }

    composeRule.onNodeWithText("Save episodes to a folder").assertExists()
    composeRule.onNodeWithText("Tap and hold").assertExists()
    composeRule.onNodeWithText("Playback mode").assertExists()
    composeRule.onNodeWithText("Home screen widget").assertExists()
    composeRule.onNodeWithText("Skip").assertDoesNotExist()
    composeRule.onNodeWithText("Next").assertDoesNotExist()
    composeRule.onNodeWithText("Get Started").performClick()
    assertEquals(1, started)
  }

  @Test
  fun `swiping to the last page and tapping start finishes`() {
    val pages = pages()
    var finished = 0
    composeRule.setContent {
      VoiceTheme {
        WhatsNew(pages = pages, onFinish = { finished++ })
      }
    }

    composeRule.onNodeWithText("Online sources can play music and radio now").assertExists()
    composeRule.onNodeWithText("Get Started").assertDoesNotExist()
    composeRule.onRoot().performTouchInput { swipeLeft() }
    composeRule.waitForIdle()
    composeRule.onNodeWithText("Online sources can sign in now").assertExists()
    composeRule.onNodeWithText("Get Started").assertDoesNotExist()
    composeRule.onRoot().performTouchInput { swipeLeft() }
    composeRule.waitForIdle()
    composeRule.onNodeWithText("Save episodes to a folder").assertExists()
    assertEquals(0, finished)

    composeRule.onNodeWithText("Get Started").performClick()
    composeRule.waitForIdle()
    assertEquals(1, finished)
  }
}
