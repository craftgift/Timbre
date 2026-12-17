package voice.features.bookOverview.onlineActions

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import voice.core.common.DispatcherProvider
import voice.core.data.BookId
import voice.core.online.OnlineBookCacheManager
import voice.core.online.OnlineChapterRefreshMode
import voice.core.online.OnlineChapterRefreshResult
import voice.core.online.OnlinePlaybackCatalog
import voice.features.bookOverview.bottomSheet.BottomSheetItem
import kotlin.test.Test
import kotlin.test.assertEquals

class OnlineBookActionsViewModelTest {

  private val bookId = BookId("online://test")

  @Test
  fun `paged book chooses music update and refreshes with replace`() = runTest {
    val catalog = mockk<OnlinePlaybackCatalog>()
    coEvery { catalog.supportsChapterPaging(bookId) } returns true
    coEvery { catalog.refreshChapters(bookId, OnlineChapterRefreshMode.Replace) } returns
      OnlineChapterRefreshResult.Replaced(total = 30)
    val model = model(catalog)

    model.onItemClick(bookId, BottomSheetItem.OnlineRefreshChapters)

    assertEquals(OnlineRefreshUiState.ChooseMode(bookId), model.refreshState.value)
    model.onSelectRefreshMode(OnlineChapterRefreshMode.Replace)
    assertEquals(OnlineRefreshUiState.Refreshing(bookId), model.refreshState.value)
    testScheduler.advanceUntilIdle()
    assertEquals(
      OnlineRefreshUiState.Result(bookId, OnlineChapterRefreshResult.Replaced(total = 30)),
      model.refreshState.value,
    )
    coVerify(exactly = 1) { val _ = catalog.refreshChapters(bookId, OnlineChapterRefreshMode.Replace) }
  }

  @Test
  fun `paged book chooses audiobook update and keeps preserve mode`() = runTest {
    val catalog = mockk<OnlinePlaybackCatalog>()
    coEvery { catalog.supportsChapterPaging(bookId) } returns true
    coEvery { catalog.refreshChapters(bookId, OnlineChapterRefreshMode.Preserve) } returns
      OnlineChapterRefreshResult.UpToDate(total = 120)
    val model = model(catalog)

    model.onItemClick(bookId, BottomSheetItem.OnlineRefreshChapters)
    model.onSelectRefreshMode(OnlineChapterRefreshMode.Preserve)

    testScheduler.advanceUntilIdle()
    assertEquals(
      OnlineRefreshUiState.Result(bookId, OnlineChapterRefreshResult.UpToDate(total = 120)),
      model.refreshState.value,
    )
    coVerify(exactly = 1) { val _ = catalog.refreshChapters(bookId, OnlineChapterRefreshMode.Preserve) }
  }

  @Test
  fun `non paged book refreshes directly without asking for a mode`() = runTest {
    val catalog = mockk<OnlinePlaybackCatalog>()
    coEvery { catalog.supportsChapterPaging(bookId) } returns false
    coEvery { catalog.refreshChapters(bookId, OnlineChapterRefreshMode.Preserve) } returns
      OnlineChapterRefreshResult.Updated(added = 1, total = 4)
    val model = model(catalog)

    model.onItemClick(bookId, BottomSheetItem.OnlineRefreshChapters)

    assertEquals(OnlineRefreshUiState.Refreshing(bookId), model.refreshState.value)
    testScheduler.advanceUntilIdle()
    assertEquals(
      OnlineRefreshUiState.Result(bookId, OnlineChapterRefreshResult.Updated(added = 1, total = 4)),
      model.refreshState.value,
    )
    coVerify(exactly = 1) { val _ = catalog.refreshChapters(bookId, OnlineChapterRefreshMode.Preserve) }
  }

  private fun kotlinx.coroutines.test.TestScope.model(catalog: OnlinePlaybackCatalog): OnlineBookActionsViewModel {
    val dispatcher = StandardTestDispatcher(testScheduler)
    return OnlineBookActionsViewModel(
      catalog = catalog,
      cacheManager = mockk<OnlineBookCacheManager>(relaxed = true),
      dispatcherProvider = DispatcherProvider(dispatcher, dispatcher, dispatcher),
    )
  }
}
