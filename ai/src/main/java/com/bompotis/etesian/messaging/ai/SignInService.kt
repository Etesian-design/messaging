package com.bompotis.etesian.messaging.ai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder

/**
 * Keeps Messaging awake while the user signs in to an AI service in the browser ([SignIn]): Android freezes an app that
 * is out of sight, and the browser's answer would find nobody. A short one: it ends with the sign-in, or by the system
 * after some minutes, and then an answer is taken as soon as the user is back here.
 */
class SignInService : Service() {
    companion object {
        private const val CHANNEL = "signin"
        private const val ID = 4090
        fun start(ctx: Context) { runCatching { ctx.startForegroundService(Intent(ctx, SignInService::class.java)) } }
    }

    private val changed: () -> Unit = { if (SignIn.state !is SignIn.State.Waiting) stopSelf() }
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.ai_signin_channel), NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_notify_sync_noanim).setContentTitle(getString(R.string.ai_signin_waiting))
            .setOngoing(true).apply { packageManager.getLaunchIntentForPackage(packageName)?.let { setContentIntent(PendingIntent.getActivity(this@SignInService, 0, it, PendingIntent.FLAG_IMMUTABLE)) } }.build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE) else startForeground(ID, n)
        SignIn.listen(changed)
        changed()
        return START_NOT_STICKY
    }
    override fun onTimeout(startId: Int) { stopSelf() }
    override fun onDestroy() { SignIn.unlisten(changed); super.onDestroy() }
}

/** The way back from the browser: Messaging's own task comes to the front as it was left. It reads nothing of what it is opened with. */
class SignedInActivity : android.app.Activity() {
    override fun onCreate(old: android.os.Bundle?) { super.onCreate(old); finish() }
}
