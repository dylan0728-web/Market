package tw.com.huangyi.mactool

import android.app.Activity
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var macInput: EditText
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 28, 24, 24)
        }
        layout.addView(TextView(this).apply { text = "HY MAC 修改工具"; textSize = 24f }, matchWrap())
        macInput = EditText(this).apply {
            hint = "輸入 MAC，例如 02:11:22:33:44:55"
            isSingleLine = true
            textSize = 18f
            setText(prefs.getString(KEY_MAC, "02:11:22:33:44:55"))
        }
        layout.addView(macInput, matchWrap())
        layout.addView(button("測試 Root 權限") { rootTest() }, matchWrap())
        layout.addView(button("修改並保存 MAC") { applyAndSave() }, matchWrap())
        layout.addView(button("讀取目前 MAC") { readMac() }, matchWrap())
        status = TextView(this).apply { text = "網路介面：eth0"; textSize = 15f }
        layout.addView(status, matchWrap())
        setContentView(ScrollView(this).apply { addView(layout) })
    }

    private fun matchWrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = 12 }
    private fun button(label: String, action: () -> Unit) = Button(this).apply { text = label; textSize = 16f; setOnClickListener { action() } }

    private fun rootTest() {
        status.text = "正在測試 Root..."
        Thread {
            val r = RootShell.run("id")
            runOnUiThread { status.text = (if (r.exitCode == 0 && r.output.contains("uid=0(root)")) "Root 測試成功\n" else "Root 測試失敗\n") + r.output }
        }.start()
    }

    private fun applyAndSave() {
        val mac = macInput.text.toString().trim().uppercase(Locale.US)
        if (!isValidMac(mac)) { status.text = "MAC 格式錯誤，請輸入有效的單播 MAC。"; return }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_MAC, mac).apply()
        status.text = "已保存設定，正在修改 eth0..."
        Thread {
            val command = "ip link set eth0 down && ip link set dev eth0 address $mac && ip link set eth0 up && ip link show eth0"
            val r = RootShell.run(command)
            runOnUiThread {
                status.text = (if (r.exitCode == 0 && r.output.contains(mac, true)) "修改成功，已保存供開機套用。\n" else "修改未確認成功；設定已保存。\n") + r.output
            }
        }.start()
    }

    private fun readMac() {
        status.text = "正在讀取 eth0..."
        Thread {
            val r = RootShell.run("ip link show eth0")
            runOnUiThread { status.text = r.output.ifBlank { "讀取失敗，exit=" + r.exitCode } }
        }.start()
    }

    private fun isValidMac(value: String): Boolean {
        if (!Regex("(?i)^([0-9A-F]{2}:){5}[0-9A-F]{2}$").matches(value)) return false
        val first = value.substring(0, 2).toInt(16)
        return (first and 1) == 0 && value != "00:00:00:00:00:00"
    }

    companion object {
        const val PREFS = "hy_mac_settings"
        const val KEY_MAC = "target_mac"
    }
}