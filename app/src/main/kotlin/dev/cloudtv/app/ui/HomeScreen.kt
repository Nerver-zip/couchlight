@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package dev.cloudtv.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.cloudtv.app.CloudProvider
import dev.cloudtv.app.Contents
import dev.cloudtv.app.Problem
import dev.cloudtv.app.R
import dev.cloudtv.app.ShareState
import dev.cloudtv.app.SourceRow
import dev.cloudtv.app.titleOf
import dev.cloudtv.core.Viewer
import kotlinx.coroutines.delay

/** Everything the home screen can ask for. */
class HomeActions(
    val share: () -> Unit = {},
    val stop: () -> Unit = {},
    val add: () -> Unit = {},
    val remove: (id: String) -> Unit = {},
    /** Chooses a place again after its access ended, or tries it once more. */
    val repair: (SourceRow) -> Unit = {},
    val settings: () -> Unit = {},
    val sources: AddActions = AddActions(),
)

fun modeOf(state: ShareState, empty: Boolean): TvMode = when (state) {
    is ShareState.Off -> if (empty || state.problem != null) TvMode.STANDBY else TvMode.READY
    ShareState.Starting -> TvMode.STARTING
    is ShareState.On -> when {
        state.playback?.paused == true -> TvMode.PAUSED
        state.playback != null -> TvMode.PLAYING
        state.viewer != Viewer.NONE -> TvMode.CONNECTED
        else -> TvMode.WAITING
    }
}

/** The only screen most people ever see: the television, what it shows, and one button. */
@Composable
fun HomeScreen(
    share: ShareState,
    sources: List<SourceRow>,
    clouds: List<CloudOption>,
    actions: HomeActions,
    snackbar: SnackbarHostState,
) {
    // Nothing is ready when every place has a problem, whatever ended the last share.
    val stuck = sources.takeIf { rows -> rows.all { it.problem != null } }?.firstOrNull()?.problem
    val shown = if (share == ShareState.Off() && stuck != null) ShareState.Off(stuck) else share
    BoxWithConstraints {
        val wide = maxWidth >= 600.dp
        val button = @Composable { modifier: Modifier ->
            AnimatedVisibility(
                sources.isNotEmpty() || share !is ShareState.Off,
                enter = expandVertically(tween(300)) + fadeIn(tween(300)),
                exit = shrinkVertically(tween(200)) + fadeOut(tween(120)),
            ) { ShareButton(share, actions, modifier) }
        }
        Scaffold(
            topBar = { HomeBar(actions.settings) },
            snackbarHost = { SnackbarHost(snackbar) },
            bottomBar = { if (!wide) button(Modifier.navigationBarsPadding().padding(horizontal = 20.dp)) },
            contentWindowInsets = WindowInsets.safeDrawing,
        ) { inner ->
            if (wide) {
                Row(Modifier.padding(inner).padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(40.dp)) {
                    Column(Modifier.weight(1f).fillMaxHeight().padding(bottom = 16.dp), Arrangement.Center, Alignment.CenterHorizontally) {
                        // In a short window the words come first and the television takes what is left.
                        TestCardTv(modeOf(shown, sources.isEmpty()), Modifier.weight(1f, fill = false).widthIn(max = 460.dp))
                        Spacer(Modifier.height(20.dp))
                        Status(shown, sources.isEmpty(), Modifier.verticalScroll(rememberScrollState()))
                    }
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 16.dp)) {
                            places(share, sources, clouds, actions)
                        }
                        button(Modifier)
                    }
                }
            } else {
                LazyColumn(
                    Modifier.padding(inner).fillMaxSize(),
                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 24.dp),
                ) {
                    item(key = "tv") {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            TestCardTv(modeOf(shown, sources.isEmpty()), Modifier.widthIn(max = 460.dp).fillMaxWidth().padding(horizontal = 12.dp))
                            Spacer(Modifier.height(24.dp))
                            Status(shown, sources.isEmpty())
                            Spacer(Modifier.height(28.dp))
                        }
                    }
                    places(share, sources, clouds, actions)
                }
            }
        }
    }
}

@Composable
private fun HomeBar(settings: () -> Unit) = TopAppBar(
    title = { Text(stringResource(R.string.app_name), Modifier.padding(start = 4.dp), style = MaterialTheme.typography.titleMedium) },
    actions = {
        IconButton(settings) { Icon(painterResource(R.drawable.ic_settings), stringResource(R.string.settings)) }
    },
)

/** What is going on, in words. */
@Composable
private fun Status(share: ShareState, empty: Boolean, modifier: Modifier = Modifier) {
    // Starting usually takes a moment only. Its words would flash by, so they wait.
    var told by remember { mutableStateOf(share) }
    LaunchedEffect(share) {
        if (share is ShareState.Starting) delay(400)
        told = share
    }
    AnimatedContent(
        words(told, empty),
        modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        transitionSpec = {
            (fadeIn(tween(260, 90)) + slideInVertically(tween(420, 60, Arrive)) { it / 5 }) togetherWith fadeOut(tween(90))
        },
        label = "status",
    ) { (title, body) ->
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                title, Modifier.semantics { heading() }.testTag("headline"),
                style = MaterialTheme.typography.headlineMedium, maxLines = 3, overflow = TextOverflow.Ellipsis,
            )
            Text(body, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private const val NO_BREAK_SPACE = '\u00A0'

private data class Words(val title: String, val body: AnnotatedString)

@Composable
private fun words(share: ShareState, empty: Boolean): Words {
    @Composable
    fun plain(title: Int, body: Int) = Words(stringResource(title), AnnotatedString(stringResource(body)))
    return when (share) {
        is ShareState.Off -> {
            val problem = share.problem
            when {
                problem != null -> plain(problem.title, problem.message)
                empty -> plain(R.string.headline_empty, R.string.body_empty)
                else -> plain(R.string.headline_ready, R.string.body_ready)
            }
        }
        ShareState.Starting -> plain(R.string.starting_title, R.string.starting_body)
        is ShareState.On -> {
            val playback = share.playback
            when {
                playback != null -> Words(
                    titleOf(playback.title),
                    AnnotatedString(stringResource(if (playback.paused) R.string.paused_on_tv else R.string.playing_on_tv)),
                )
                share.viewer == Viewer.LG_TV -> Words(stringResource(R.string.headline_connected), named(R.string.body_connected, share.name))
                share.viewer == Viewer.DEVICE -> plain(R.string.headline_connected_device, R.string.body_connected_device)
                else -> Words(stringResource(R.string.headline_waiting), named(R.string.body_waiting, share.name))
            }
        }
    }
}

private fun LazyListScope.places(share: ShareState, sources: List<SourceRow>, clouds: List<CloudOption>, actions: HomeActions) {
    if (sources.isEmpty()) {
        item(key = "choices") { AddChoices(clouds, actions.sources, Modifier.animateItem()) }
        return
    }
    item(key = "title") {
        Text(
            stringResource(R.string.sources_title),
            Modifier.animateItem().padding(bottom = 12.dp).semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
        )
    }
    itemsIndexed(sources, key = { _, row -> row.ref.id }) { index, row ->
        SourceItem(row, groupShape(index, sources.size + 1), actions, Modifier.animateItem().padding(bottom = 3.dp))
    }
    item(key = "add") {
        GroupRow(
            R.drawable.ic_add, stringResource(R.string.add_source), null, groupShape(sources.size, sources.size + 1),
            Modifier.animateItem(), onClick = actions.add,
        )
    }
    item(key = "note") {
        val metered = (share as? ShareState.On)?.metered == true
        Column(Modifier.animateItem().padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (metered) Text(stringResource(R.string.metered), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            Text(
                stringResource(R.string.privacy_note), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SourceItem(row: SourceRow, shape: Shape, actions: HomeActions, modifier: Modifier) {
    val title = row.ref.title.ifEmpty { stringResource(R.string.single_videos) }
    val problem = row.problem
    GroupRow(
        icon = if (problem != null) R.drawable.ic_problem else row.icon,
        title = title,
        detail = if (problem != null) stringResource(problem.inRow) else "${stringResource(row.provider)} · ${contents(row.contents)}",
        shape = shape,
        modifier = modifier,
        detailColor = if (problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        onClick = if (problem != null) ({ actions.repair(row) }) else null,
    ) {
        IconButton({ actions.remove(row.ref.id) }) {
            Icon(
                painterResource(R.drawable.ic_close), stringResource(R.string.remove_source, title),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun contents(contents: Contents?): String {
    if (contents == null) return stringResource(R.string.counting)
    if (contents.videos == 0 && contents.folders == 0) return stringResource(R.string.empty_folder)
    return listOfNotNull(
        contents.videos.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.videos, it, it) },
        contents.folders.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.folders, it, it) },
    ).joinToString { it.replace(' ', NO_BREAK_SPACE) } // A number stays on the line of its noun.
}

@Composable
private fun ShareButton(share: ShareState, actions: HomeActions, modifier: Modifier) {
    val haptics = LocalHapticFeedback.current
    val off = share is ShareState.Off
    val colors = MaterialTheme.colorScheme
    val container by animateColorAsState(if (off) colors.primary else colors.surfaceContainerHighest, tween(300), label = "button")
    val content by animateColorAsState(if (off) colors.onPrimary else colors.onSurface, tween(300), label = "label")
    Row(
        modifier.fillMaxWidth().padding(top = 8.dp, bottom = 16.dp),
        horizontalArrangement = Arrangement.Center,
    ) {
        Button(
            onClick = {
                haptics.performHapticFeedback(if (off) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
                if (off) actions.share() else actions.stop()
            },
            shapes = ButtonDefaults.shapes(RoundedCornerShape(32.dp), RoundedCornerShape(18.dp)),
            modifier = Modifier.widthIn(max = 460.dp).fillMaxWidth().heightIn(min = 64.dp).testTag("share"),
            colors = ButtonDefaults.buttonColors(container, content),
        ) {
            AnimatedContent(
                off, transitionSpec = { fadeIn(tween(200, 80)) togetherWith fadeOut(tween(80)) }, label = "action",
            ) { isOff ->
                Text(stringResource(if (isOff) R.string.share else R.string.stop_sharing), style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

/** Kept apart from [CloudProvider], so the screens can be shown without a real login. */
data class CloudOption(val id: String, val name: Int, val icon: Int, val connecting: Boolean = false)

fun optionOf(provider: CloudProvider, connecting: Boolean) = CloudOption(provider.id, provider.name, provider.icon, connecting)

/** What a tap on a troubled place should do. */
fun needsNewChoice(problem: Problem?) = problem == Problem.ACCESS_LOST || problem == Problem.DOWNLOADS_FIRST
