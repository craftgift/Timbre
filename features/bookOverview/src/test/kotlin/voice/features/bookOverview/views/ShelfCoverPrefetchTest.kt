package voice.features.bookOverview.views

import voice.core.data.BookId
import voice.features.bookOverview.overview.BookOverviewItemViewState
import voice.features.bookOverview.overview.BookOverviewLayoutMode
import kotlin.test.Test
import kotlin.test.assertEquals

class ShelfCoverPrefetchTest {
  @Test
  fun `grid prefetch is limited to visible rows and local files`() {
    val requests = shelfCoverPrefetchRequests(
      visibleBooks = listOf(
        book(1, "file:///books/one/cover.jpg"),
        book(2, "https://example.test/late.jpg"),
        book(3, "file:///books/three/cover.jpg"),
        book(4, "file:///books/four/cover.jpg"),
        book(5, "file:///books/five/cover.jpg"),
        book(6, "file:///books/six/cover.jpg"),
      ),
      layoutMode = BookOverviewLayoutMode.Grid,
      columns = 2,
      sizePx = 360,
    )

    assertEquals(
      listOf("file:///books/one/cover.jpg", "file:///books/three/cover.jpg", "file:///books/four/cover.jpg"),
      requests.map { it.uri },
    )
    assertEquals(listOf(360, 360, 360), requests.map { it.sizePx })
  }

  @Test
  fun `list prefetch ignores network covers and duplicate paths`() {
    val requests = shelfCoverPrefetchRequests(
      visibleBooks = listOf(
        book(1, "file:///books/one/cover.jpg"),
        book(2, "file:///books/one/cover.jpg"),
        book(3, "https://example.test/late.jpg"),
        book(4, "file:///books/four/cover.jpg"),
        book(5, "file:///books/five/cover.jpg"),
        book(6, "file:///books/six/cover.jpg"),
        book(7, "file:///books/seven/cover.jpg"),
      ),
      layoutMode = BookOverviewLayoutMode.List,
      columns = 1,
      sizePx = 152,
    )

    assertEquals(
      listOf("file:///books/one/cover.jpg", "file:///books/four/cover.jpg", "file:///books/five/cover.jpg", "file:///books/six/cover.jpg"),
      requests.map { it.uri },
    )
    assertEquals(listOf(152, 152, 152, 152), requests.map { it.sizePx })
  }

  @Test
  fun `warm up includes localized online covers before remote covers`() {
    val uris = shelfWarmUpCoverUris(
      localCovers = listOf("file:/data/user/0/app/files/bookCovers/local.png", null, ""),
      onlineCovers = listOf(
        "file:/data/user/0/app/files/online_covers/one.img",
        "https://example.test/remote.jpg",
        "file:/data/user/0/app/files/online_covers/one.img",
      ),
    )

    assertEquals(
      listOf(
        "file:/data/user/0/app/files/bookCovers/local.png",
        "file:/data/user/0/app/files/online_covers/one.img",
        "https://example.test/remote.jpg",
      ),
      uris,
    )
  }

  @Test
  fun `warm up keeps local file budget for localized covers`() {
    val uris = shelfWarmUpCoverUris(
      localCovers = listOf("https://example.test/local-remote.jpg"),
      onlineCovers = listOf("file:/online/one.img", "file:/online/two.img"),
      maxBooks = 2,
    )

    assertEquals(listOf("file:/online/one.img", "file:/online/two.img"), uris)
  }

  private fun book(
    id: Int,
    cover: String?,
  ) = BookOverviewItemViewState(
    id = BookId("file:///books/$id"),
    name = "Book $id",
    author = null,
    cover = cover,
    progress = 0f,
    remainingTime = "",
  )
}
