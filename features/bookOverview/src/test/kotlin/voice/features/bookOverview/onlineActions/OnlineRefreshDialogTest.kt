package voice.features.bookOverview.onlineActions

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.runner.RunWith
import voice.core.data.BookId
import voice.core.online.OnlineChapterRefreshMode
import voice.core.online.OnlineChapterRefreshResult
import kotlin.test.Test
import kotlin.test.assertEquals

@Suppress("DEPRECATION")
@RunWith(AndroidJUnit4::class)
class OnlineRefreshDialogTest {
  @get:Rule
  val composeRule = createComposeRule()

  private val bookId = BookId("online://test")

  @Test
  fun `mode chooser offers audiobook and music updates`() {
    var selected: OnlineChapterRefreshMode? = null
    composeRule.setContent {
      MaterialTheme {
        OnlineRefreshDialog(
          viewState = OnlineRefreshUiState.ChooseMode(bookId),
          onSelectMode = { selected = it },
          onDismiss = {},
        )
      }
    }

    composeRule.onNodeWithText("Choose how to refresh").assertIsDisplayed()
    composeRule.onNodeWithText("Audiobook update").performClick()
    assertEquals(OnlineChapterRefreshMode.Preserve, selected)

    composeRule.onNodeWithText("Music source update").performClick()
    assertEquals(OnlineChapterRefreshMode.Replace, selected)
  }

  @Test
  fun `replaced result reports the new list size`() {
    composeRule.setContent {
      MaterialTheme {
        OnlineRefreshDialog(
          viewState = OnlineRefreshUiState.Result(bookId, OnlineChapterRefreshResult.Replaced(total = 30)),
          onSelectMode = {},
          onDismiss = {},
        )
      }
    }

    composeRule.onNodeWithText("Updated to the latest list (30 items)").assertIsDisplayed()
  }
}
