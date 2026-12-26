package dev.cloudtv.app

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.cloudtv.app.ui.AccountRow
import dev.cloudtv.app.ui.AppTheme
import dev.cloudtv.app.ui.ChooserActions
import dev.cloudtv.app.ui.CloudOption
import dev.cloudtv.app.ui.ConnectSheet
import dev.cloudtv.app.ui.FolderChooser
import dev.cloudtv.app.ui.HomeActions
import dev.cloudtv.app.ui.HomeScreen
import dev.cloudtv.app.ui.SettingsActions
import dev.cloudtv.app.ui.SettingsScreen
import dev.cloudtv.core.MediaEntry
import dev.cloudtv.core.Playback
import dev.cloudtv.core.Viewer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Shows each state on its own, without a service, a network or an account. */
class ScreensTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)

    private val folder = SourceRow(
        SourceRef.folder("phone", "content://example/tree/1", "Holiday films"),
        R.string.provider_phone, R.drawable.ic_phone, Contents(3, 1), null,
    )
    private val clouds = listOf(CloudOption("google-drive", R.string.provider_google_drive, R.drawable.ic_cloud))

    @Composable
    private fun Home(share: ShareState, sources: List<SourceRow> = listOf(folder), actions: HomeActions = HomeActions()) =
        AppTheme { HomeScreen(share, sources, clouds, actions, SnackbarHostState()) }

    @Test
    fun anEmptyAppAsksForAPlaceAndOffersNoShareButton() {
        compose.setContent { Home(ShareState.Off(), emptyList()) }
        compose.onNodeWithTag("headline").assertTextEquals(text(R.string.headline_empty))
        compose.onNodeWithText(text(R.string.provider_google_drive)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.add_phone_folder)).assertExists()
        compose.onAllNodesWithTag("share").assertCountEquals(0)
    }

    @Test
    fun theButtonStartsAndThenStops() {
        val taps = mutableListOf<String>()
        var share by mutableStateOf<ShareState>(ShareState.Off())
        val actions = HomeActions(share = { taps += "share" }, stop = { taps += "stop" })
        compose.setContent { Home(share, actions = actions) }
        compose.onNodeWithTag("share").performClick()
        share = ShareState.On("Living room", metered = false)
        compose.onNodeWithTag("share").performClick()
        assertEquals(listOf("share", "stop"), taps)
    }

    @Test
    fun theHeadlineFollowsTheTv() {
        val on = ShareState.On("Living room", metered = false)
        var share by mutableStateOf<ShareState>(on)
        compose.setContent { Home(share) }
        compose.onNodeWithTag("headline").assertTextEquals(text(R.string.headline_waiting))
        compose.onNode(hasText("Living room", substring = true)).assertExists()
        share = on.copy(viewer = Viewer.LG_TV)
        compose.onNodeWithTag("headline").assertTextEquals(text(R.string.headline_connected))
        share = on.copy(viewer = Viewer.LG_TV, playback = Playback("The.Long.Film.mkv", paused = false))
        compose.onNodeWithTag("headline").assertTextEquals("The Long Film")
        compose.onNodeWithText(text(R.string.playing_on_tv)).assertExists()
        share = on.copy(viewer = Viewer.LG_TV, playback = Playback("The.Long.Film.mkv", paused = true))
        compose.onNodeWithText(text(R.string.paused_on_tv)).assertExists()
    }

    @Test
    fun everyProblemSaysWhatToDo() {
        var share by mutableStateOf<ShareState>(ShareState.Off())
        compose.setContent { Home(share) }
        for (problem in Problem.entries) {
            share = ShareState.Off(problem)
            compose.onNodeWithTag("headline").assertTextEquals(text(problem.title))
            compose.onNodeWithText(text(problem.message)).assertExists()
        }
    }

    @Test
    fun aPlaceCanBeRemovedAndATroubledOneRepaired() {
        val taps = mutableListOf<String>()
        val actions = HomeActions(remove = { taps += "remove $it" }, repair = { taps += "repair ${it.ref.id}" })
        var row by mutableStateOf(folder)
        compose.setContent { Home(ShareState.Off(), listOf(row), actions) }
        compose.onNodeWithContentDescription(text(R.string.remove_source, "Holiday films")).performClick()
        row = folder.copy(problem = Problem.ACCESS_LOST)
        compose.onNodeWithText(text(R.string.row_access_lost)).performClick()
        assertEquals(listOf("remove ${folder.ref.id}", "repair ${folder.ref.id}"), taps)
    }

    @Test
    fun nothingIsReadyWhenEveryPlaceHasAProblem() {
        val broken = folder.copy(problem = Problem.ACCESS_LOST)
        var rows by mutableStateOf(listOf(broken))
        compose.setContent { Home(ShareState.Off(), rows) }
        compose.onNodeWithTag("headline").assertTextEquals(text(R.string.problem_access_lost_title))
        rows = listOf(broken, folder.copy(ref = folder.ref.copy(id = "other")))
        compose.onNodeWithTag("headline").assertTextEquals(text(R.string.headline_ready))
    }

    @Test
    fun theButtonStaysReachableWithVeryLargeText() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                Home(ShareState.On("Living room", metered = true, viewer = Viewer.LG_TV))
            }
        }
        compose.onNodeWithTag("share").assertIsDisplayed()
        compose.onNodeWithTag("headline").assertIsDisplayed()
    }

    /** What TalkBack can say, and what a finger can hit, for everything on screen that reacts to a tap. */
    private fun assertEveryTargetIsNamedAndLargeEnough(screen: String) {
        val targets = compose.onAllNodes(hasClickAction()).fetchSemanticsNodes()
        assertTrue("$screen has nothing to tap", targets.isNotEmpty())
        for (node in targets) {
            val name = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                listOfNotNull(node.config.getOrNull(SemanticsProperties.EditableText)?.text)
            assertTrue("$screen: a target has no name", name.any(String::isNotBlank))
            val size = with(compose.density) { DpSize(node.touchBoundsInRoot.width.toDp(), node.touchBoundsInRoot.height.toDp()) }
            assertTrue("$screen: $name is only $size", size.width >= 47.5.dp && size.height >= 47.5.dp)
        }
    }

    @Test
    fun everyTargetHasANameAndFitsAFinger() {
        val screens = linkedMapOf<String, @Composable () -> Unit>(
            "first run" to { Home(ShareState.Off(), emptyList()) },
            "sharing" to { Home(ShareState.On("Living room", metered = true)) },
            "trouble" to { Home(ShareState.Off(), listOf(folder.copy(problem = Problem.ACCESS_LOST))) },
            "settings" to {
                val account = AccountRow("google-drive", R.string.provider_google_drive, R.drawable.ic_cloud, "someone")
                AppTheme { SettingsScreen("Living room", "Phone", 60, listOf(account), "1", SettingsActions(language = {})) }
            },
            "folder chooser" to {
                val level = Browser.Level.Loaded(listOf(MediaEntry("1", "Films", "", isContainer = true)), videos = 0)
                AppTheme { FolderChooser(emptyList(), level, canChoose = true, ChooserActions()) }
            },
            "folder failed" to { AppTheme { FolderChooser(emptyList(), Browser.Level.Failed(BrowseError.OFFLINE), canChoose = false, ChooserActions()) } },
            "folder access lost" to { AppTheme { FolderChooser(emptyList(), Browser.Level.Failed(BrowseError.ACCESS_LOST), canChoose = false, ChooserActions()) } },
            "folder rate limited" to { AppTheme { FolderChooser(emptyList(), Browser.Level.Failed(BrowseError.RATE_LIMITED), canChoose = false, ChooserActions()) } },
        )
        var shown by mutableStateOf(screens.keys.first())
        compose.setContent { key(shown) { screens.getValue(shown)() } }
        for (screen in screens.keys) {
            shown = screen
            compose.waitForIdle()
            assertEveryTargetIsNamedAndLargeEnough(screen)
        }
    }

    /** A screen reader reads a node at a time. In two nodes, the button of the row comes between the name and its details. */
    @Test
    fun aRowIsReadInOnePiece() {
        val account = AccountRow("google-drive", R.string.provider_google_drive, R.drawable.ic_cloud, "someone")
        var settings by mutableStateOf(false)
        compose.setContent {
            if (settings) AppTheme { SettingsScreen("Living room", "Phone", 60, listOf(account), "1", SettingsActions()) }
            else Home(ShareState.Off())
        }
        compose.onNodeWithText("Holiday films").assertTextContains(text(R.string.provider_phone), substring = true)
        settings = true
        compose.onNodeWithText(text(R.string.provider_google_drive)).assertTextContains("someone")
    }

    @Test
    fun aWholeDriveCannotBeChosen() {
        var path by mutableStateOf(listOf(Browser.Crumb("root", "My Drive")))
        val level = Browser.Level.Loaded(listOf(MediaEntry("1", "Films", "", isContainer = true)), videos = 2)
        val opened = mutableListOf<String>()
        compose.setContent {
            AppTheme {
                FolderChooser(path, level, Browser(GoogleDriveProvider(context.app.settings, context), path, level).canChoose, ChooserActions(open = { opened += it.id }))
            }
        }
        compose.onNodeWithText(text(R.string.use_this_folder)).assertIsNotEnabled()
        compose.onNodeWithText("Films").performClick()
        assertEquals(listOf("1"), opened)
        path = path + Browser.Crumb("1", "Films")
        compose.onNodeWithText(text(R.string.use_this_folder)).assertIsEnabled()
    }

    @Test
    fun dropboxOptionAndConsentSheetRenderWithoutDrive() {
        val dropboxOnly = listOf(CloudOption("dropbox", R.string.provider_dropbox, R.drawable.ic_dropbox))
        compose.setContent { AppTheme { HomeScreen(ShareState.Off(), emptyList(), dropboxOnly, HomeActions(), SnackbarHostState()) } }
        compose.onNodeWithText(text(R.string.provider_dropbox)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.provider_google_drive)).assertDoesNotExist()
    }

    @Test
    fun dropboxConnectSheetExplainsScopeAndDisconnectsInSettings() {
        var settings by mutableStateOf(false)
        compose.setContent {
            AppTheme {
                if (settings) {
                    val account = AccountRow("dropbox", R.string.provider_dropbox, R.drawable.ic_dropbox, text(R.string.connected))
                    SettingsScreen("Living room", "Phone", 60, listOf(account), "1", SettingsActions())
                } else {
                    ConnectSheet(text(R.string.provider_dropbox), text(R.string.dropbox_explanation), onContinue = {}, onDismiss = {})
                }
            }
        }
        compose.onNodeWithText(text(R.string.dropbox_explanation)).assertIsDisplayed()
        settings = true
        compose.onNodeWithText(text(R.string.provider_dropbox)).assertTextContains(text(R.string.connected))
        compose.onNodeWithText(text(R.string.disconnect)).assertIsDisplayed()
    }

    @Test
    fun settingsShowAndChangeTheIdleLimit() {
        var idle by mutableStateOf(60)
        compose.setContent { AppTheme { SettingsScreen("Living room", "Phone", idle, emptyList(), "1", SettingsActions(idle = { idle = it })) } }
        compose.onNodeWithText(text(R.string.idle_60)).assertIsSelected()
        compose.onNodeWithText(text(R.string.idle_never)).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.idle_never)).assertIsSelected()
        assertEquals(0, idle)
    }
}
