package dev.cloudtv.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Receives Dropbox OAuth redirects, forwards the URI to [DropboxProvider] without logging it, and
 * returns to [MainActivity]. Merged only when `DROPBOX_APP_KEY` is configured.
 */
class DropboxAuthCallbackActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
        finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
        finish()
    }

    private fun handle(incoming: Intent?) {
        val uri = incoming?.data
        if (uri != null && incoming.action == Intent.ACTION_VIEW) {
            app.providers.dropbox?.deliverCallback(uri)
        }
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
    }
}
