package dev.sof.messenger.service

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import dev.sof.messenger.app.SofRuntime
import dev.sof.messenger.core.Logx

/**
 * Foreground-сервис: держит процесс живым, пока открыт UI или идёт звонок.
 * Сам сетевой слой живёт в SofRuntime, сервис нужен только для приоритета процесса.
 */
class SoFService : Service() {

    override fun onCreate() {
        super.onCreate()
        SofRuntime.attach(this)
        SofRuntime.createChannels(this)
        val notification = SofRuntime.serviceNotification(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Важно: НЕ вызываем SofRuntime.ensureStarted() — он снова стартует сервис,
        // и получился бы бесконечный цикл onStartCommand.
        SofRuntime.attach(this)
        if (!SofRuntime.sessionManager.isRunning()) SofRuntime.sessionManager.start()
        return START_STICKY
    }

    override fun onDestroy() {
        Logx.i("service", "SoFService остановлен")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val NOTIFICATION_ID = 1
    }
}
