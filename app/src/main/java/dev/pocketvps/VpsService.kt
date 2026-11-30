package dev.pocketvps

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import java.net.NetworkInterface
import java.security.SecureRandom

/** Foreground service that keeps containers and the Docker API alive while the screen is off. */
class VpsService : Service() {
    private var api: DockerApi? = null
    private var usb: UsbTunnel? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Engine.init(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "PocketVPS", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, notification("Iniciando..."))
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pocketvps:engine").apply { acquire() }
        restartApi()
        usb = runCatching { UsbTunnel(prefs(this).getInt("port", 2375)).also { it.start() } }.getOrNull()
        Thread { Engine.autostart() }.start()
        Thread({ MemoryGuard.run { name, mb ->
            nm.notify(2, Notification.Builder(this, CHANNEL).setContentTitle("Memória baixa")
                .setContentText("Encerrei $name ($mb MB) para o Android não fechar o PocketVPS")
                .setSmallIcon(R.drawable.ic_stat).build())
        } }, "pv-memguard").apply { isDaemon = true }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RESTART_API) restartApi()
        return START_STICKY
    }

    private fun restartApi() {
        api?.stop(); api = null
        val p = prefs(this)
        val lan = p.getBoolean("lan", false)
        val port = p.getInt("port", 2375)
        val status = try {
            DockerApi(port, lan, token(this)).also { it.start(); api = it }
            "Docker API em ${if (lan) "${lanIp() ?: "0.0.0.0"}:$port (rede local)" else "127.0.0.1:$port"}"
        } catch (e: Exception) { "API falhou: ${e.message}" }
        apiStatus = status
        getSystemService(NotificationManager::class.java).notify(1, notification(status))
        Engine.listener?.invoke()
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setContentTitle("PocketVPS ativo").setContentText(text)
            .setSmallIcon(R.drawable.ic_stat).setOngoing(true).setContentIntent(open).build()
    }

    override fun onDestroy() {
        api?.stop()
        usb?.stop()
        Engine.stopAll()
        wake?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "engine"
        const val ACTION_RESTART_API = "dev.pocketvps.RESTART_API"
        @Volatile var apiStatus = "parado"

        fun prefs(c: Context) = c.getSharedPreferences("pv", Context.MODE_PRIVATE)

        fun token(c: Context): String {
            val p = prefs(c)
            return p.getString("token", null) ?: ByteArray(16).also { SecureRandom().nextBytes(it) }
                .joinToString("") { "%02x".format(it) }.also { p.edit().putString("token", it).apply() }
        }

        fun start(c: Context, action: String? = null) =
            c.startForegroundService(Intent(c, VpsService::class.java).setAction(action))

        fun lanIp(): String? = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }.firstOrNull { it is java.net.Inet4Address && it.isSiteLocalAddress }?.hostAddress
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && VpsService.prefs(context).getBoolean("boot", true)) VpsService.start(context)
    }
}
