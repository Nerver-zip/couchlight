package dev.cloudtv.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.activity.viewModels
import androidx.browser.customtabs.CustomTabsIntent
import dev.cloudtv.app.ui.AppRoot
import dev.cloudtv.app.ui.AppTheme

/** Hosts the screens and talks to Android's pickers and permission dialogs. */
class MainActivity : ComponentActivity() {
    private val model: HomeModel by viewModels()
    private var launchedBrowserAuth = false

    private val folderPicker = registerForActivityResult(StartActivityForResult()) { result ->
        result.picked { data -> data.data?.let { model.addPhoneFolder(it, data.flags) } }
    }
    private val videoPicker = registerForActivityResult(StartActivityForResult()) { result ->
        result.picked { data -> data.uris().takeIf { it.isNotEmpty() }?.let { model.addPhoneVideos(it, data.flags) } }
    }
    private val consent = registerForActivityResult(StartIntentSenderForResult()) { result ->
        if (result.resultCode == RESULT_OK) model.consentGiven() else model.consentRefused()
    }

    /** Sharing works without it, but then nothing outside the app says so. A refusal is respected. */
    private val notifications = registerForActivityResult(RequestPermission()) { model.startSharing() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launchedBrowserAuth = savedInstanceState?.getBoolean(KEY_BROWSER_AUTH) == true
        enableEdgeToEdge()
        setContent {
            AppTheme {
                AppRoot(
                    model = model,
                    version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty(),
                    onShare = ::share,
                    onPickFolder = ::pickFolder,
                    onPickVideos = ::pickVideos,
                    onConsent = ::launchAuth,
                    onLanguage = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) ::openLanguage else null,
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(KEY_BROWSER_AUTH, launchedBrowserAuth)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        model.refresh()
    }

    override fun onResume() {
        super.onResume()
        if (launchedBrowserAuth) {
            launchedBrowserAuth = false
            model.onBrowserReturned()
        }
    }

    private fun launchAuth(launch: AuthLaunch) {
        when (launch) {
            is AuthLaunch.ConsentIntent -> consent.launch(IntentSenderRequest.Builder(launch.pendingIntent).build())
            is AuthLaunch.BrowserUrl -> openBrowserAuth(Uri.parse(launch.url))
        }
    }

    private fun openBrowserAuth(uri: Uri) {
        launchedBrowserAuth = true
        try {
            CustomTabsIntent.Builder().build().launchUrl(this, uri)
        } catch (_: ActivityNotFoundException) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
            } catch (_: ActivityNotFoundException) {
                launchedBrowserAuth = false
                model.noBrowser()
            }
        }
    }

    private fun share() {
        val ask = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !askedForNotifications &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (ask) {
            askedForNotifications = true
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            model.startSharing()
        }
    }

    private fun pickFolder(start: String?) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        if (start != null) {
            val tree = Uri.parse(start)
            val folder = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, folder)
        }
        pick(folderPicker, intent)
    }

    private fun pickVideos() = pick(
        videoPicker,
        Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("video/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true),
    )

    private fun pick(launcher: ActivityResultLauncher<Intent>, intent: Intent) {
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        try {
            launcher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            model.noPicker()
        }
    }

    private fun openLanguage() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        startActivity(Intent(Settings.ACTION_APP_LOCALE_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    private fun ActivityResult.picked(use: (Intent) -> Unit) {
        if (resultCode == RESULT_OK) data?.let(use)
    }

    private fun Intent.uris(): List<Uri> {
        val clip = clipData ?: return listOfNotNull(data)
        return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
    }

    private companion object {
        const val KEY_BROWSER_AUTH = "browser_auth"

        /** Asked at most once per process. */
        var askedForNotifications = false
    }
}
