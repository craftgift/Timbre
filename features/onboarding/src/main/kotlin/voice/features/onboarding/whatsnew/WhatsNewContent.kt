package voice.features.onboarding.whatsnew

import android.content.Context
import androidx.annotation.DrawableRes
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import voice.core.logging.api.Logger
import voice.features.onboarding.R as OnboardingR

internal data class WhatsNewItem(
  @DrawableRes val icon: Int,
  val title: String,
  val description: String,
)

internal data class WhatsNewPage(
  val tag: String,
  val title: String,
  val lead: String,
  val items: List<WhatsNewItem>,
  val note: String,
  @DrawableRes val artwork: Int,
)

/**
 * Reads the three pages from `res/raw/whats_new.json` (and its localized
 * `raw-zh-rCN` variant). A new release only swaps the three illustrations
 * `whats_new_1` / `whats_new_2` / `whats_new_3` and edits that JSON; no Kotlin
 * has to change.
 */
internal object WhatsNewContent {

  private val json = Json { ignoreUnknownKeys = true }

  private val artwork = listOf(
    OnboardingR.drawable.whats_new_1,
    OnboardingR.drawable.whats_new_2,
    OnboardingR.drawable.whats_new_3,
  )

  private val fallbackIcon = OnboardingR.drawable.ic_whats_new_check

  private val icons = mapOf(
    "music" to OnboardingR.drawable.ic_whats_new_music,
    "radio" to OnboardingR.drawable.ic_whats_new_radio,
    "stream" to OnboardingR.drawable.ic_whats_new_stream,
    "key" to OnboardingR.drawable.ic_whats_new_key,
    "check" to fallbackIcon,
    "shield" to OnboardingR.drawable.ic_whats_new_shield,
    "folder" to OnboardingR.drawable.ic_whats_new_folder,
    "mode" to OnboardingR.drawable.ic_whats_new_mode,
    "widget" to OnboardingR.drawable.ic_whats_new_widget,
  )

  fun load(context: Context): List<WhatsNewPage> {
    val source = runCatching {
      context.resources.openRawResource(OnboardingR.raw.whats_new)
        .bufferedReader()
        .use { it.readText() }
    }.getOrElse { error ->
      Logger.w(error, "Could not read the What's New pages")
      return emptyList()
    }
    return parse(source)
  }

  internal fun parse(source: String): List<WhatsNewPage> {
    val config = runCatching {
      json.decodeFromString(WhatsNewConfig.serializer(), source)
    }.getOrElse { error ->
      Logger.w(error, "Could not parse the What's New pages")
      return emptyList()
    }
    return config.pages.mapIndexed { index, page ->
      WhatsNewPage(
        tag = page.tag,
        title = page.title,
        lead = page.lead,
        items = page.items.map { item ->
          WhatsNewItem(
            icon = icons[item.icon] ?: fallbackIcon,
            title = item.title,
            description = item.desc,
          )
        },
        note = page.note,
        artwork = artwork.getOrElse(index) { artwork.last() },
      )
    }
  }
}

@Serializable
private data class WhatsNewConfig(val pages: List<WhatsNewPageConfig>)

@Serializable
private data class WhatsNewPageConfig(
  val tag: String,
  val title: String,
  val lead: String,
  val items: List<WhatsNewItemConfig>,
  val note: String,
)

@Serializable
private data class WhatsNewItemConfig(
  val icon: String,
  val title: String,
  val desc: String,
)
