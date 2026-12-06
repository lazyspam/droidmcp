package com.lazyexec.droidmcp.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.lazyexec.droidmcp.ActivityLog
import com.lazyexec.droidmcp.AiEvent
import com.lazyexec.droidmcp.App
import com.lazyexec.droidmcp.BuildInfo
import com.lazyexec.droidmcp.DroidAccessibility
import com.lazyexec.droidmcp.NotifListener
import com.lazyexec.droidmcp.Prefs
import com.lazyexec.droidmcp.Shell
import com.lazyexec.droidmcp.Status

/** Snapshot of everything the screens show. Refreshed from the service's static state. */
data class UiSnapshot(
    val running: Boolean = false,
    val relay: String = "off",
    val local: String = "off",
    val root: Boolean = false,
    val rootText: String = "not checked",
    val error: String? = null,
    val publicUrl: String? = null,
    /** http://<Wi-Fi IPv4>:<port>/mcp (PHONE_IP when there is none); used when there is no relay URL. */
    val localUrl: String = "",
    val token: String = "",
    val deviceId: String = "",
    val events: List<AiEvent> = emptyList(),
    val a11y: Boolean = false,
    val notif: Boolean = false,
    val sms: Boolean = false,
    val files: Boolean = false,
    val overlay: Boolean = false,
    val crash: String? = null,
    val startedAt: Long = 0,
    val now: com.lazyexec.droidmcp.Doing? = null,
    val model: String = "",
    val minute: Long = 0,
) {
    val connected get() = running && relay == "connected"
    val connecting get() = running && !connected && publicUrl != null
    /** The URL AI clients should use: the relay one, else the local one. */
    val mcpUrl get() = publicUrl ?: localUrl
}

/** The phone's Wi-Fi IPv4 address, or null when it has none. */
private fun wifiIpv4(): String? = runCatching {
    java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        .filter { it.isUp && !it.isLoopback && it.name.startsWith("wlan") }
        .flatMap { it.inetAddresses.toList() }
        .firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }?.hostAddress
}.getOrNull()

class AppState(private val ctx: Context) {
    var ui by mutableStateOf(UiSnapshot())
        private set

    private var eventsVersion = -1L
    private var cachedEvents: List<AiEvent> = emptyList()
    private var ipAt = 0L
    private var cachedIp: String? = null
    private var crashStamp = -1L
    private var cachedCrash: String? = null

    /** The last crash report, read again only when the file changes (refresh runs every second on the main thread). */
    private fun crash(): String? {
        val f = App.crashFile(ctx)
        val stamp = if (f.exists()) f.lastModified() else 0L
        if (stamp != crashStamp) {
            crashStamp = stamp
            cachedCrash = if (stamp != 0L) runCatching { f.readText().take(3000) }.getOrNull() else null
        }
        return cachedCrash
    }

    fun refresh() {
        if (ActivityLog.version != eventsVersion) { eventsVersion = ActivityLog.version; cachedEvents = ActivityLog.events() }
        val publicUrl = Prefs.publicUrl(ctx)
        // Looked up only without a relay URL, and at most every 5 s (refresh runs every second on the main thread).
        if (publicUrl == null && System.currentTimeMillis() - ipAt > 5_000) { ipAt = System.currentTimeMillis(); cachedIp = wifiIpv4() }
        ui = UiSnapshot(
            running = Status.running,
            relay = Status.relay,
            local = Status.local,
            root = Shell.rootState == true,
            rootText = when (Shell.rootState) {
                true -> "granted"
                // The service may have recorded "granted" before root was removed.
                false -> if (Status.root == "granted") "not available (lost since start)" else Status.root
                null -> Status.root
            },
            error = Status.error,
            publicUrl = publicUrl,
            localUrl = "http://${cachedIp ?: "PHONE_IP"}:${Prefs.localPort(ctx)}/mcp",
            token = Prefs.token(ctx),
            deviceId = Prefs.deviceName(ctx),
            events = cachedEvents,
            a11y = DroidAccessibility.instance != null,
            notif = NotifListener.enabled(ctx),
            sms = ctx.checkSelfPermission(android.Manifest.permission.READ_SMS) == android.content.pm.PackageManager.PERMISSION_GRANTED,
            files = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
                else ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED,
            overlay = Settings.canDrawOverlays(ctx),
            crash = crash(),
            startedAt = Status.startedAt,
            now = Status.current,
            model = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}",
            minute = System.currentTimeMillis() / 60_000,
        )
    }

    fun clientJson(): String {
        val url = ui.mcpUrl
        if (!Prefs.requireToken(ctx)) return """{"mcpServers":{"android":{"type":"http","url":"$url"}}}"""
        return """{"mcpServers":{"android":{"type":"http","url":"$url","headers":{"Authorization":"Bearer ${ui.token}"}}}}"""
    }

    fun claudeCommand(): String {
        val url = ui.mcpUrl
        if (!Prefs.requireToken(ctx)) return "claude mcp add --transport http android $url"
        return "claude mcp add --transport http android $url --header \"Authorization: Bearer ${ui.token}\""
    }

    fun copy(label: String, text: String) {
        ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, text))
        // Android 13+ shows its own clipboard confirmation.
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(ctx, "Copied", Toast.LENGTH_SHORT).show()
    }

    val version = BuildInfo.VERSION
}
