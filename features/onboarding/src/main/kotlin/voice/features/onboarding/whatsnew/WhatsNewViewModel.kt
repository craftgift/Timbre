package voice.features.onboarding.whatsnew

import androidx.datastore.core.DataStore
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.launch
import voice.core.common.AppInfoProvider
import voice.core.common.DispatcherProvider
import voice.core.common.MainScope
import voice.core.data.store.WhatsNewSeenInstallStore
import voice.navigation.Destination
import voice.navigation.Navigator

@Inject
class WhatsNewViewModel(
  private val navigator: Navigator,
  private val appInfoProvider: AppInfoProvider,
  @WhatsNewSeenInstallStore
  private val seenInstallStore: DataStore<Long>,
  dispatcherProvider: DispatcherProvider,
) {

  private val scope = MainScope(dispatcherProvider)
  private var finishing = false

  fun finish() {
    if (finishing) return
    finishing = true
    scope.launch {
      seenInstallStore.updateData { appInfoProvider.installStamp }
      navigator.setRoot(Destination.BookOverview)
    }
  }
}
