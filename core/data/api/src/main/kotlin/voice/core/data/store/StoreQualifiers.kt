package voice.core.data.store

import dev.zacsweers.metro.Qualifier

@Qualifier
public annotation class CurrentBookStore

/** 每本书各自的播放模式（bookId → PlaybackMode.ordinal），互不影响。 */
@Qualifier
public annotation class PlaybackModeStore

@Qualifier
public annotation class AutoRewindAmountStore

@Qualifier
public annotation class SeekTimeStore

@Qualifier
public annotation class BtSkipToChapterStore

@Qualifier
public annotation class AnalysisParallelismStore

@Qualifier
public annotation class SleepTimerPreferenceStore

@Qualifier
public annotation class GridModeStore

/** Whether the shelf may be swiped left to reveal the discover page. */
@Qualifier
public annotation class DiscoverPageStore

/** One-shot flag: the "swipe left for discover" hint was already shown. */
@Qualifier
public annotation class DiscoverHintShownStore

@Qualifier
public annotation class ThemeModeStore

@Qualifier
public annotation class ThemeColorSchemeStore

@Qualifier
public annotation class FadeOutStore

@Qualifier
public annotation class AmountOfBatteryOptimizationRequestedStore

@Qualifier
public annotation class ReviewDialogShownStore

@Qualifier
public annotation class AnalyticsConsentStore

@Qualifier
public annotation class DeveloperMenuUnlockedStore

/** The day (epoch day) of the last update check, so it runs once a day at most. */
@Qualifier
public annotation class UpdateLastCheckStore

/** The release the user dismissed, so its prompt does not come back. */
@Qualifier
public annotation class UpdateDismissedStore

/** The fingerprint of the announcement the user asked to never see again. */
@Qualifier
public annotation class AnnouncementDismissedStore

@Qualifier
public annotation class FeatureFlagOverridesStore

/** Whether the media notification shows chapter buttons instead of seek buttons. */
@Qualifier
public annotation class NotificationChapterButtonsStore

/**
 * The app version the "long press the play button to return to the player"
 * hint was last shown for, so it appears once per install and once per update.
 */
@Qualifier
public annotation class PlayButtonLongPressHintStore

/**
 * The package install stamp (lastUpdateTime) whose What's New pages were already
 * seen, so they open after every install or update, even when the version name
 * stays the same.
 */
@Qualifier
public annotation class WhatsNewSeenInstallStore
