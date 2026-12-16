package voice.core.common

import kotlin.test.Test
import kotlin.test.assertEquals

class WebSessionCookiesTest {

  @Test
  fun `registrable domain handles plain and two-level suffixes`() {
    assertEquals("example.com", registrableDomain("music.example.com"))
    assertEquals("example.com.cn", registrableDomain("m.example.com.cn"))
    assertEquals("music.163.com", registrableDomain("y.music.163.com"))
    assertEquals("example.co.uk", registrableDomain("login.example.co.uk"))
    assertEquals("127.0.0.1", registrableDomain("127.0.0.1"))
  }

  @Test
  fun `cookie origins include the page and its registrable root`() {
    assertEquals(
      listOf("https://y.music.163.com/m/login", "https://music.163.com/"),
      cookieOrigins("https://y.music.163.com/m/login"),
    )
    assertEquals(
      listOf("https://m.example.com/login", "https://example.com/"),
      cookieOrigins("https://m.example.com/login"),
    )
  }

  @Test
  fun `merging cookie headers keeps the last value of each name`() {
    assertEquals(
      "a=drive; token=a=b=; b=2",
      mergeCookieHeaders(listOf("a=pan; token=a=b=", "a=drive; b=2")),
    )
    assertEquals("", mergeCookieHeaders(listOf(null, "")))
  }
}
