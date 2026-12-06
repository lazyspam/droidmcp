package com.lazyexec.droidmcp

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps already-given access working. Android often leaves a granted service unbound after a reboot, an update or
 * the process being killed: the switch in Settings is still on, but the service never connects, so tools fail
 * until the user toggles it off and on. This notices that and reconnects it.
 *
 * Safe to call often (app opened, server started): it only acts on what is actually broken.
 */
object Permissions {
    private val main = Handler(Looper.getMainLooper())
    private val busy = AtomicBoolean(false)

    /** Give a freshly enabled or just-booted service this long to connect on its own before we step in. */
    private const val CONNECT_GRACE_MS = 8_000L

    fun heal(ctx: Context) {
        val c = ctx.applicationContext
        rebindNotificationListener(c)
        main.postDelayed({ healLater(c) }, CONNECT_GRACE_MS)
    }

    /** Asks Android to bind the notification listener again when access is on but it isn't connected. */
    fun rebindNotificationListener(c: Context) {
        if (NotifListener.instance != null || !NotifListener.enabled(c)) return
        try {
            NotificationListenerService.requestRebind(ComponentName(c, NotifListener::class.java))
            Log.i(Mcp.TAG, "permissions: asked Android to rebind the notification listener")
        } catch (e: Exception) {
            Log.w(Mcp.TAG, "notification listener rebind", e)
        }
    }

    private fun healLater(c: Context) {
        if (!busy.compareAndSet(false, true)) return
        Thread {
            try {
                rebindNotificationListener(c)
                if (Shell.rootState == true) {
                    // Re-grant anything that was revoked (Android 11+ auto-revokes unused apps' permissions).
                    RootGrants.apply(c)
                    if (DroidAccessibility.instance == null && DroidAccessibility.enabled(c)) restartAccessibility(c)
                }
            } catch (e: Exception) {
                Log.w(Mcp.TAG, "permissions heal", e)
            } finally {
                busy.set(false)
                ActivityLog.listener?.invoke()
            }
        }.start()
    }

    /**
     * The accessibility switch is on but the service isn't running (common after a reboot or a crash). Without root
     * only the user can fix this; with root we turn our entry off and on again, which makes Android bind it.
     */
    private fun restartAccessibility(c: Context) {
        val me = ComponentName(c, DroidAccessibility::class.java).flattenToString()
        val cur = Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val others = cur.split(':').filter { it.isNotBlank() && ComponentName.unflattenFromString(it.trim())?.flattenToString() != me }
        val without = others.joinToString(":")
        val with = (others + me).joinToString(":")
        val off = if (without.isEmpty()) "settings delete secure enabled_accessibility_services" else
            "settings put secure enabled_accessibility_services ${Shell.q(without)}"
        try {
            val r = Shell.run("$off; sleep 1; settings put secure enabled_accessibility_services ${Shell.q(with)}; " +
                "settings put secure accessibility_enabled 1", root = true, timeoutSec = 20)
            if (r.exitCode == 0) ActivityLog.add("root: reconnected the accessibility service")
            else Log.w(Mcp.TAG, "accessibility restart failed: ${r.stderr}")
        } catch (e: RootUnavailable) {
            Log.w(Mcp.TAG, "accessibility restart: ${e.message}")
        }
    }
}
