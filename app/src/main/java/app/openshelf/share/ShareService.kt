package app.openshelf.share

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.widget.Toast
import androidx.core.app.NotificationCompat
import app.openshelf.MainActivity
import app.openshelf.OpenShelfApp
import app.openshelf.R

class ShareService : Service() {
    private var alive: Boolean = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        alive = true
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL,
            getString(R.string.notification_channel),
            NotificationManager.IMPORTANCE_DEFAULT,
        )
        channel.setShowBadge(false)
        channel.description = getString(R.string.keepalive_running_banner)
        manager.createNotificationChannel(channel)
        registerNetworkCallback()
        ShareHub.setListener { state ->
            if (!alive) {
                return@setListener
            }
            if (state.phase == ServerPhase.STOPPED &&
                state.tunnelPhase !is TunnelPhase.Starting &&
                state.tunnelPhase !is TunnelPhase.Confirming
            ) {
                alive = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return@setListener
            }
            updateNotification(state)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            goForeground(getString(R.string.notification_stopping))
            ShareHub.stopAll()
            alive = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (action == ACTION_COPY_URL) {
            val state = ShareHub.state.value
            val url = state.publicUrl
                ?: state.lanHosts.firstOrNull()?.let { "http://$it:${state.port}/" }
            if (!url.isNullOrBlank()) {
                val cm = getSystemService(ClipboardManager::class.java)
                cm.setPrimaryClip(ClipData.newPlainText("Quick Temp Open Server", url))
                Toast.makeText(this, getString(R.string.copied), Toast.LENGTH_SHORT).show()
            }
            return START_STICKY
        }
        goForeground(getString(R.string.notification_starting))
        when (action) {
            ACTION_START_TUNNEL -> ShareHub.startTunnel()
            ACTION_RETRY_TUNNEL_NOW -> ShareHub.retryTunnelNow()
            ACTION_STOP_TUNNEL -> ShareHub.stopTunnel()
            else -> {
                ShareHub.ensureServer()
                if ((application as OpenShelfApp).prefs.tunnelWanted()) {
                    ShareHub.startTunnel()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        alive = false
        unregisterNetworkCallback()
        ShareHub.setListener(null)
        ShareHub.releaseForRestart()
        super.onDestroy()
    }

    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return
            var lastNetwork: Network? = null
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (lastNetwork != null && lastNetwork != network) {
                        ShareHub.onNetworkChanged()
                    } else {
                        ShareHub.refreshLan()
                    }
                    lastNetwork = network
                }

                override fun onLost(network: Network) {
                    ShareHub.refreshLan()
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    ShareHub.refreshLan()
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (_: Exception) {
            // Best-effort auto LAN refresh.
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
            // Ignore.
        }
    }

    private fun goForeground(text: String) {
        val notification = buildNotification(text, hasUrl = false)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(state: ShareUiState) {
        val hasUrl = !state.publicUrl.isNullOrBlank() ||
            (state.phase == ServerPhase.RUNNING && state.lanHosts.isNotEmpty())
        val text = when {
            state.tunnelPhase is TunnelPhase.Unreachable -> state.tunnelPhase.message
            state.tunnelPhase is TunnelPhase.Confirming -> {
                val url = state.publicUrl
                if (url.isNullOrBlank()) {
                    getString(R.string.tunnel_confirming)
                } else {
                    getString(R.string.tunnel_confirming) + "\n" + url
                }
            }
            state.publicUrl != null -> state.publicUrl
            state.phase == ServerPhase.RUNNING && state.lanHosts.isNotEmpty() ->
                "http://${state.lanHosts.first()}:${state.port}/"
            state.phase == ServerPhase.RUNNING -> getString(R.string.notification_running)
            else -> getString(R.string.notification_starting)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text, hasUrl = hasUrl))
    }

    private fun buildNotification(text: String, hasUrl: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            2,
            Intent(this, ShareService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_shelf)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("$text\n${getString(R.string.keepalive_running_banner)}"),
            )
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.notification_stop), stop)
        if (hasUrl) {
            val copy = PendingIntent.getService(
                this,
                3,
                Intent(this, ShareService::class.java).setAction(ACTION_COPY_URL),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(0, getString(R.string.copy_url), copy)
        }
        return builder.build()
    }

    companion object {
        const val ACTION_START = "app.openshelf.START"
        const val ACTION_STOP = "app.openshelf.STOP"
        const val ACTION_START_TUNNEL = "app.openshelf.START_TUNNEL"
        const val ACTION_RETRY_TUNNEL_NOW = "app.openshelf.RETRY_TUNNEL_NOW"
        const val ACTION_STOP_TUNNEL = "app.openshelf.STOP_TUNNEL"
        const val ACTION_COPY_URL = "app.openshelf.COPY_URL"
        private const val CHANNEL = "openshelf_share_keepalive"
        private const val NOTIFICATION_ID = 42
    }
}
