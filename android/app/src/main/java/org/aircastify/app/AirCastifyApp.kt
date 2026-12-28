package org.aircastify.app

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import java.io.File
import java.io.IOException
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import org.aircastify.app.cast.CastError
import org.aircastify.app.cast.Dlna
import org.aircastify.app.cast.Television
import org.aircastify.app.media.OpenFile

class AirCastifyApp : Application() {
    /** Lives as long as the process, so casting goes on when the screen is closed. */
    val caster by lazy { Caster(AndroidPhone(this), MainScope()) }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            // Only a started service is told when the app is swiped away
            override fun onActivityStarted(activity: Activity) {
                try { startService(Intent(this@AirCastifyApp, CastService::class.java)) } catch (_: IllegalStateException) {}
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }
}

private class AndroidPhone(private val context: Context) : Phone {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val programs = context.applicationInfo.nativeLibraryDir.orEmpty() // the only place Android runs programs from
    private val networks = LinkedHashSet<Network>() // Wi-Fi and Ethernet
    @Volatile private var hotspot: NetworkInterface? = null

    // Not the cache folder, which Android may empty while the TV is playing
    override val temporary = File(context.noBackupFilesDir, "temporary")
    override val torrentEnvironment = mapOf(
        "TMPDIR" to temporary.path,
        "HOME" to temporary.path,
        "GOMEMLIMIT" to "256MiB",
        // From Android 14 on the first folder has the newer list. Android 11 only has the second.
        "SSL_CERT_DIR" to listOf("/apex/com.android.conscrypt/cacerts", "/system/etc/security/cacerts").filter { File(it).isDirectory }.joinToString(":"),
    )
    override val onLocalNetwork = MutableStateFlow(false)
    override val onMobileData = MutableStateFlow(false)

    init {
        val main = Handler(Looper.getMainLooper())
        val current = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        onMobileData.value = current?.isMobile == true
        // A router without internet will do
        val local = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        connectivity.registerNetworkCallback(local, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = change { add(network) }
            override fun onLost(network: Network) = change { remove(network) }
            private fun change(change: MutableSet<Network>.() -> Unit) {
                synchronized(networks) { networks.change() }
                lookAround()
                main.postDelayed(::lookAround, 5000) // a Wi-Fi network that is gone can look like a hotspot for a moment
            }
        }, main)
        // Android does not list the phone's own hotspot as a network, but a TV can be on it
        ContextCompat.registerReceiver(context, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = lookAround()
        }, IntentFilter("android.net.conn.TETHER_STATE_CHANGED"), ContextCompat.RECEIVER_EXPORTED)
        lookAround()
        if (current?.isLocal == true) onLocalNetwork.value = true // the callback follows in a moment
        connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) { onMobileData.value = capabilities.isMobile }
            override fun onLost(network: Network) { onMobileData.value = false }
        }, main)
        Dlna.bindSocket = { socket -> bind { it.bindSocket(socket) } }
    }

    private fun lookAround() {
        hotspot = if (networks.isEmpty()) findHotspot() else null
        onLocalNetwork.value = networks.isNotEmpty() || hotspot != null
    }

    private val NetworkCapabilities.isLocal
        get() = hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    private val NetworkCapabilities.isMobile get() = hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && !isLocal

    override fun bind(socket: DatagramSocket) {
        // The search would go out over mobile data otherwise
        try { hotspot?.let { (socket as? MulticastSocket)?.networkInterface = it } } catch (_: IOException) {}
        bind { it.bindSocket(socket) }
    }

    private fun bind(bind: (Network) -> Unit) {
        // Some VPNs refuse this, and then the default route may still lead to the TV
        try { synchronized(networks) { networks.lastOrNull() }?.let(bind) } catch (_: IOException) {}
    }

    override suspend fun discover(): List<Television> {
        // Without it many phones drop the traffic that finding a TV depends on
        val lock = context.getSystemService(WifiManager::class.java).createMulticastLock("AirCastify").apply { setReferenceCounted(false) }
        lock.acquire()
        try { return Dlna.discover(bind = ::bind) } finally { lock.release() }
    }

    override fun program(name: String) = "$programs/lib$name.so"

    override fun endStrays() {
        if (programs.isEmpty()) return
        for (process in File("/proc").listFiles().orEmpty()) {
            val id = process.name.toIntOrNull() ?: continue
            val command = try { File(process, "cmdline").readText() } catch (_: IOException) { continue }
            if (command.startsWith("$programs/lib")) Process.killProcess(id)
        }
    }

    override fun open(uri: String): Pair<String, OpenFile> {
        val address = Uri.parse(uri)
        // Lets the file be opened again after the screen that picked it is gone. Shared files do not offer it.
        try { context.contentResolver.takePersistableUriPermission(address, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: SecurityException) {}
        try {
            val name = context.contentResolver.query(address, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: address.lastPathSegment?.substringAfterLast('/') ?: "Video"
            val file = context.contentResolver.openFileDescriptor(address, "r") ?: throw IOException()
            if (file.statSize < 0) {
                file.close()
                throw CastError("“$name” can't be played from there. Save it on the phone first.")
            }
            return name to OpenFile(ParcelFileDescriptor.AutoCloseInputStream(file))
        } catch (error: CastError) {
            throw error
        } catch (_: Exception) { // each app that offers files fails in its own way
            throw CastError("A file could not be opened. It may have been moved or deleted.")
        }
    }

    override fun forget(uri: String) {
        try { context.contentResolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: SecurityException) {}
    }

    override fun startCasting() {
        // Refused when the app is not on screen. Casting still works then, until Android pauses the app.
        try { ContextCompat.startForegroundService(context, Intent(context, CastService::class.java).setAction(CastService.CAST)) } catch (_: IllegalStateException) {}
    }
}

private fun findHotspot() =
    try { NetworkInterface.getNetworkInterfaces()?.toList()?.firstOrNull { it.isUp && isHotspot(it.name, it.inetAddresses.toList()) } } catch (_: IOException) { null }

/** By the names that phones give to Wi-Fi. Mobile data has private addresses too, but is called rmnet or ccmni. */
internal fun isHotspot(name: String, addresses: List<InetAddress>) =
    Regex("(wlan|swlan|ap|softap)\\d+").matches(name) && addresses.any { it is Inet4Address && it.isSiteLocalAddress }
