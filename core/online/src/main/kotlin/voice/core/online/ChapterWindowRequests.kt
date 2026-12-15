package voice.core.online

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Only callers currently running or waiting for a book retain its lock. */
internal class ChapterWindowRequests {
  private class Entry {
    val mutex = Mutex()
    var callers = 0
  }

  private val active = mutableMapOf<String, Entry>()

  suspend fun <T> withLock(
    key: String,
    block: suspend (isCurrent: () -> Boolean) -> T,
  ): T {
    val entry = synchronized(this) { active.getOrPut(key) { Entry() }.also { it.callers++ } }
    try {
      return entry.mutex.withLock {
        block { synchronized(this) { active[key] === entry } }
      }
    } finally {
      synchronized(this) {
        if (--entry.callers == 0 && active[key] === entry) active.remove(key)
      }
    }
  }

  @Synchronized
  fun invalidate(key: String) {
    active.remove(key)
  }

  @Synchronized
  fun invalidateAll() {
    active.clear()
  }
}
