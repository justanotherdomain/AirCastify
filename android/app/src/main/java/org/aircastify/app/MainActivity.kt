package org.aircastify.app

import android.Manifest.permission.POST_NOTIFICATIONS
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.core.content.IntentCompat
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.aircastify.app.ui.AirCastifyScreen
import org.aircastify.app.ui.Offers

open class MainActivity : ComponentActivity() {
    protected open val caster: CasterActions get() = (application as AirCastifyApp).caster
    private val offers: Offers by viewModels()
    private val askToNotify = registerForActivityResult(RequestPermission()) {} // casting carries on either way

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The screen is always dark and paints its own shade behind the bars
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        setContent {
            val offered by offers.torrents.collectAsStateWithLifecycle()
            AirCastifyScreen(caster, offered.firstOrNull(), offers::answered, ::askOnce)
        }
        // Android can end the app in the background and restore only its screen
        if (savedInstanceState == null || caster.state.value.televisions.isEmpty()) caster.search()
        // Reopened from the recent apps list, it would add the same file again
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) receive(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    private fun receive(intent: Intent) {
        val link = intent.data
        if (link?.scheme == "magnet") return offers.add(link.toString())
        val files = when (intent.action) {
            Intent.ACTION_VIEW -> listOfNotNull(link)
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> emptyList()
        }.filter { it.scheme == "content" } // a file: address could name this app's own files
        if (files.isNotEmpty()) offers.open(caster, this, files)
    }

    /** Asks once, when the first cast starts. Before Android 13 there is nothing to ask. */
    private fun askOnce() {
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(POST_NOTIFICATIONS) == PERMISSION_GRANTED) return
        val notes = getSharedPreferences("screen", MODE_PRIVATE)
        if (notes.getBoolean("asked to notify", false)) return
        notes.edit { putBoolean("asked to notify", true) }
        askToNotify.launch(POST_NOTIFICATIONS)
    }
}
