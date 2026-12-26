package com.bompotis.etesian.messaging.ai

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.PdfRendererPreV
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.ext.SdkExtensions
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Takes the text out of a PDF with Android's own reader, in a process of its own that has no permission and no file but the one it
 * is handed (android:isolatedProcess): a file made to break the reader breaks that process alone, and one it never ends with is
 * ended with it.
 */
class PdfText : Service() {
    private val inside = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != READ) return super.onTransact(code, data, reply, flags)
            val pdf = data.readTypedObject(ParcelFileDescriptor.CREATOR); val out = data.readTypedObject(ParcelFileDescriptor.CREATOR)
            Thread { ParcelFileDescriptor.AutoCloseOutputStream(out).use { o ->
                val how = try { pdf!!.use { o.write(text(it).toByteArray()) }; OK } catch (e: SecurityException) { LOCKED } catch (e: Throwable) { BROKEN }
                runCatching { o.write(how) }
            } }.start()
            return true
        }
    }
    override fun onBind(intent: Intent?): IBinder = inside

    companion object {
        private const val READ = IBinder.FIRST_CALL_TRANSACTION
        // behind the text: bytes that no UTF-8 has. None of them: the process ended before
        private const val OK = 0xfd
        private const val LOCKED = 0xfe
        private const val BROKEN = 0xff
        private const val WAIT_S = 60L
        private const val PAGES = 3000
        private val pool = Executors.newCachedThreadPool { r -> Thread(r, "messaging-pdf").apply { isDaemon = true } }

        /** Whether this Android can: since 15, and before with a newer PDF module. */
        fun can() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM || SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 13

        private fun text(pdf: ParcelFileDescriptor): String {
            val out = StringBuilder()
            fun page(n: Int, of: Int, l: List<String>) { if (of > 1) out.append(if (n > 0) "\n\n" else "").append("[Page ").append(n + 1).append(" of ").append(of).append("]\n"); l.joinTo(out, "\n") }
            fun full() = out.length > Thing.MOST_CHARS
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) PdfRenderer(pdf).use { r ->
                for (i in 0 until minOf(r.pageCount, PAGES)) if (!full()) r.openPage(i).use { p -> page(i, r.pageCount, p.textContents.map { it.text }) }
            } else if (can()) PdfRendererPreV(pdf).use { r ->
                for (i in 0 until minOf(r.pageCount, PAGES)) if (!full()) r.openPage(i).use { p -> page(i, r.pageCount, p.textContents.map { it.text }) }
            }
            return out.toString().replace("\r\n", "\n").replace('\r', '\n')
        }

        private val PAGE = Regex("\\[Page \\d+ of \\d+]\\n")

        /** The text of [pdf], with the pages marked; throws [Refused]. Not on the main thread. */
        internal fun read(ctx: Context, pdf: File): String {
            if (!can()) throw Refused(Why.NO_PDF)
            val there = CompletableFuture<IBinder>()
            val c = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, b: IBinder?) { if (b == null) there.cancel(true) else there.complete(b) }
                override fun onServiceDisconnected(name: ComponentName?) {}
                override fun onNullBinding(name: ComponentName?) { there.cancel(true) }
            }
            // a process for this one file
            val bound = ctx.bindIsolatedService(Intent(ctx, PdfText::class.java), Context.BIND_AUTO_CREATE, "pdf", pool, c)
            try {
                if (!bound) throw Refused(Why.NO_PDF)
                val b = runCatching { there.get(20, TimeUnit.SECONDS) }.getOrNull() ?: throw Refused(Why.NO_PDF)
                val pipe = ParcelFileDescriptor.createPipe()
                val got = pool.submit(Callable { ParcelFileDescriptor.AutoCloseInputStream(pipe[0]).use { it.readNBytes(Thing.MOST_CHARS * 4) } })
                val p = Parcel.obtain()
                try {
                    ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY).use { f -> p.writeTypedObject(f, 0); p.writeTypedObject(pipe[1], 0); b.transact(READ, p, null, IBinder.FLAG_ONEWAY) }
                } catch (e: android.os.RemoteException) { throw Refused(Why.BROKEN) } finally { p.recycle(); pipe[1].close() }
                val all = runCatching { got.get(WAIT_S, TimeUnit.SECONDS) }.getOrNull() ?: throw Refused(Why.BROKEN)
                when (all.lastOrNull()?.toInt()?.and(0xff)) { OK -> {}; LOCKED -> throw Refused(Why.PASSWORD); else -> throw Refused(Why.BROKEN) }
                val t = String(all, 0, all.size - 1, Charsets.UTF_8)
                if (t.length > Thing.MOST_CHARS) throw Refused(Why.BIG)
                if (t.replace(PAGE, "").isBlank()) throw Refused(Why.SCAN)
                return t
            } finally { runCatching { ctx.unbindService(c) } }
        }
    }
}
