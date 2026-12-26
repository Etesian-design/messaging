package com.bompotis.etesian.messaging.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import com.bompotis.etesian.messaging.access.AppSubject
import java.io.File
import java.security.MessageDigest

/** The icons of the apps that wrote to agents, kept so that their conversations have them when the app is gone. */
object AppFaces {
    private const val DIR = "apps"
    private const val PX = 192

    fun file(ctx: Context, app: AppSubject): File = File(File(ctx.filesDir, DIR),
        MessageDigest.getInstance("SHA-256").digest(app.key.toByteArray()).take(8).joinToString("") { "%02x".format(it) } + ".png")

    /** Takes the icon as the installed app has it, when it is not here yet or the app was updated since. */
    fun keep(ctx: Context, app: AppSubject) { runCatching {
        val f = file(ctx, app)
        val pm = ctx.packageManager
        if (f.lastModified() > pm.getPackageInfo(app.pkg, 0).lastUpdateTime) return
        val icon = pm.getApplicationIcon(app.pkg)
        val b = Bitmap.createBitmap(PX, PX, Bitmap.Config.ARGB_8888)
        icon.setBounds(0, 0, PX, PX); icon.draw(Canvas(b))
        f.parentFile!!.mkdirs()
        // written beside it and put in its place in one step: two requests can come at once
        val new = File.createTempFile("icon", null, f.parentFile)
        new.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        if (!new.renameTo(f)) new.delete()
    } }
}
