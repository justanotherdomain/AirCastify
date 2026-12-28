package org.aircastify.app.device

import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * The TV as a program of its own, for the release build, which these tests cannot be loaded into.
 * It takes the folder of the bundled programs and one for videos, and writes down everything that happens.
 */
object StandaloneTv {
    @JvmStatic
    fun main(arguments: Array<String>) {
        val address = NetworkInterface.getByName("wlan0").inetAddresses.toList().first { it is Inet4Address }
        val tv = FakeTv(File(arguments[1]), address, File(arguments[0]))
        println("TV at $address")
        var (state, actions, described) = Triple("", 0, 0)
        while (true) {
            Thread.sleep(200)
            while (actions < tv.actions.size) println("${System.currentTimeMillis()} action ${tv.actions[actions++]}")
            tv.showings.getOrNull(described)?.takeIf { it.complete }?.let {
                println("received ${it.length} s: ${it.kinds()}")
                described++
            }
            if (tv.state != state) println("${System.currentTimeMillis()} state ${tv.state}").also { state = tv.state }
            // The app asks every second how far the TV is
            tv.questions.lastOrNull()?.let { val silence = System.currentTimeMillis() - it; if (tv.state == "PLAYING" && silence > 5000) println("silent for $silence ms") }
        }
    }
}
