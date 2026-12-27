package org.aircastify.app.device

import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.util.regex.Pattern
import org.junit.Assert.assertTrue
import org.junit.rules.TestWatcher
import org.junit.runner.Description

/**
 * The emulator, with the real app on it. The tests only touch the app's screen, notification and buttons, and share
 * its user and files. That also lets them see its processes.
 */
object Phone {
    private const val APP = "org.aircastify.app"
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context: Context = instrumentation.targetContext
    val assets get() = instrumentation.context.assets
    val device: UiDevice = UiDevice.getInstance(instrumentation).also { Configurator.getInstance().waitForIdleTimeout = 1000 }

    fun shell(command: String): String = device.executeShellCommand(command)

    fun until(problem: String, seconds: Int = 20, detail: () -> Any? = { "" }, done: () -> Boolean) {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (!done()) {
            if (System.nanoTime() > end) throw AssertionError("After $seconds s: $problem ${detail()}")
            Thread.sleep(200)
        }
    }

    // Programs and processes

    private val programs = File(context.applicationInfo.nativeLibraryDir)

    /** Runs a bundled program as the app does, and gives its exit code and everything it wrote. */
    fun run(name: String, vararg arguments: String): Pair<Int, String> {
        val process = ProcessBuilder(File(programs, "lib$name.so").path, *arguments).redirectInput(File("/dev/null")).redirectErrorStream(true).start()
        val output = process.inputStream.use { it.reader().readText() }
        return process.waitFor() to output
    }

    private fun processes() = File("/proc").listFiles().orEmpty().mapNotNull { folder ->
        val id = folder.name.toIntOrNull() ?: return@mapNotNull null
        runCatching { id to File(folder, "cmdline").readText().trimEnd('\u0000').split('\u0000') }.getOrNull()
    }

    /** The app's own process, not the one of the tests. */
    val app get() = processes().firstOrNull { it.second[0] == APP }?.first

    /** The bundled programs that are running now. */
    val helpers get() = processes().filter { it.second[0].startsWith("${programs.path}/") }.map { it.second[0].substringAfterLast("/lib").removeSuffix(".so") }

    /** Copies of videos, downloads and logs. */
    val leftovers get() = File(context.noBackupFilesDir, "temporary").walk().filter { it.isFile }.toList()

    // Android's own view of the app

    val inForeground get() = "isForeground=true" in shell("dumpsys activity services $APP/.CastService")
    val serviceExists get() = "ServiceRecord{" in shell("dumpsys activity services $APP/.CastService")
    val staysAwake get() = "AirCastify:cast" in shell("dumpsys power").substringAfter("Wake Locks:").substringBefore("\n\n")
    val session get() = shell("dumpsys media_session").substringAfter("package=$APP", "").take(1500)
    val notification get() = context.getSystemService(NotificationManager::class.java).activeNotifications.firstOrNull()?.notification
    val notice get() = notification?.extras?.run { "${getCharSequence("android.title")}: ${getCharSequence("android.text")}" }

    /** Where this phone is on the Wi-Fi network. */
    fun address(): InetAddress {
        val networks = context.getSystemService(ConnectivityManager::class.java)
        fun find() = @Suppress("DEPRECATION") networks.allNetworks
            .filter { networks.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
            .firstNotNullOfOrNull { wifi -> networks.getLinkProperties(wifi)?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet4Address } }
        until("the emulator has no Wi-Fi", 60) { find() != null }
        return find()!!
    }

    // Screen

    fun shot(name: String) { shell("screencap -p /data/local/tmp/shots/${Build.VERSION.SDK_INT}-$name.png") }

    private fun pattern(text: String) = Pattern.compile(".*${Pattern.quote(text)}.*", Pattern.DOTALL)
    fun find(text: String): UiObject2? = device.findObject(By.text(pattern(text))) ?: device.findObject(By.desc(pattern(text)))

    /** Waits until [text] is on the screen, as words or as the name of a button. */
    fun see(text: String, seconds: Int = 20): UiObject2 {
        var found: UiObject2? = null
        until("“$text” is not on the screen", seconds) { find(text).also { found = it } != null }
        return found!!
    }

    fun tap(text: String, seconds: Int = 20) {
        repeat(3) {
            try { return see(text, seconds).click() } catch (_: StaleObjectException) {} // the screen changed just then
        }
        see(text).click()
    }

    /** Taps a slider at a part of its width, from 0 to 1. */
    fun slide(name: String, part: Double) = see(name).visibleBounds.let { device.click(it.left + (it.width() * part).toInt(), it.centerY()) }.let {}

    fun picture(): Bitmap = instrumentation.uiAutomation.takeScreenshot()

    /** Opens or shares samples from another app. */
    fun open(vararg names: String) { shell("am start -W -n $APP.test/$APP.device.Share --es names ${names.joinToString(",")}") }
    fun launch() { shell("am start -W -n $APP/.MainActivity -a android.intent.action.MAIN -c android.intent.category.LAUNCHER") }

    /** Presses play. The first time, Android 13 and later ask about notifications. */
    fun play() {
        tap("Play on TV")
        if (Build.VERSION.SDK_INT >= 33) until("the app does not ask about notifications", 10) { find("Allow") != null || context.checkSelfPermission("android.permission.POST_NOTIFICATIONS") == 0 }
        if (Build.VERSION.SDK_INT >= 33) find("Allow")?.click()
    }

    /** Takes the app out of the recent apps, as swiping it away does. */
    fun swipeAway() {
        var stack: String? = null
        for (line in shell("am stack list").lines()) {
            Regex("(?:Stack|RootTask) id=(\\d+)").find(line)?.let { stack = it.groupValues[1] }
            if ("$APP/" in line) shell("am stack remove $stack")
        }
        until("the app is still among the recent apps", detail = { shell("am stack list") }) { "$APP/" !in shell("am stack list") }
    }

    fun wake() {
        device.wakeUp()
        shell("wm dismiss-keyguard")
    }

    /** As if the phone had just been turned on. */
    fun restart() {
        wake()
        device.pressHome()
        swipeAway()
        kill()
    }

    fun kill() {
        app?.let(Process::killProcess)
        until("the app is still running") { app == null }
    }

    /** Keeps what was on the screen when a test failed. */
    class Evidence : TestWatcher() {
        override fun failed(error: Throwable, test: Description) {
            shot("FAILED-${test.methodName}")
            val screen = ByteArrayOutputStream().also(device::dumpWindowHierarchy).toString()
            screen.lines().forEach { Log.i("Screen", it) }
            Log.i("Screen", "helpers $helpers, files $leftovers, notification $notice")
            Log.e("Failed", test.methodName, error)
        }
    }

    fun assertHas(whole: String, part: String) = assertTrue("“$part” is not in: $whole", part in whole)
}
