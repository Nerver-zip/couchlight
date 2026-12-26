package dev.cloudtv.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import dev.cloudtv.core.AccessLostException
import dev.cloudtv.core.Library
import dev.cloudtv.core.MediaServer
import dev.cloudtv.core.NotSeekableException
import dev.cloudtv.core.RateLimitedException
import dev.cloudtv.core.SharedRoot
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Keeps the server alive while the user wants it. Starts only from a visible action and ends on
 * Stop, on a network change, when no source is left, and after a while without playback.
 */
class ShareService : Service() {
    private class StartFailure(val problem: Problem) : Exception()
    private class Opened(val ref: SourceRef, val root: SharedRoot)

    /** Everything that changes the server runs here, one step at a time. */
    private val control = Executors.newSingleThreadExecutor()
    private val watchdog = Executors.newSingleThreadScheduledExecutor()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ending = AtomicBoolean()
    private lateinit var wifi: WifiLan
    private lateinit var notifications: ShareNotification

    // Used on the control thread only.
    private val opened = LinkedHashMap<String, Opened>()
    private val unavailable = LinkedHashMap<String, Problem>()
    private var multicast: WifiManager.MulticastLock? = null

    @Volatile private var server: MediaServer? = null
    @Volatile private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wifi = WifiLan(this)
        notifications = ShareNotification(this)
        scope.launch { app.sources.sources.drop(1).collect { onControl(::followSources) } }
        watchdog.scheduleWithFixedDelay(::tick, 1, 1, TimeUnit.SECONDS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_START) {
            notifications.show()
            if (server == null && ShareStatus.state.value !is ShareState.Starting) {
                ShareStatus.set(ShareState.Starting)
                onControl(::startSharing)
            }
        } else if (intent?.action == ACTION_RETRY) {
            // May arrive just after sharing ended. Then nothing must stay behind.
            if (ShareStatus.state.value is ShareState.Off) stopSelf(startId) else onControl(::followSources)
        } else {
            end(null)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        onControl {
            release()
            if (ShareStatus.state.value !is ShareState.Off) ShareStatus.set(ShareState.Off())
        }
        control.shutdown()
        watchdog.shutdownNow()
        super.onDestroy()
    }

    private fun startSharing() {
        try {
            val refs = app.sources.sources.value
            if (refs.isEmpty()) throw StartFailure(Problem.NOTHING_SELECTED)
            val (network, lan) = wifi.current() ?: throw StartFailure(Problem.NO_WIFI)
            refs.forEach(::open)
            if (opened.isEmpty()) throw StartFailure(unavailable.values.first())
            val settings = app.settings
            val name = settings.tvName
            val created = MediaServer(
                lan, settings.deviceUuid, name, packageManager.getPackageInfo(packageName, 0).versionName ?: "0",
                Library(roots(), getString(R.string.app_name), settings.objectIdSecret),
                onTrace = { Diagnostics.onTrace(this, it) },
                onAccessLost = { id -> onControl { drop(id, Problem.ACCESS_LOST) } },
            )
            server = created
            if (ending.get()) return
            acquireMulticast()
            created.start()
            wifi.watch(network, lan) { end(Problem.NETWORK_CHANGED) }
            if (ending.get()) return
            ShareStatus.set(ShareState.On(name, wifi.isMetered(network), unavailable = unavailable.toMap()))
            notifications.update()
        } catch (e: StartFailure) {
            end(e.problem)
        } catch (_: IOException) {
            end(Problem.SERVER_FAILED)
        } catch (_: RuntimeException) {
            // Never leave a half-started server or a crash behind a tap on Start.
            end(Problem.SERVER_FAILED)
        }
    }

    private fun roots(): List<SharedRoot> = opened.values.map { it.root }

    /** Opens one source and checks that it can be listed. A failure is noted and the others go on. */
    private fun open(ref: SourceRef) {
        unavailable -= ref.id
        try {
            val provider = app.providers[ref.provider] ?: throw AccessLostException("unknown provider")
            val root = provider.open(ref)
            if (root.only == null) root.source.list(null)
            opened[ref.id] = Opened(ref, root)
        } catch (e: IOException) {
            opened -= ref.id
            unavailable[ref.id] = when (e) {
                is AccessLostException -> Problem.ACCESS_LOST
                is RateLimitedException -> Problem.RATE_LIMITED
                is DownloadsFirstException -> Problem.DOWNLOADS_FIRST
                is NotSeekableException -> Problem.NOT_SEEKABLE
                else -> Problem.SOURCE_FAILED
            }
        }
    }

    /** Follows what the user adds or removes while a movie may be playing from another source. */
    private fun followSources() {
        val running = server ?: return
        val refs = app.sources.sources.value
        val removed = (opened.keys + unavailable.keys) - refs.mapTo(HashSet()) { it.id }
        opened -= removed
        unavailable -= removed
        refs.filter { opened[it.id]?.ref != it }.forEach(::open)
        // The order on the TV is the order on the phone.
        val ordered = refs.mapNotNull { opened[it.id] }
        opened.clear()
        ordered.associateByTo(opened) { it.ref.id }
        publish(running, removed + unavailable.keys, null)
    }

    private fun drop(id: String, problem: Problem) {
        val running = server ?: return
        if (opened.remove(id) == null) return
        unavailable[id] = problem
        publish(running, setOf(id), problem)
    }

    private fun publish(running: MediaServer, removed: Set<String>, problem: Problem?) {
        if (opened.isEmpty()) return end(problem ?: unavailable.values.firstOrNull())
        running.publish(roots(), removed)
        val missing = unavailable.toMap()
        ShareStatus.whileOn { it.copy(unavailable = missing) }
    }

    private fun tick() {
        val running = server ?: return
        if (ending.get()) return
        val limit = app.settings.idleMinutes.value
        if (limit > 0 && running.idleMillis > TimeUnit.MINUTES.toMillis(limit.toLong())) return end(Problem.IDLE)
        val viewer = running.viewer
        val playback = running.playback
        ShareStatus.whileOn { it.copy(viewer = viewer, playback = playback) }
        notifications.update()
        onControl(::checkAccess)
    }

    /**
     * Android does not announce a revoked permission, and a stream that is already open keeps
     * working. Withdrawing access must stop it anyway.
     */
    private fun checkAccess() {
        opened.values.map { it.ref }
            .filter { app.providers[it.provider]?.hasAccess(it) != true }
            .forEach { drop(it.id, Problem.ACCESS_LOST) }
    }

    /** Safe to call from any thread and more than once. Only the first reason is shown. */
    private fun end(problem: Problem?) {
        if (!ending.compareAndSet(false, true)) return
        onControl {
            // Once the state is Off a new start may arrive. It has a newer id, which keeps the service alive.
            val endedStartId = lastStartId
            release()
            notifications.hide()
            ending.set(false)
            ShareStatus.set(ShareState.Off(problem))
            stopSelf(endedStartId)
        }
    }

    private fun release() {
        wifi.unwatch()
        server?.stop()
        server = null
        opened.clear()
        unavailable.clear()
        multicast?.takeIf { it.isHeld }?.release()
        multicast = null
    }

    private fun onControl(step: () -> Unit) {
        try {
            control.execute(step)
        } catch (_: RejectedExecutionException) {
            // The service is already gone.
        }
    }

    /** Without this lock Wi-Fi drops the multicast searches that renderers send. */
    private fun acquireMulticast() {
        multicast = getSystemService(WifiManager::class.java).createMulticastLock("cloudtv:ssdp").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    companion object {
        internal const val ACTION_START = "dev.cloudtv.START"
        internal const val ACTION_STOP = "dev.cloudtv.STOP"
        private const val ACTION_RETRY = "dev.cloudtv.RETRY"

        internal fun intent(context: Context, action: String) = Intent(context, ShareService::class.java).setAction(action)

        fun start(context: Context) {
            context.startForegroundService(intent(context, ACTION_START))
        }

        /** Tries the places again that could not be opened. */
        fun retry(context: Context) {
            if (ShareStatus.state.value is ShareState.On) context.startService(intent(context, ACTION_RETRY))
        }

        fun stop(context: Context) {
            // A stopped service has nothing to stop, and starting it would only flash a notification.
            if (ShareStatus.state.value !is ShareState.Off) context.startService(intent(context, ACTION_STOP))
        }
    }
}

/** The one notification: what the TV is doing, and a way to stop. */
private class ShareNotification(private val service: Service) {
    private val manager = service.getSystemService(NotificationManager::class.java)
    private var shown: Pair<String, String>? = null

    init {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, service.getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW),
        )
    }

    @Synchronized
    fun show() {
        val text = describe(ShareStatus.state.value)
        shown = text
        val notification = build(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            service.startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            service.startForeground(ID, notification)
        }
    }

    /** Posts again only when the words changed. A late call after [hide] does nothing. */
    @Synchronized
    fun update() {
        val before = shown ?: return
        val text = describe(ShareStatus.state.value)
        if (text == before) return
        shown = text
        manager.notify(ID, build(text))
    }

    @Synchronized
    fun hide() {
        shown = null
        service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
    }

    private fun describe(state: ShareState): Pair<String, String> {
        val on = state as? ShareState.On ?: return service.getString(R.string.starting_title) to service.getString(R.string.starting_body)
        val playback = on.playback
        return when {
            playback == null -> service.getString(R.string.notification_ready) to service.getString(R.string.notification_ready_text, on.name)
            playback.paused -> service.getString(R.string.paused_on_tv) to titleOf(playback.title)
            else -> service.getString(R.string.playing_on_tv) to titleOf(playback.title)
        }
    }

    private fun build(text: Pair<String, String>): Notification {
        val open = PendingIntent.getActivity(
            service, 0, Intent(service, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            service, 1, ShareService.intent(service, ShareService.ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(service, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_share)
            .setContentTitle(text.first)
            .setContentText(text.second)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, service.getString(R.string.stop_sharing), stop).build())
        // Android 12 may hold the notification back for ten seconds, which looks like nothing happened.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private companion object {
        const val CHANNEL = "sharing"
        const val ID = 1
    }
}

/** A file name as people read it: without the extension, and with spaces instead of separators. */
fun titleOf(fileName: String): String {
    val base = fileName.substringBeforeLast('.', fileName).ifBlank { fileName }
    return if (' ' in base) base else base.replace('.', ' ').replace('_', ' ').trim().ifEmpty { fileName }
}
