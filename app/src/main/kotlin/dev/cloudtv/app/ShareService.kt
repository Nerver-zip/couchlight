package dev.cloudtv.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.CancellationSignal
import android.os.IBinder
import dev.cloudtv.core.AccessLostException
import dev.cloudtv.core.Library
import dev.cloudtv.core.MediaServer
import dev.cloudtv.core.MediaSource
import dev.cloudtv.core.NotSeekableException
import dev.cloudtv.core.Publication
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shares the current selection until the user stops it, access ends or the network changes.
 * Runs only after a tap on Start and is never restarted by the system.
 */
class ShareService : Service() {
    /** Runs start and stop in order, away from the main thread. */
    private val control = Executors.newSingleThreadExecutor()
    private val probes = Executors.newCachedThreadPool()
    private val watchdog = Executors.newSingleThreadScheduledExecutor()
    private var grantCheck: ScheduledFuture<*>? = null
    private lateinit var wifi: WifiLan
    private var multicast: WifiManager.MulticastLock? = null
    private var server: MediaServer? = null
    private val ending = AtomicBoolean(false)
    @Volatile private var lastStartId = 0

    private class StartFailure(val reason: StopReason) : Exception()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wifi = WifiLan(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_START) {
            goForeground()
            if (server == null && ShareStatus.state !is ShareState.Starting) {
                ShareStatus.update(ShareState.Starting)
                control.execute(::startSharing)
            }
        } else {
            end(StopReason.NONE)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        control.execute {
            release()
            if (ShareStatus.state !is ShareState.Off) ShareStatus.update(ShareState.Off(StopReason.NONE))
        }
        control.shutdown()
        probes.shutdownNow()
        watchdog.shutdownNow()
        super.onDestroy()
    }

    private fun startSharing() {
        try {
            val access = AccessStore(this)
            val selection = access.selection ?: throw StartFailure(StopReason.NOTHING_SELECTED)
            val (network, lan) = wifi.current() ?: throw StartFailure(StopReason.NO_WIFI)
            val publication = publicationOf(access, selection)
            val name = "${getString(R.string.app_name)} (${Build.MODEL})"
            val library = Library(publication, getString(R.string.app_name), access.objectIdSecret)
            val created = MediaServer(
                lan, access.deviceUuid, name, packageManager.getPackageInfo(packageName, 0).versionName ?: "0", library,
                onTrace = { Diagnostics.onTrace(this, it) },
                onAccessLost = { end(StopReason.ACCESS_LOST) },
            )
            server = created
            if (ending.get()) return
            acquireMulticast()
            created.start()
            watchGrants(access, selection)
            wifi.watch(network, lan) { end(StopReason.NETWORK_CHANGED) }
            if (!ending.get()) ShareStatus.update(ShareState.On(name, wifi.isMetered(network)))
        } catch (e: StartFailure) {
            end(e.reason)
        } catch (_: AccessLostException) {
            end(StopReason.ACCESS_LOST)
        } catch (_: NotSeekableException) {
            end(StopReason.NOT_SEEKABLE)
        } catch (_: IOException) {
            end(if (server == null) StopReason.SOURCE_FAILED else StopReason.SERVER_FAILED)
        } catch (_: RuntimeException) {
            // Never leave a half-started server or a crash behind a tap on Start.
            end(StopReason.SERVER_FAILED)
        }
    }

    /** Checks that the selection can really be served before anything becomes visible. */
    private fun publicationOf(access: AccessStore, selection: Selection): Publication = when (selection) {
        is Selection.Videos -> {
            requireReadable(access, selection.uris)
            val source = SafSource.documents(contentResolver, selection.uris, selection.uris.all(access::isPersisted))
            val entries = selection.uris.map(source::describe)
            entries.forEach { verifySeekable(source, it.id) }
            Publication.Videos(source, SOURCE_VIDEOS, entries)
        }
        is Selection.FolderVideo -> {
            val source = sourceOf(access, selection.folder)
            verifySeekable(source, selection.documentId)
            Publication.Videos(source, SOURCE_FOLDER, listOf(source.entry(selection.documentId)))
        }
        is Selection.WholeFolder -> {
            val source = sourceOf(access, selection.folder)
            source.list(null)
            Publication.Folder(source, SOURCE_FOLDER)
        }
    }

    private fun sourceOf(access: AccessStore, folder: FolderRef): MediaSource = when (folder) {
        is FolderRef.Saf -> {
            requireReadable(access, listOf(folder.tree))
            SafSource.folder(contentResolver, folder.tree, access.isPersisted(folder.tree))
        }
        is FolderRef.Drive -> DriveAuth(this).source(folder.id)
    }

    /**
     * Android does not announce a revoked grant, and a stream that is already open keeps working.
     * Withdrawing access must stop it anyway.
     */
    private fun watchGrants(access: AccessStore, selection: Selection) {
        val uris = urisOf(selection)
        if (uris.isEmpty()) return
        grantCheck = watchdog.scheduleWithFixedDelay({
            if (uris.any { access.accessTo(it) == AccessKind.LOST }) end(StopReason.ACCESS_LOST)
        }, GRANT_CHECK_SECONDS, GRANT_CHECK_SECONDS, TimeUnit.SECONDS)
    }

    private fun urisOf(selection: Selection): List<Uri> = when (selection) {
        is Selection.Videos -> selection.uris
        is Selection.FolderVideo -> listOfNotNull((selection.folder as? FolderRef.Saf)?.tree)
        is Selection.WholeFolder -> listOfNotNull((selection.folder as? FolderRef.Saf)?.tree)
    }

    private fun requireReadable(access: AccessStore, uris: List<Uri>) {
        if (uris.any { access.accessTo(it) == AccessKind.LOST }) throw StartFailure(StopReason.ACCESS_LOST)
        if (uris.any(SafSource::downloadsBeforeOpening)) throw StartFailure(StopReason.DOWNLOADS_FIRST)
    }

    /** Reads the last byte, within a time limit, so that pipes and staging providers are caught. */
    private fun verifySeekable(source: MediaSource, id: String) {
        val signal = CancellationSignal()
        val check = probes.submit(
            Callable {
                val opened = if (source is SafSource) source.open(id, signal) else source.open(id)
                opened.use { reader ->
                    if (reader.length > 0 && reader.readAt(reader.length - 1, ByteArray(1), 0, 1) != 1) {
                        throw NotSeekableException("last byte is not readable")
                    }
                }
            },
        )
        try {
            check.get(OPEN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            signal.cancel()
            throw StartFailure(if (source is SafSource) StopReason.DOWNLOADS_FIRST else StopReason.SOURCE_FAILED)
        } catch (e: ExecutionException) {
            throw e.cause as? IOException ?: IOException("source failed", e.cause)
        }
    }

    /** Safe to call from any thread and more than once. Only the first reason is shown. */
    private fun end(reason: StopReason) {
        if (!ending.compareAndSet(false, true)) return
        control.execute {
            // Once the state is Off a new start may arrive. It has a newer id, which keeps the service alive.
            val endedStartId = lastStartId
            release()
            stopForeground(STOP_FOREGROUND_REMOVE)
            ending.set(false)
            ShareStatus.update(ShareState.Off(reason))
            stopSelf(endedStartId)
        }
    }

    private fun release() {
        grantCheck?.cancel(false)
        grantCheck = null
        wifi.unwatch()
        server?.stop()
        server = null
        multicast?.takeIf { it.isHeld }?.release()
        multicast = null
    }

    /** Without this lock Wi-Fi drops the multicast searches that renderers send. */
    private fun acquireMulticast() {
        multicast = getSystemService(WifiManager::class.java).createMulticastLock("cloudtv:ssdp").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun goForeground() {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, intent(this, ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_share)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION, notification)
        }
    }

    companion object {
        private const val ACTION_START = "dev.cloudtv.START"
        private const val ACTION_STOP = "dev.cloudtv.STOP"
        private const val CHANNEL = "sharing"
        private const val NOTIFICATION = 1
        private const val OPEN_TIMEOUT_SECONDS = 10L
        private const val GRANT_CHECK_SECONDS = 2L
        private const val SOURCE_VIDEOS = "videos"
        private const val SOURCE_FOLDER = "folder"

        private fun intent(context: Context, action: String) = Intent(context, ShareService::class.java).setAction(action)

        fun start(context: Context) {
            context.startForegroundService(intent(context, ACTION_START))
        }

        fun stop(context: Context) {
            // A stopped service has nothing to stop, and starting it would only flash a notification.
            if (ShareStatus.state !is ShareState.Off) context.startService(intent(context, ACTION_STOP))
        }
    }
}
