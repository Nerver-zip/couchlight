package dev.cloudtv.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.cloudtv.app.AuthLaunch
import dev.cloudtv.app.CloudProvider
import dev.cloudtv.app.HomeModel
import dev.cloudtv.app.Message
import dev.cloudtv.app.R
import dev.cloudtv.app.SourceRef
import dev.cloudtv.app.app
import kotlinx.coroutines.flow.collectLatest

private enum class Place { HOME, SETTINGS, CHOOSER }

/** Connects the model to the screens and moves between them. */
@Composable
fun AppRoot(
    model: HomeModel,
    version: String,
    onShare: () -> Unit,
    /** Gets the folder to begin at, when a known one is chosen again. */
    onPickFolder: (folder: String?) -> Unit,
    onPickVideos: () -> Unit,
    onConsent: (AuthLaunch) -> Unit,
    onLanguage: (() -> Unit)?,
) {
    val context = LocalContext.current
    val app = context.app
    val share by model.share.collectAsStateWithLifecycle()
    val sources by model.sources.collectAsStateWithLifecycle()
    val browser by model.browser.collectAsStateWithLifecycle()
    val connecting by model.connecting.collectAsStateWithLifecycle()
    var settings by rememberSaveable { mutableStateOf(false) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var explaining by rememberSaveable { mutableStateOf<String?>(null) }
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(Unit) { model.consents.collect(onConsent) }

    fun open(provider: CloudProvider) {
        if (provider.accountId == null) explaining = provider.id else model.connect(provider)
    }

    /** Opens the way in to one kind of place, to add one or to repair [broken]. */
    fun choose(cloud: String?, folder: Boolean, broken: SourceRef? = null) {
        adding = false
        model.choosing(broken)
        val provider = app.providers.clouds.firstOrNull { it.id == cloud }
        if (provider != null) open(provider) else if (folder) onPickFolder(broken?.folder) else onPickVideos()
    }

    val adds = AddActions(
        cloud = { choose(it, folder = true) },
        phoneFolder = { choose(null, folder = true) },
        phoneVideos = { choose(null, folder = false) },
    )
    val clouds = app.providers.clouds.map { optionOf(it, connecting == it) }
    Messages(model, snackbar, ::open)

    val place = when {
        browser != null -> Place.CHOOSER
        settings -> Place.SETTINGS
        else -> Place.HOME
    }
    // Keeps the last folder on screen while the chooser slides away.
    var lastBrowser by remember { mutableStateOf(browser) }
    if (browser != null) lastBrowser = browser
    Surface {
        AnimatedContent(
            place,
            transitionSpec = {
                val side = if (targetState == Place.HOME) -1 else 1
                (fadeIn(tween(240, 60)) + slideInHorizontally(tween(420, 0, Arrive)) { side * it / 8 }) togetherWith
                    (fadeOut(tween(120)) + slideOutHorizontally(tween(260)) { -side * it / 12 })
            },
            label = "place",
        ) { shown ->
            when (shown) {
                Place.HOME -> HomeScreen(
                    share, sources, clouds,
                    HomeActions(
                        share = onShare, stop = model::stopSharing, add = { adding = true }, remove = model::remove,
                        repair = { row ->
                            if (needsNewChoice(row.problem)) choose(row.ref.provider, row.ref.folder != null, row.ref) else model.retry(row.ref)
                        },
                        settings = { settings = true }, sources = adds,
                    ),
                    snackbar,
                )
                Place.SETTINGS -> BackScreen({ settings = false }) {
                    val idle by app.settings.idleMinutes.collectAsStateWithLifecycle()
                    val accounts = app.providers.clouds.map { provider ->
                        val connected by provider.connectedState.collectAsStateWithLifecycle()
                        AccountRow(provider.id, provider.name, provider.icon, connected?.let { provider.accountLabel(context) })
                    }
                    SettingsScreen(
                        app.settings.tvName, app.settings.defaultName, idle, accounts, version,
                        SettingsActions(
                            back = { settings = false }, name = app.settings::setTvName, idle = app.settings::setIdleMinutes,
                            disconnect = { id -> app.providers.clouds.firstOrNull { it.id == id }?.let(model::disconnect) },
                            language = onLanguage,
                        ),
                    )
                }
                Place.CHOOSER -> BackScreen(model::browseBack) {
                    lastBrowser?.let {
                        FolderChooser(
                            it.path, it.level, it.canChoose,
                            ChooserActions(model::openFolder, model::browseBack, model::chooseFolder, model::retryLevel, model::reconnectFromBrowser),
                        )
                    }
                }
            }
        }
    }

    if (adding) AddSheet(clouds, adds) { adding = false }
    explaining?.let { id ->
        app.providers.clouds.firstOrNull { it.id == id }?.let { provider ->
            ConnectSheet(
                stringResource(provider.name), stringResource(provider.explanation),
                onContinue = { explaining = null; model.connect(provider) }, onDismiss = { explaining = null },
            )
        }
    }
}

/** Shows one message at a time. A newer one replaces it, and a removal then becomes final. */
@Composable
private fun Messages(model: HomeModel, snackbar: SnackbarHostState, open: (CloudProvider) -> Unit) {
    // Read at the moment a message is shown, so it follows a change of language.
    val resources by rememberUpdatedState(LocalResources.current)
    LaunchedEffect(Unit) {
        model.messages.collectLatest { message ->
            when (message) {
                is Message.Note -> {
                    val name = message.provider?.let { resources.getString(it.name) }.orEmpty()
                    snackbar.showSnackbar(resources.getString(message.text, name), duration = SnackbarDuration.Long)
                }
                is Message.DownloadsFirst -> {
                    val provider = message.provider
                    if (provider == null) {
                        snackbar.showSnackbar(resources.getString(R.string.choose_on_phone), duration = SnackbarDuration.Long)
                    } else {
                        val text = resources.getString(R.string.use_cloud_instead, resources.getString(provider.name))
                        val result = snackbar.showSnackbar(text, resources.getString(R.string.connect), duration = SnackbarDuration.Long)
                        if (result == SnackbarResult.ActionPerformed) open(provider)
                    }
                }
                is Message.Removed -> {
                    var undone = false
                    try {
                        val title = message.ref.title.ifEmpty { resources.getString(R.string.single_videos) }
                        val result = snackbar.showSnackbar(
                            resources.getString(R.string.source_removed, title), resources.getString(R.string.undo), duration = SnackbarDuration.Long,
                        )
                        undone = result == SnackbarResult.ActionPerformed
                    } finally {
                        if (undone) model.undoRemove(message) else model.confirmRemove(message)
                    }
                }
            }
        }
    }
}
