package voice.features.onboarding.whatsnew

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import voice.core.common.rootGraphAs
import voice.core.ui.VoiceTheme
import voice.core.strings.R as StringsR

@Composable
fun WhatsNew(modifier: Modifier = Modifier) {
  val viewModel = retain<WhatsNewViewModel> {
    rootGraphAs<WhatsNewProvider>().whatsNewViewModel
  }
  val context = LocalContext.current
  val pages = remember { WhatsNewContent.load(context) }
  WhatsNew(
    pages = pages,
    onFinish = viewModel::finish,
    modifier = modifier,
  )
}

@Composable
internal fun WhatsNew(
  pages: List<WhatsNewPage>,
  onFinish: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val currentOnFinish by rememberUpdatedState(onFinish)
  if (pages.isEmpty()) {
    LaunchedEffect(Unit) { currentOnFinish() }
    Box(modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface))
    return
  }
  val pagerState = rememberPagerState(pageCount = { pages.size })
  val coroutineScope = rememberCoroutineScope()
  BackHandler(enabled = pagerState.currentPage > 0) {
    coroutineScope.launch {
      pagerState.animateScrollToPage(pagerState.currentPage - 1)
    }
  }
  HorizontalPager(
    state = pagerState,
    modifier = modifier.fillMaxSize(),
  ) { pageIndex ->
    WhatsNewPageContent(
      page = pages[pageIndex],
      pageIndex = pageIndex,
      pageCount = pages.size,
      onFinish = onFinish,
    )
  }
}

@Composable
internal fun WhatsNewPageContent(
  page: WhatsNewPage,
  pageIndex: Int,
  pageCount: Int,
  onFinish: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val colors = MaterialTheme.colorScheme
  BoxWithConstraints(
    modifier = modifier
      .fillMaxSize()
      .background(colors.surface),
  ) {
    val heroHeight = (maxHeight * 0.33f).coerceIn(196.dp, 244.dp)

    Box(
      modifier = Modifier
        .fillMaxWidth()
        .height(heroHeight)
        .drawBehind {
          drawRect(
            brush = Brush.linearGradient(
              colors = HeroGradient,
              start = Offset(size.width, 0f),
              end = Offset(0f, size.height),
            ),
          )
          drawCircle(
            color = Color.White.copy(alpha = 0.06f),
            radius = 92.dp.toPx(),
            center = Offset(size.width + 18.dp.toPx(), -28.dp.toPx()),
          )
          drawCircle(
            color = Color.White.copy(alpha = 0.05f),
            radius = 60.dp.toPx(),
            center = Offset(-18.dp.toPx(), size.height + 18.dp.toPx()),
          )
        },
    ) {
      Image(
        painter = painterResource(id = page.artwork),
        contentDescription = null,
        contentScale = ContentScale.Fit,
        modifier = Modifier
          .matchParentSize()
          .padding(start = 40.dp, end = 40.dp, top = 44.dp, bottom = 14.dp),
      )
    }

    Column(
      modifier = Modifier
        .fillMaxSize()
        .padding(top = heroHeight - 26.dp)
        .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
        .background(colors.surface)
        .navigationBarsPadding(),
    ) {
      Column(
        modifier = Modifier
          .weight(1f)
          .verticalScroll(rememberScrollState())
          .padding(start = 22.dp, end = 22.dp, top = 18.dp),
      ) {
        Text(
          text = page.tag,
          color = colors.primary,
          style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
        )
        Spacer(Modifier.height(5.dp))
        Text(
          text = page.title,
          color = colors.onSurface,
          style = MaterialTheme.typography.headlineSmall.copy(
            fontWeight = FontWeight.ExtraBold,
            lineHeight = 30.sp,
          ),
        )
        Spacer(Modifier.height(6.dp))
        Text(
          text = page.lead,
          color = colors.onSurfaceVariant,
          style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 21.sp),
        )
        Spacer(Modifier.height(14.dp))
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
          page.items.forEach { item ->
            FeatureCard(item)
          }
        }
        Spacer(Modifier.height(11.dp))
        Text(
          text = page.note,
          color = colors.onSurfaceVariant.copy(alpha = 0.78f),
          style = MaterialTheme.typography.bodySmall.copy(lineHeight = 17.sp),
        )
        Spacer(Modifier.height(6.dp))
      }
      if (pageIndex == pageCount - 1) {
        Button(
          onClick = onFinish,
          shape = RoundedCornerShape(50),
          contentPadding = PaddingValues(vertical = 12.dp),
          modifier = Modifier
            .fillMaxWidth()
            .padding(start = 22.dp, end = 22.dp, top = 8.dp)
            .heightIn(min = 48.dp),
        ) {
          Text(
            text = stringResource(StringsR.string.onboarding_whats_new_start),
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
          )
        }
      }
      PagerIndicator(
        pageIndex = pageIndex,
        pageCount = pageCount,
        modifier = Modifier
          .align(Alignment.CenterHorizontally)
          .padding(top = 10.dp, bottom = 18.dp),
      )
    }
  }
}

@Composable
private fun PagerIndicator(
  pageIndex: Int,
  pageCount: Int,
  modifier: Modifier = Modifier,
) {
  Row(
    modifier = modifier,
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(7.dp),
  ) {
    repeat(pageCount) { index ->
      val active = index == pageIndex
      Box(
        modifier = Modifier
          .width(if (active) 26.dp else 16.dp)
          .height(5.dp)
          .clip(RoundedCornerShape(50))
          .background(
            if (active) {
              MaterialTheme.colorScheme.primary
            } else {
              MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.28f)
            },
          ),
      )
    }
  }
}

@Composable
private fun FeatureCard(
  item: WhatsNewItem,
  modifier: Modifier = Modifier,
) {
  Row(
    modifier = modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(14.dp))
      .background(MaterialTheme.colorScheme.surfaceContainerLow)
      .padding(horizontal = 12.dp, vertical = 11.dp),
    horizontalArrangement = Arrangement.spacedBy(11.dp),
  ) {
    Box(
      modifier = Modifier
        .size(30.dp)
        .clip(RoundedCornerShape(10.dp))
        .background(MaterialTheme.colorScheme.surface),
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        painter = painterResource(item.icon),
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(17.dp),
      )
    }
    Column(modifier = Modifier.weight(1f)) {
      Text(
        text = item.title,
        style = MaterialTheme.typography.titleSmall.copy(
          fontWeight = FontWeight.Bold,
          lineHeight = 19.sp,
        ),
        color = MaterialTheme.colorScheme.onSurface,
      )
      Spacer(Modifier.height(2.dp))
      Text(
        text = item.description,
        style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

private val HeroGradient = listOf(
  Color(0xFF3E74D6),
  Color(0xFF0B4AA3),
  Color(0xFF00327A),
)

@Composable
@Preview(widthDp = 360, heightDp = 780)
private fun WhatsNewPreview() {
  val context = LocalContext.current
  val pages = remember { WhatsNewContent.load(context) }
  VoiceTheme {
    WhatsNewPageContent(
      page = pages.first(),
      pageIndex = 0,
      pageCount = pages.size,
      onFinish = {},
    )
  }
}
