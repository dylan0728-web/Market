package tw.com.huangyi.mactool

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.Locale

class RemoteCommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_SET_MAC) return
        val mac = intent.getStringExtra(EXTRA_MAC)?.trim()?.uppercase(Locale.US) ?: return
        if (!isValidMac(mac)) {
            Log.e(TAG, "Rejected invalid MAC address")
            return
        }
        val pending = goAsync()
        Thread {
            try {
                context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
                    .edit().putString(MainActivity.KEY_MAC, mac).commit()
                val command = "ip link set eth0 down && ip link set dev eth0 address $mac && ip link set eth0 up && ip link show eth0"
                val result = RootShell.run(command, 20)
                if (result.exitCode == 0 && result.output.contains(mac, true)) {
                    Log.i(TAG, "Saved and applied MAC from ADB: $mac")
                } else {
                    Log.e(TAG, "MAC saved but apply was not verified: " + result.output)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Remote MAC command failed", e)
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

    companion object {
        const val ACTION_SET_MAC = "tw.com.huangyi.mactool.SET_MAC"
        const val EXTRA_MAC = "mac"
        private const val TAG = "HYMacRemote"
    }
}