// SPDX-License-Identifier: Apache-2.0
package io.airpilot.android.service

import android.content.*
import android.os.IBinder
import android.util.Log

// A binding belongs to the process. Losing the client releases the route even on a crash.
object SpeakerLink : ServiceConnection {
    private var previewing = false
    private var inSession = false
    private var bound = false
    private var boundForSession = false
    fun preview(context: Context, show: Boolean) {
        previewing = show && !inSession
        update(context.applicationContext)
    }
    fun session(context: Context, started: Boolean) {
        previewing = false
        inSession = started
        update(context.applicationContext)
    }
    private fun update(app: Context) {
        if (bound == (previewing || inSession) && (!bound || boundForSession == inSession)) return
        if (bound) {
            app.unbindService(this)
            bound = false
        }
        if (previewing || inSession) {
            val pkg = "local.skydive.routeplus"
            val target = Intent().setClassName(pkg, "$pkg.Route")
            if (inSession) target.action = "$pkg.LIVE"
            boundForSession = inSession
            if (app.packageManager.checkSignatures(app.packageName, pkg) != android.content.pm.PackageManager.SIGNATURE_MATCH) {
                Log.w("PlusSession","Missing or untrusted speaker helper")
                return
            }
            bound = runCatching { app.bindService(target, this, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
            if (!bound) Log.w("PlusSession","Speaker binding failed")
        }
    }
    override fun onServiceConnected(name: ComponentName, service: IBinder) { Log.i("PlusSession","speaker connected") }
    override fun onServiceDisconnected(name: ComponentName) { Log.i("PlusSession","speaker disconnected") }
}
