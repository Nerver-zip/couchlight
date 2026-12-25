package dev.cloudtv.app

import android.graphics.Bitmap
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.test.platform.app.InstrumentationRegistry
import dev.cloudtv.app.ui.AppTheme
import dev.cloudtv.app.ui.CloudOption
import dev.cloudtv.app.ui.HomeActions
import dev.cloudtv.app.ui.HomeScreen
import dev.cloudtv.core.Playback
import dev.cloudtv.core.Viewer
import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * Draws the pictures in the README from made-up places, so nothing personal can get into them. Only the
 * app's own window is captured, without the status bar. Skipped unless scripts/screenshots.py asks for it.
 */
class ReadmeScreenshots {
    @get:Rule
    val compose = createComposeRule()

    private val places = listOf(
        SourceRow(SourceRef.folder("phone", "content://example/tree/1", "Movies"), R.string.provider_phone, R.drawable.ic_phone, Contents(12, 3), null),
        SourceRow(SourceRef.folder("phone", "content://example/tree/2", "Film nights"), R.string.provider_google_drive, R.drawable.ic_cloud, Contents(48, 0), null),
    )
    private val clouds = listOf(CloudOption("google-drive", R.string.provider_google_drive, R.drawable.ic_cloud))

    private val screens = linkedMapOf<String, @Composable () -> Unit>(
        "choose" to { Home(ShareState.Off(), emptyList()) },
        "share" to { Home(ShareState.On("Couchlight", metered = false), places) },
        "watch" to { Home(ShareState.On("Couchlight", metered = false, viewer = Viewer.LG_TV, playback = Playback("Sintel", paused = false)), places) },
    )

    @Composable
    private fun Home(share: ShareState, sources: List<SourceRow>) = HomeScreen(share, sources, clouds, HomeActions(), SnackbarHostState())

    @Test
    fun drawEveryScreenInBothThemes() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("screenshots") != null)
        val folder = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "screenshots").apply { mkdirs() }
        var shown by mutableStateOf(screens.keys.first() to true)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            key(shown) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1f)) {
                    AppTheme(shown.second) { screens.getValue(shown.first)() }
                }
            }
        }
        for (name in screens.keys) for (dark in listOf(true, false)) {
            shown = name to dark
            compose.mainClock.advanceTimeBy(4_000)
            File(folder, "$name-${if (dark) "dark" else "light"}.png").outputStream().use {
                compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
    }
}
