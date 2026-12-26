@file:OptIn(ExperimentalMaterial3Api::class)

package dev.cloudtv.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.cloudtv.app.BrowseError
import dev.cloudtv.app.Browser
import dev.cloudtv.app.R
import dev.cloudtv.core.MediaEntry
import kotlinx.coroutines.launch

/** Decelerates like something with weight. Used for everything that arrives. */
val Arrive = CubicBezierEasing(0.16f, 1f, 0.3f, 1f)

class AddActions(
    val cloud: (id: String) -> Unit = {},
    val phoneFolder: () -> Unit = {},
    val phoneVideos: () -> Unit = {},
)

/** The places movies can come from. Online services first, because they cannot be guessed. */
@Composable
fun AddChoices(clouds: List<CloudOption>, actions: AddActions, modifier: Modifier = Modifier) {
    val count = clouds.size + 2
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        clouds.forEachIndexed { index, cloud ->
            GroupRow(
                cloud.icon, stringResource(cloud.name),
                stringResource(if (cloud.connecting) R.string.connecting else R.string.add_cloud_detail),
                groupShape(index, count), onClick = { if (!cloud.connecting) actions.cloud(cloud.id) },
            ) {
                if (cloud.connecting) CircularProgressIndicator(Modifier.padding(end = 12.dp).size(24.dp), strokeWidth = 2.5.dp) else Chevron()
            }
        }
        GroupRow(
            R.drawable.ic_folder, stringResource(R.string.add_phone_folder), stringResource(R.string.add_phone_folder_detail),
            groupShape(clouds.size, count), onClick = actions.phoneFolder,
        ) { Chevron() }
        GroupRow(
            R.drawable.ic_movie, stringResource(R.string.add_phone_videos), stringResource(R.string.add_phone_videos_detail),
            groupShape(count - 1, count), onClick = actions.phoneVideos,
        ) { Chevron() }
    }
}

@Composable
private fun Chevron() =
    Icon(painterResource(R.drawable.ic_chevron), null, Modifier.padding(end = 12.dp).size(24.dp), tint = MaterialTheme.colorScheme.outline)

/** Opens to its full height at once. Half a sheet would only hide choices. */
@Composable
private fun openSheet() = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded))

/** Lets the sheet slide away before what was tapped happens. A second tap meanwhile does nothing. */
@Composable
private fun SheetState.leaving(onGone: () -> Unit): (then: () -> Unit) -> Unit {
    val scope = rememberCoroutineScope()
    var left by remember { mutableStateOf(false) }
    return { then ->
        if (!left) {
            left = true
            scope.launch { hide() }.invokeOnCompletion {
                onGone()
                then()
            }
        }
    }
}

@Composable
fun AddSheet(clouds: List<CloudOption>, actions: AddActions, onDismiss: () -> Unit) {
    val sheet = openSheet()
    val leave = sheet.leaving(onDismiss)
    ModalBottomSheet(onDismiss, sheetState = sheet, containerColor = MaterialTheme.colorScheme.background) {
        Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 24.dp).navigationBarsPadding()) {
            Text(
                stringResource(R.string.add_source_title), Modifier.padding(bottom = 16.dp).semantics { heading() },
                style = MaterialTheme.typography.headlineSmall,
            )
            AddChoices(
                clouds,
                AddActions({ id -> leave { actions.cloud(id) } }, { leave(actions.phoneFolder) }, { leave(actions.phoneVideos) }),
            )
        }
    }
}

/** The permission is broader than its use, so that is said before the provider's own screen appears. */
@Composable
fun ConnectSheet(name: String, explanation: String, onContinue: () -> Unit, onDismiss: () -> Unit) {
    val sheet = openSheet()
    val leave = sheet.leaving(onDismiss)
    ModalBottomSheet(onDismiss, sheetState = sheet, containerColor = MaterialTheme.colorScheme.background) {
        Column(Modifier.padding(horizontal = 20.dp).navigationBarsPadding(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(
                stringResource(R.string.connect_title, name), Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(explanation, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ leave(onContinue) }, Modifier.fillMaxWidth().heightIn(min = 56.dp)) { Text(stringResource(R.string.continue_label)) }
                OutlinedButton({ leave {} }, Modifier.fillMaxWidth().heightIn(min = 56.dp)) { Text(stringResource(R.string.cancel)) }
            }
        }
    }
}

class ChooserActions(
    val open: (MediaEntry) -> Unit = {},
    val back: () -> Unit = {},
    val choose: () -> Unit = {},
    val retry: () -> Unit = {},
    val reconnect: () -> Unit = {},
)

/** Walks through an online provider one folder at a time. */
@Composable
fun FolderChooser(path: List<Browser.Crumb>, level: Browser.Level, canChoose: Boolean, actions: ChooserActions) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        path.lastOrNull()?.title ?: stringResource(R.string.choose_folder_title),
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(actions.back) { Icon(painterResource(R.drawable.ic_back), stringResource(R.string.back)) }
                },
            )
        },
        bottomBar = {
            Column(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val videos = (level as? Browser.Level.Loaded)?.videos ?: 0
                val hint = if (path.size > 1) pluralStringResource(R.plurals.videos, videos, videos) else stringResource(R.string.open_a_folder)
                Text(hint, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(actions.choose, Modifier.fillMaxWidth().heightIn(min = 64.dp), enabled = canChoose) {
                    Text(stringResource(R.string.use_this_folder), style = MaterialTheme.typography.titleMedium)
                }
            }
        },
    ) { inner ->
        AnimatedContent(
            path to level, Modifier.padding(inner).fillMaxSize(),
            transitionSpec = {
                // Deeper folders come from the right and the way back from the left.
                val side = (targetState.first.size - initialState.first.size).coerceIn(-1, 1)
                (fadeIn(tween(220, 60)) + slideInHorizontally(tween(360, 0, Arrive)) { side * it / 6 }) togetherWith fadeOut(tween(90))
            },
            label = "folder",
        ) { (_, shown) ->
            when (shown) {
                Browser.Level.Loading -> LoadingRows()
                is Browser.Level.Failed -> when (shown.reason) {
                    BrowseError.ACCESS_LOST -> Note(stringResource(R.string.browse_access_lost)) {
                        OutlinedButton(actions.reconnect, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.reconnect)) }
                    }
                    BrowseError.RATE_LIMITED -> Note(stringResource(R.string.browse_rate_limited)) {
                        OutlinedButton(actions.retry, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.retry)) }
                    }
                    BrowseError.UNAVAILABLE -> Note(stringResource(R.string.browse_unavailable)) {
                        OutlinedButton(actions.retry, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.retry)) }
                    }
                    BrowseError.OFFLINE -> Note(stringResource(R.string.browse_failed)) {
                        OutlinedButton(actions.retry, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.retry)) }
                    }
                }
                is Browser.Level.Loaded ->
                    if (shown.folders.isEmpty()) Note(stringResource(R.string.no_folders)) else Folders(shown.folders, actions.open)
            }
        }
    }
}

@Composable
private fun Folders(folders: List<MediaEntry>, open: (MediaEntry) -> Unit) = LazyColumn(
    Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp),
) {
    itemsIndexed(folders, key = { _, folder -> folder.id }) { index, folder ->
        GroupRow(R.drawable.ic_folder, folder.title, null, groupShape(index, folders.size), onClick = { open(folder) }) { Chevron() }
    }
}

@Composable
private fun Note(text: String, action: @Composable () -> Unit = {}) = Column(
    Modifier.fillMaxSize().padding(32.dp), Arrangement.spacedBy(16.dp, Alignment.CenterVertically), Alignment.CenterHorizontally,
) {
    Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    action()
}

/** The shape of what is coming, so the list does not jump into place. */
@Composable
private fun LoadingRows() {
    val alpha by rememberInfiniteTransition(label = "loading")
        .animateFloat(0.45f, 1f, infiniteRepeatable(tween(800), RepeatMode.Reverse), label = "alpha")
    Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        repeat(5) { index ->
            Box(
                Modifier.fillMaxWidth().height(76.dp).graphicsLayer { this.alpha = alpha }
                    .background(MaterialTheme.colorScheme.surfaceContainer, groupShape(index, 5)),
            )
        }
    }
}
