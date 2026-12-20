package com.smouha.call

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat

class CallBridgeService : Service() {
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        val pairing = BridgeState.getPairing(this)
        pairing.currentOffer()
        registerNetworkCallback()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                BridgeState.stopServer()
                unregisterNetworkCallback()
                releaseLocks()
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } catch (_: Exception) {
                }
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                promoteForegroundSafely(buildNotification())
                val ok = BridgeState.ensureServerRunning(applicationContext)
                if (ok) {
                    acquireLocks()
                }
                BridgeState.isServiceActive = true
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val prefs = BridgeState.getPrefs(applicationContext)
        if (prefs.autoStart) {
            scheduleSelfRestart(1500L)
        }
    }

    override fun onTimeout(startId: Int) {
        // Android 14/15 timeout guard (API 34+ signature compatible with compileSdk 34): smoothly restart bridge instead of dying idle
        val prefs = BridgeState.getPrefs(applicationContext)
        if (prefs.autoStart) {
            scheduleSelfRestart(2000L)
        }
        try {
            stopForeground(STOP_FOREGROUND_DETACH)
        } catch (_: Exception) {
        }
        stopSelf(startId)
    }

    private fun scheduleSelfRestart(delayMs: Long) {
        try {
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val restartIntent = Intent(applicationContext, CallBridgeService::class.java).apply {
                action = ACTION_START
            }
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(
                    applicationContext, 8767, restartIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            } else {
                PendingIntent.getService(
                    applicationContext, 8767, restartIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            val triggerAt = SystemClock.elapsedRealtime() + delayMs
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        } catch (_: Exception) {
        }
    }

    private fun promoteForegroundSafely(notif: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Exception) {
            try {
                startForeground(NOTIF_ID, notif)
            } catch (_: Exception) {
            }
        }
    }

    private fun updateNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification())
        } catch (_: Exception) {
        }
    }

    private fun acquireLocks() {
        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= 29) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "SmouhaCall:wifi").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (_: Exception) {
        }
        try {
            if (wakeLock == null) {
                val pm = applicationContext.getSystemService(POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SmouhaCall:cpu").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } else if (wakeLock?.isHeld == false) {
                wakeLock?.acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseLocks() {
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wifiLock = null
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        try {
            val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivityManager = cm
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    BridgeState.ensureServerRunning(applicationContext)
                    updateNotification()
                    BridgeState.notifyUi()
                }

                override fun onLinkPropertiesChanged(
                    network: Network,
                    linkProperties: android.net.LinkProperties
                ) {
                    BridgeState.ensureServerRunning(applicationContext)
                    updateNotification()
                    BridgeState.notifyUi()
                }
            }
            cm.registerNetworkCallback(req, cb)
            networkCallback = cb
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkCallback() {
        try {
            val cb = networkCallback ?: return
            connectivityManager?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
        networkCallback = null
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val ip = NetworkUtils.localIpv4() ?: "—"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text, Prefs.PORT) + " · $ip")
            .setSmallIcon(R.drawable.ic_stat_smouha)
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    override fun onDestroy() {
        BridgeState.isServiceActive = false
        unregisterNetworkCallback()
        releaseLocks()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "smouha_call_bridge"
        const val NOTIF_ID = 8765
        const val ACTION_STOP = "com.smouha.call.STOP"
        const val ACTION_START = "com.smouha.call.START"
    }
}

object BridgeState {
    @Volatile var running: Boolean = false
    @Volatile var isServiceActive: Boolean = false
    @Volatile var uiVisible: Boolean = false
    @Volatile var uiListener: (() -> Unit)? = null

    @Volatile private var prefsInstance: Prefs? = null
    @Volatile private var pairingInstance: PairingManager? = null
    @Volatile private var httpServer: BridgeHttpServer? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    fun getPrefs(ctx: Context): Prefs {
        return prefsInstance ?: synchronized(this) {
            prefsInstance ?: Prefs(ctx.applicationContext).also { prefsInstance = it }
        }
    }

    fun getPairing(ctx: Context): PairingManager {
        return pairingInstance ?: synchronized(this) {
            pairingInstance ?: PairingManager(getPrefs(ctx)).also { pairingInstance = it }
        }
    }

    /**
     * Guarantees BridgeHttpServer is listening on 0.0.0.0:8765 even if Android delays or restricts
     * ForegroundService promotion.
     */
    @Synchronized
    fun ensureServerRunning(ctx: Context): Boolean {
        val appCtx = ctx.applicationContext
        val existing = httpServer
        if (existing != null && existing.isAlive) {
            running = true
            notifyUi()
            return true
        }
        try {
            existing?.stop()
        } catch (_: Exception) {
        }
        httpServer = null
        return try {
            val s = BridgeHttpServer(appCtx, getPrefs(appCtx), getPairing(appCtx), Prefs.PORT)
            s.start()
            httpServer = s
            running = true
            notifyUi()
            true
        } catch (_: Exception) {
            try {
                Thread.sleep(180)
                val s2 = BridgeHttpServer(appCtx, getPrefs(appCtx), getPairing(appCtx), Prefs.PORT)
                s2.start()
                httpServer = s2
                running = true
                notifyUi()
                true
            } catch (_: Exception) {
                running = false
                notifyUi()
                false
            }
        }
    }

    @Synchronized
    fun stopServer() {
        try {
            httpServer?.stop()
        } catch (_: Exception) {
        }
        httpServer = null
        running = false
        notifyUi()
    }

    fun notifyUi() {
        val listener = uiListener ?: return
        mainHandler.post {
            try {
                listener.invoke()
            } catch (_: Exception) {
            }
        }
    }
}
