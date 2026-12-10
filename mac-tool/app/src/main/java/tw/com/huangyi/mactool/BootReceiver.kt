package tw.com.huangyi.mactool

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.Locale

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        Thread {
            try {
                val prefs = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
                val mac = prefs.getString(MainActivity.KEY_MAC, null)?.uppercase(Locale.US) ?: return@Thread
                if (!isValidMac(mac)) return@Thread
                repeat(20) {
                    val script = "ip link set eth0 down && ip link set dev eth0 address $mac && ip link set eth0 up && ip link show eth0"
                    val result = RootShell.run(script, 15)
                    if (result.exitCode == 0 && result.output.contains(mac, true)) {
                        Log.i(TAG, "Applied saved MAC to eth0: $mac")
                        return@Thread
                    }
                    Thread.sleep(3000)
                }
                Log.e(TAG, "Could not apply saved MAC to eth0 after retries")
            } catch (e: Exception) {
                Log.e(TAG, "Boot MAC apply failed", e)
            } finally {
                pending.finish()
            }
        }.start()
    }
    private fun isValidMac(value: String): Boolean {
        if (!Regex("(?i)^([0-9A-F]{2}:){5}[0-9A-F]{2}$").matches(value)) return false
        val first = value.substring(0, 2).toInt(16)
        return (first and 1) == 0 && value != "00:00:00:00:00:00"
    }
    companion object { private const val TAG = "HYMacBoot" }
}