package com.bompotis.etesian.messaging.access

import android.content.ContentProvider
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Binder

/**
 * The other apps of Etesian that Messaging works together with, each looked at anew every time: one is believed when it is signed with the same key
 * as Messaging, or when both are part of the system image, which holds apps with different keys, and it is one of those named here.
 * No permission is asked for: another app could have declared it first.
 */
object Kin {
    /** Etesian's home screen, which has the desktop. */
    const val DESKTOP = "com.bompotis.etesian.launcher"
    /** Those of the system image that offer agents something. */
    val OFFERING = setOf("org.lineageos.etar", DESKTOP)

    fun may(ctx: Context, pkg: String, named: Set<String>): Boolean = runCatching {
        val pm = ctx.packageManager
        fun system(p: String) = pm.getApplicationInfo(p, 0).flags and ApplicationInfo.FLAG_SYSTEM != 0
        pm.checkSignatures(ctx.packageName, pkg) == PackageManager.SIGNATURE_MATCH || pkg in named && system(pkg) && system(ctx.packageName)
    }.getOrDefault(false)

    /** Whether the desktop calls [p] on this thread. */
    fun desktop(p: ContentProvider): Boolean {
        val ctx = p.context ?: return false
        // Android has checked that the name is one of the caller's
        val pkg = runCatching { p.callingPackage }.getOrNull() ?: return false
        return pkg == DESKTOP && pkg in ctx.packageManager.getPackagesForUid(Binder.getCallingUid()).orEmpty() && may(ctx, pkg, setOf(DESKTOP))
    }
}
