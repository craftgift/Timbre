package voice.features.onboarding.whatsnew

import androidx.navigation3.runtime.NavEntry
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.IntoSet
import dev.zacsweers.metro.Provides
import voice.navigation.Destination
import voice.navigation.NavEntryProvider

@ContributesTo(AppScope::class)
interface WhatsNewProvider {

  val whatsNewViewModel: WhatsNewViewModel

  @Provides
  @IntoSet
  fun whatsNewNavEntryProvider(): NavEntryProvider<*> = NavEntryProvider<Destination.WhatsNew> { key ->
    NavEntry(key) {
      WhatsNew()
    }
  }
}
