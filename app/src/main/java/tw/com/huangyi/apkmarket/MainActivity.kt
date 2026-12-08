package tw.com.huangyi.apkmarket

import android.content.pm.PackageManager
import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.provider.Settings
import android.util.Base64
import android.view.KeyEvent
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.SslErrorHandler
import android.net.http.SslError
import androidx.webkit.WebViewAssetLoader
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.NetworkInterface
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class MainActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var webViewAssetLoader: WebViewAssetLoader

    private val handler = Handler(Looper.getMainLooper())

    private var pendingInstallUri: Uri? = null
    private var pendingInstallFile: File? = null
    private var pendingInstallCheck = false

    private data class PendingApkInstall(
        val key: String,
        var uri: Uri? = null,
        var apkFile: File? = null,
        var ready: Boolean = false
    )

    private val installQueue = java.util.ArrayDeque<PendingApkInstall>()
    private var installInProgress = false

    private val activeDownloads = mutableSetOf<String>()

    @Volatile
    private var marketUpdateCheckStarted = false

    @Volatile
    private var marketUpdateDownloading = false

    @Volatile
    private var authorized = false

    @Volatile
    private var specialAuthorized = false

    @Volatile
    private var specialAccessLevel = ""

    @Volatile
    private var authorizationDeviceMac = ""

    @Volatile
    private var authorizationErrorMessage = "尚未取得授權檢查結果"

    private val prefs by lazy {
        getSharedPreferences("apk_market_packages", Context.MODE_PRIVATE)
    }

    companion object {
        private const val MARKET_URL =
            "https://appassets.androidplatform.net/assets/index.html"

        private const val MEGA_AUTH_FOLDER_URL =
            "https://mega.nz/folder/0lFhiRBT#QKMgWwfILTnEDGAqgxG8IQ"

        private const val AUTH_ERROR =
            "此機器MAC授權到期或是未授權"

        private const val MARKET_UPDATE_API =
            "https://api.github.com/repos/dylan0728-web/Market/releases/tags/market-update"

        private const val MARKET_UPDATE_PREFIX =
            "https://github.com/dylan0728-web/Market/releases/download/"

        private const val MARKET_UPDATE_ASSET =
            "HY.apk"

        private const val MARKET_UPDATE_FILE =
            "HY應用市場.apk"

        private const val ACTION_UNINSTALL_RESULT =
            "tw.com.huangyi.apkmarket.UNINSTALL_RESULT"

        private const val ACTION_INSTALL_RESULT =
            "tw.com.huangyi.apkmarket.INSTALL_RESULT"
    }

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(120, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    // Android 5.1 相容：保留系統 CA，額外補入官方 ISRG Root X1，修正 GitHub Release CDN 的舊系統信任鏈缺漏。
    // 系統信任失敗時才嘗試 X1 根憑證；OkHttp 預設 HostnameVerifier 不變，不接受任意憑證。
    private val downloadHttpClient by lazy {
        val systemFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        systemFactory.init(null as KeyStore?)
        val systemTrust = systemFactory.trustManagers
            .filterIsInstance<X509TrustManager>()
            .firstOrNull() ?: throw IllegalStateException("找不到系統 X509 信任管理器")

        val rootCertificate = assets.open("certs/isrgrootx1.pem").use { input ->
            CertificateFactory.getInstance("X.509").generateCertificate(input) as X509Certificate
        }
        val legacyStore = KeyStore.getInstance(KeyStore.getDefaultType())
        legacyStore.load(null, null)
        legacyStore.setCertificateEntry("isrg-root-x1", rootCertificate)

        val legacyFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        legacyFactory.init(legacyStore)
        val legacyTrust = legacyFactory.trustManagers
            .filterIsInstance<X509TrustManager>()
            .firstOrNull() ?: throw IllegalStateException("無法載入 ISRG Root X1")

        val combinedTrust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {
                systemTrust.checkClientTrusted(chain, authType)
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                try {
                    systemTrust.checkServerTrusted(chain, authType)
                } catch (systemError: CertificateException) {
                    legacyTrust.checkServerTrusted(chain, authType)
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> =
                (systemTrust.acceptedIssuers.asList() + legacyTrust.acceptedIssuers.asList())
                    .distinctBy { it.subjectX500Principal.name }
                    .toTypedArray()
        }

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf<TrustManager>(combinedTrust), null)

        OkHttpClient.Builder()
            .connectTimeout(60, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .sslSocketFactory(sslContext.socketFactory, combinedTrust)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val authorizationHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(false)
            .build()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Isolated 9MAX no-DUMP diagnostic build: never invokes dumpsys or cloud authorization.
        if (BuildConfig.HY_TEST_BUILD) {
            showNoDumpMacDiagnostic()
            return
        }

        handleUninstallResult(intent)
        handleInstallResult(intent)

        authorized = false
        specialAuthorized = false
        specialAccessLevel = ""
        authorizationDeviceMac = ""
        authorizationErrorMessage = "正在檢查授權"

        showAuthorizationLoading()
        checkCloudAuthorization()
    }

    // 開啟時只顯示深色背景，不顯示任何載入或授權文字
    private fun showAuthorizationLoading() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setBackgroundColor(0xFF101820.toInt())
        }

        setContentView(layout)
    }

    // 背景授權檢查，不顯示進度文字
    private fun updateAuthorizationLoading(message: String) {
        // 保留呼叫位置，避免影響原有授權檢查流程
    }

    private fun showAuthorizationDenied() {
        authorized = false
        specialAuthorized = false
        specialAccessLevel = ""

        val mac = authorizationDeviceMac.ifBlank {
            "無法讀取 MAC"
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setBackgroundColor(0xFF101820.toInt())
            setPadding(30, 30, 30, 30)
        }

        val title = TextView(this).apply {
            text = "此機器Mac未授權"
            textSize = 32f
            setTextColor(0xFFFF3333.toInt())
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = android.view.Gravity.CENTER
            setPadding(10, 10, 10, 25)
        }

        val detail = TextView(this).apply {
            text = "機器Mac：$mac"
            textSize = 26f
            setTextColor(0xFFFFFFFF.toInt())
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = android.view.Gravity.CENTER
            setPadding(10, 10, 10, 15)
        }

        layout.addView(title)
        layout.addView(detail)

        setContentView(layout)
    }

    // Isolated diagnostic: test Ethernet MAC APIs without DUMP permission or dumpsys.
    private fun showNoDumpMacDiagnostic() {
        val lines = mutableListOf<String>()
        lines += "HY 9MAX 免 DUMP MAC 診斷"
        lines += "不呼叫 dumpsys；不讀取 WLAN。"
        lines += ""

        // Android Ethernet system service: ask the framework which Ethernet ports it manages.
        try {
            val service = getSystemService("ethernet")
            if (service == null) {
                lines += "【EthernetManager】system service = null"
            } else {
                lines += "【EthernetManager】class = ${service.javaClass.name}"
                try {
                    val hasMacGetter = service.javaClass.methods.any {
                        it.name.contains("mac", true) || it.name.contains("hardwareAddress", true)
                    }
                    lines += "【EthernetManager】MAC getter = " + if (hasMacGetter) "有" else "沒有"
                } catch (e: Throwable) {
                    lines += "【EthernetManager methods】${e.javaClass.simpleName}: ${e.message}"
                }
                try {
                    val method = service.javaClass.getMethod("getAvailableInterfaces")
                    val result = method.invoke(service) as? Array<*>
                    lines += "【EthernetManager】getAvailableInterfaces = ${result?.joinToString() ?: "null"}"
                } catch (e: Throwable) {
                    val cause = e.cause ?: e
                    lines += "【EthernetManager】getAvailableInterfaces = ${cause.javaClass.simpleName}: ${cause.message}"
                }
                // Probe the framework configuration object; this should contain IP config, not a hardware MAC.
                try {
                    val method = service.javaClass.getMethod("getConfiguration", String::class.java)
                    val config = method.invoke(service, "eth0")
                    lines += "【EthernetManager getConfiguration】class = ${config?.javaClass?.name ?: "null"}"
                    lines += "【EthernetManager getConfiguration】value = ${config?.toString() ?: "null"}"
                } catch (e: Throwable) {
                    val cause = e.cause ?: e
                    lines += "【EthernetManager getConfiguration】${cause.javaClass.simpleName}: ${cause.message}"
                }
                // Search read-only Android system properties for Ethernet MAC identifiers.
                try {
                    val process = ProcessBuilder("/system/bin/getprop").redirectErrorStream(true).start()
                    val output = process.inputStream.bufferedReader().use { it.readLines() }
                    process.waitFor()
                    val matches = output.filter {
                        Regex("""(?i)mac|ethernet|\beth[0-9]*\b|gmac|hwaddr""").containsMatchIn(it)
                    }
                    lines += "【系統屬性】符合 MAC/Ethernet 關鍵字：${matches.size}"
                    if (matches.isEmpty()) lines += "（沒有相關屬性）" else lines.addAll(matches.take(8))
                } catch (e: Throwable) {
                    lines += "【系統屬性】${e.javaClass.simpleName}: ${e.message}"
                }
                // Inspect Binder service names for vendor Ethernet/MAC services; no dumpsys is invoked.
                try {
                    val process = ProcessBuilder("/system/bin/service", "list")
                        .redirectErrorStream(true).start()
                    val output = process.inputStream.bufferedReader().use { it.readLines() }
                    process.waitFor()
                    val matches = output.filter {
                        Regex("""(?i)ethernet|\\bmac\\b|gmac|amlogic|vendor.*net|net.*vendor""")
                            .containsMatchIn(it)
                    }
                    lines += "【Binder服務】符合 Ethernet/MAC/Vendor：${matches.size}"
                    if (matches.isEmpty()) lines += "（沒有額外相關服務）" else lines.addAll(matches.take(10))
                } catch (e: Throwable) {
                    lines += "【Binder服務】${e.javaClass.simpleName}: ${e.message}"
                }

                // Check likely read-only Device Tree / driver MAC attributes without touching WLAN.
                val macPaths = listOf(
                    "/sys/class/net/eth0/perm_address",
                    "/sys/firmware/devicetree/base/soc/ethernet@fdc00000/mac-address",
                    "/sys/firmware/devicetree/base/soc/ethernet@fdc00000/local-mac-address",
                    "/sys/firmware/devicetree/base/ethernet@fdc00000/mac-address",
                    "/sys/firmware/devicetree/base/ethernet@fdc00000/local-mac-address",
                    "/proc/device-tree/soc/ethernet@fdc00000/mac-address",
                    "/proc/device-tree/soc/ethernet@fdc00000/local-mac-address",
                    "/proc/device-tree/ethernet@fdc00000/mac-address",
                    "/proc/device-tree/ethernet@fdc00000/local-mac-address"
                )
                lines += "【Device Tree / Driver MAC 路徑】"
                for (path in macPaths) {
                    try {
                        val file = File(path)
                        if (!file.exists()) {
                            lines += "${path} = 不存在"
                        } else {
                            val bytes = file.readBytes()
                            val value = if (bytes.size == 6) {
                                bytes.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
                            } else {
                                bytes.toString(Charsets.US_ASCII).trim().trim('\u0000')
                            }
                            lines += "${path} = ${value}"
                        }
                    } catch (e: Throwable) {
                        lines += "${path} = ${e.javaClass.simpleName}: ${e.message}"
                    }
                }

                try {
                    val method = service.javaClass.getMethod("isAvailable", String::class.java)
                    lines += "【EthernetManager】isAvailable(eth0) = ${method.invoke(service, "eth0")}"
                } catch (e: Throwable) {
                    val cause = e.cause ?: e
                    lines += "【EthernetManager】isAvailable = ${cause.javaClass.simpleName}: ${cause.message}"
                }
            }
        } catch (e: Throwable) {
            lines += "【EthernetManager】${e.javaClass.simpleName}: ${e.message}"
        }
        lines += ""

        try {
            val names = File("/sys/class/net").list()?.toList().orEmpty()
                .filter { it.startsWith("eth") || it.startsWith("en") }
            lines += "【sysfs】介面：${names.joinToString().ifBlank { "(無)" }}"
            for (name in names) {
                try {
                    lines += "$name/address = ${File("/sys/class/net/$name/address").readText().trim()}"
                } catch (e: Exception) {
                    lines += "$name/address = ${e.javaClass.simpleName}: ${e.message}"
                }
            }
        } catch (e: Exception) {
            lines += "sysfs 清單 = ${e.javaClass.simpleName}: ${e.message}"
        }
        lines += ""

        try {
            val all = NetworkInterface.getNetworkInterfaces()
            if (all == null) {
                lines += "【NetworkInterface】介面清單 = null"
            } else {
                var found = false
                while (all.hasMoreElements()) {
                    val item = all.nextElement()
                    val name = item.name.lowercase(Locale.ROOT)
                    if (!name.startsWith("eth") && !name.startsWith("en")) continue
                    found = true
                    try {
                        val bytes = item.hardwareAddress
                        val mac = bytes?.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
                        lines += "【NetworkInterface】$name = ${mac ?: "null"}"
                    } catch (e: Exception) {
                        lines += "【NetworkInterface】$name = ${e.javaClass.simpleName}: ${e.message}"
                    }
                }
                if (!found) lines += "【NetworkInterface】未列出 Ethernet 介面"
            }
        } catch (e: Exception) {
            lines += "【NetworkInterface】${e.javaClass.simpleName}: ${e.message}"
        }
        lines += ""

        // Direct lookup is limited to eth0; never enumerate or query WLAN interfaces.
        try {
            val ethernet = NetworkInterface.getByName("eth0")
            if (ethernet == null) {
                lines += "【Java getByName(eth0)】null"
            } else {
                lines += "【Java getByName(eth0)】找到介面"
                lines += "【Java eth0 isUp】${runCatching { ethernet.isUp }.fold({ it.toString() }, { "ERR:${it.javaClass.simpleName}:${it.message}" })}"
                try {
                    val bytes = ethernet.hardwareAddress
                    lines += "【Java eth0 hardwareAddress】${bytes?.joinToString(":") { "%02X".format(it.toInt() and 0xFF) } ?: "null"}"
                } catch (e: Throwable) {
                    lines += "【Java eth0 hardwareAddress】${e.javaClass.simpleName}: ${e.message}"
                }
            }
        } catch (e: Throwable) {
            lines += "【Java getByName(eth0)】${e.javaClass.simpleName}: ${e.message}"
        }

        try {
            System.loadLibrary("hy_mac")
            lines += "【JNI ioctl】${nativeReadEthernetMac() ?: "null"}"
        } catch (e: Throwable) {
            lines += "【JNI ioctl】${e.javaClass.simpleName}: ${e.message}"
        }

        // Persist the entire diagnostic in app-specific external storage for ADB pull.
        val report = lines.joinToString("\\n") + "\\n"
        try {
            val reportFile = File(getExternalFilesDir(null) ?: filesDir, "hy_mac_diagnostic.txt")
            reportFile.writeText(report, Charsets.UTF_8)
            lines += ""
            lines += "【診斷檔案】已寫入：${reportFile.absolutePath}"
        } catch (e: Throwable) {
            lines += "【診斷檔案】寫入失敗：${e.javaClass.simpleName}: ${e.message}"
        }

        // Keep the complete result visible on TV screens without requiring remote scrolling.
        val view = TextView(this).apply {
            text = lines.joinToString("\n")
            textSize = 13f
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0xFF101820.toInt())
            setPadding(14, 10, 14, 10)
            setLineSpacing(0f, 0.92f)
            setTextIsSelectable(true)
        }
        setContentView(android.widget.ScrollView(this).apply {
            isFillViewport = true
            isFocusable = true
            isFocusableInTouchMode = true
            addView(view)
        })
    }

    // =====================================================
    // 雲端授權檢查
    // =====================================================

    private fun checkCloudAuthorization() {
        Thread {
            try {
                authorizationErrorMessage = "正在讀取機器 MAC"

                val deviceMac = readHardwareMac()
                authorizationDeviceMac = deviceMac

                if (deviceMac.isBlank()) {
                    val readDiagnostic = authorizationErrorMessage
                    throw Exception("無法讀取機器 MAC；$readDiagnostic")
                }

                authorizationErrorMessage = "正在連線 MEGA 下載授權檔"

                val authorizationText = downloadMegaAuthorizationText()

                if (authorizationText.isBlank()) {
                    throw Exception("MEGA 授權檔內容為空")
                }

                authorizationErrorMessage = "授權檔已下載，正在比對 MAC 與期限"

                val result = verifyAuthorization(
                    authorizationText,
                    deviceMac
                )

                if (!result.first) {
                    throw Exception(
                        authorizationErrorMessage.ifBlank {
                            "授權檔已成功讀取，但找不到符合的有效授權。"
                        }
                    )
                }

                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread

                    authorized = true
                    specialAccessLevel = result.second
                    specialAuthorized = specialAccessLevel.isNotBlank()
                    authorizationErrorMessage = ""
                    showMarket()
                }

            } catch (e: Exception) {
                authorized = false
                specialAuthorized = false
                specialAccessLevel = ""
                authorizationErrorMessage = e.message ?: "未知授權錯誤"

                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        showAuthorizationDenied()
                    }
                }
            }
        }.start()
    }

    // =====================================================
    // MEGA 公開資料夾：尋找並下載最新 USER.txt
    // =====================================================

    private fun downloadMegaAuthorizationText(): String {
        val linkParts = MEGA_AUTH_FOLDER_URL
            .substringAfter("/folder/", "")
            .split("#", limit = 2)

        if (linkParts.size != 2 || linkParts[0].isBlank()) {
            throw Exception("MEGA 權限資料夾連結格式錯誤")
        }

        val folderHandle = linkParts[0].trim()
        val folderKey = decodeMegaBase64(linkParts[1].trim())

        if (folderKey.size != 16) {
            throw Exception("MEGA 資料夾金鑰格式錯誤")
        }

        val mediaType = "application/json; charset=utf-8".toMediaType()
        val listApiUrl = "https://g.api.mega.co.nz/cs?id=${System.currentTimeMillis()}&n=$folderHandle"

        val listCommand = JSONArray().put(
            JSONObject().put("a", "f").put("c", 1).put("r", 1).put("ca", 1)
        )

        val listRequest = Request.Builder()
            .url(listApiUrl)
            .header("Cache-Control", "no-cache, no-store")
            .header("Pragma", "no-cache")
            .header("User-Agent", "HY-App-Market-Authorization/1.0")
            .post(listCommand.toString().toRequestBody(mediaType))
            .build()

        val nodes = authorizationHttpClient.newCall(listRequest).execute().use { response ->
            if (!response.isSuccessful) {
                throw Exception("MEGA 權限資料夾讀取失敗，HTTP ${response.code}")
            }

            val body = response.body?.string()
                ?: throw Exception("MEGA 權限資料夾沒有回應")

            val result = try {
                JSONArray(body)
            } catch (e: Exception) {
                throw Exception("MEGA 資料夾清單格式錯誤：${e.message}")
            }

            val first = result.opt(0)

            if (first is Number) {
                throw Exception("MEGA 資料夾讀取錯誤，代碼：${first.toInt()}")
            }

            val root = result.optJSONObject(0)
                ?: throw Exception("MEGA 沒有回傳權限資料夾內容")

            root.optJSONArray("f")
                ?: throw Exception("MEGA 權限資料夾檔案清單不存在")
        }

        var userNode: JSONObject? = null
        var userNodeKey: ByteArray? = null
        var newestUserTimestamp = Long.MIN_VALUE

        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            if (node.optInt("t", -1) != 0) continue

            val encryptedAttributes = node.optString("a", "")
            val compoundKey = node.optString("k", "")

            if (encryptedAttributes.isBlank() || compoundKey.isBlank()) continue

            val encryptedNodeKey = try {
                decodeMegaBase64(compoundKey.substringAfterLast(":", compoundKey))
            } catch (e: Exception) {
                continue
            }

            val decryptedNodeKey = try {
                val cipher = Cipher.getInstance("AES/ECB/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    SecretKeySpec(folderKey, "AES")
                )
                cipher.doFinal(encryptedNodeKey)
            } catch (e: Exception) {
                continue
            }

            if (decryptedNodeKey.size != 32) continue

            val words = ByteBuffer.wrap(decryptedNodeKey).order(ByteOrder.BIG_ENDIAN)
            val keyWords = IntArray(8) { words.int }

            val fileAesKey = ByteBuffer.allocate(16)
                .order(ByteOrder.BIG_ENDIAN)
                .putInt(keyWords[0] xor keyWords[4])
                .putInt(keyWords[1] xor keyWords[5])
                .putInt(keyWords[2] xor keyWords[6])
                .putInt(keyWords[3] xor keyWords[7])
                .array()

            val attributes = try {
                val encrypted = decodeMegaBase64(encryptedAttributes)
                if (encrypted.isEmpty() || encrypted.size % 16 != 0) continue

                val cipher = Cipher.getInstance("AES/CBC/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    SecretKeySpec(fileAesKey, "AES"),
                    IvParameterSpec(ByteArray(16))
                )

                String(cipher.doFinal(encrypted), StandardCharsets.UTF_8)
            } catch (e: Exception) {
                continue
            }

            if (!attributes.startsWith("MEGA")) continue

            val fileName = try {
                JSONObject(attributes.substring(4).trimEnd('\u0000'))
                    .optString("n", "")
            } catch (e: Exception) {
                ""
            }

            if (fileName.equals("USER.txt", ignoreCase = true)) {
                val nodeTimestamp = node.optLong("ts", 0L)

                if (userNode == null || nodeTimestamp > newestUserTimestamp) {
                    userNode = node
                    userNodeKey = decryptedNodeKey
                    newestUserTimestamp = nodeTimestamp
                }
            }
        }

        val targetNode = userNode
            ?: throw Exception("MEGA 權限資料夾內找不到 USER.txt")

        val nodeKey = userNodeKey
            ?: throw Exception("USER.txt 金鑰不存在，無法解密")

        val nodeHandle = targetNode.optString("h", "")

        if (nodeHandle.isBlank()) {
            throw Exception("USER.txt 節點代碼不存在")
        }

        val downloadCommand = JSONArray().put(
            JSONObject().put("a", "g").put("g", 1).put("n", nodeHandle)
        )

        val downloadApiUrl = "https://g.api.mega.co.nz/cs?id=${System.currentTimeMillis()}&n=$folderHandle"

        val downloadApiRequest = Request.Builder()
            .url(downloadApiUrl)
            .header("Cache-Control", "no-cache, no-store")
            .header("Pragma", "no-cache")
            .header("User-Agent", "HY-App-Market-Authorization/1.0")
            .post(downloadCommand.toString().toRequestBody(mediaType))
            .build()

        val downloadInfo = authorizationHttpClient.newCall(downloadApiRequest).execute().use { response ->
            if (!response.isSuccessful) {
                throw Exception("MEGA USER.txt 下載資訊取得失敗，HTTP ${response.code}")
            }

            val body = response.body?.string()
                ?: throw Exception("MEGA USER.txt 下載資訊沒有回應")

            val array = try {
                JSONArray(body)
            } catch (e: Exception) {
                throw Exception("MEGA USER.txt 下載資訊格式錯誤：${e.message}")
            }

            val item = array.optJSONObject(0)
                ?: throw Exception("MEGA USER.txt 不存在或無法存取")

            val url = item.optString("g", "")
            val size = item.optLong("s", -1L)

            if (url.isBlank() || size < 0) {
                throw Exception("MEGA USER.txt 下載網址或檔案大小無效")
            }

            Pair(url, size)
        }

        val secureUrl = if (downloadInfo.first.startsWith("http://", true)) {
            downloadInfo.first.replaceFirst(
                Regex("^http://", RegexOption.IGNORE_CASE),
                "https://"
            )
        } else {
            downloadInfo.first
        }

        val fileRequest = Request.Builder()
            .url(secureUrl)
            .header("Cache-Control", "no-cache, no-store")
            .header("Pragma", "no-cache")
            .header("User-Agent", "HY-App-Market-Authorization/1.0")
            .get()
            .build()

        val encryptedData = authorizationHttpClient.newCall(fileRequest).execute().use { response ->
            if (!response.isSuccessful) {
                throw Exception("MEGA USER.txt 下載失敗，HTTP ${response.code}")
            }

            response.body?.bytes()
                ?: throw Exception("MEGA USER.txt 內容為空")
        }

        if (encryptedData.size.toLong() != downloadInfo.second) {
            throw Exception(
                "MEGA USER.txt 檔案大小不符，預期 ${downloadInfo.second} bytes，實際 ${encryptedData.size} bytes"
            )
        }

        val words = ByteBuffer.wrap(nodeKey).order(ByteOrder.BIG_ENDIAN)
        val keyWords = IntArray(8) { words.int }

        val aesKey = ByteBuffer.allocate(16)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(keyWords[0] xor keyWords[4])
            .putInt(keyWords[1] xor keyWords[5])
            .putInt(keyWords[2] xor keyWords[6])
            .putInt(keyWords[3] xor keyWords[7])
            .array()

        val iv = ByteBuffer.allocate(16)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(keyWords[4])
            .putInt(keyWords[5])
            .putLong(0L)
            .array()

        val contentCipher = Cipher.getInstance("AES/CTR/NoPadding")
        contentCipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(aesKey, "AES"),
            IvParameterSpec(iv)
        )

        val plainBytes = try {
            contentCipher.doFinal(encryptedData)
        } catch (e: Exception) {
            throw Exception("MEGA USER.txt 內容解密失敗：${e.message}")
        }

        return String(plainBytes, StandardCharsets.UTF_8)
    }

    private fun decodeMegaBase64(value: String): ByteArray {
        return try {
            Base64.decode(
                value,
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
            )
        } catch (e: Exception) {
            throw Exception("MEGA 金鑰或資料解碼失敗：${e.message}")
        }
    }

    // =====================================================
    // 授權比對：第三欄支援空白、S、SSS
    // =====================================================

    private fun verifyAuthorization(
        content: String,
        deviceMac: String
    ): Pair<Boolean, String> {

        val normalizedDeviceMac = normalizeMacAddress(deviceMac)

        if (normalizedDeviceMac.isBlank()) {
            authorizationErrorMessage =
                "機器 MAC 標準化失敗。\n原始 MAC：${deviceMac.take(80)}"
            return Pair(false, "")
        }

        val cleanContent = cleanAuthorizationText(content)

        if (cleanContent.isBlank()) {
            authorizationErrorMessage = "授權檔解密後內容為空。"
            return Pair(false, "")
        }

        var foundAuthorization = false
        var foundSpecialLevel = ""
        var matchingMacFound = false
        var matchingMacDateError = ""
        var matchingMacExpired = ""

        val diagnosticRows = mutableListOf<String>()
        val lines = cleanContent.lineSequence().toList()

        for ((index, line) in lines.withIndex()) {
            val row = cleanAuthorizationText(line).trim()
            if (row.isBlank()) continue

            val columns = row.split(",")

            if (columns.size < 2) {
                if (diagnosticRows.size < 4) {
                    diagnosticRows.add(
                        "第 ${index + 1} 行：欄位不足，內容=${row.take(100)}"
                    )
                }
                continue
            }

            val dateText = cleanAuthorizationText(columns[0]).trim()
            val rawMac = cleanAuthorizationText(columns[1]).trim()
            val macText = normalizeMacAddress(rawMac)

            if (macText.isBlank()) {
                if (diagnosticRows.size < 4) {
                    diagnosticRows.add(
                        "第 ${index + 1} 行：MAC 格式無效，原始 MAC=${rawMac.take(60)}"
                    )
                }
                continue
            }

            if (macText != normalizedDeviceMac) {
                if (diagnosticRows.size < 4) {
                    diagnosticRows.add(
                        "第 ${index + 1} 行：MAC 不相符，授權 MAC=$macText，機器 MAC=$normalizedDeviceMac"
                    )
                }
                continue
            }

            matchingMacFound = true

            if (!dateText.matches(Regex("\\d{4}/\\d{2}/\\d{2}"))) {
                matchingMacDateError =
                    "MAC 已相符，但日期格式錯誤：[$dateText]"
                continue
            }

            val dateParts = dateText.split("/")
            val year = dateParts[0].toIntOrNull()
            val month = dateParts[1].toIntOrNull()
            val day = dateParts[2].toIntOrNull()

            if (year == null || month == null || day == null) {
                matchingMacDateError =
                    "MAC 已相符，但日期無法轉換成數字：[$dateText]"
                continue
            }

            val expiryCalendar = Calendar.getInstance().apply {
                isLenient = false
                clear()
                set(year, month - 1, day, 0, 0, 0)
                set(Calendar.MILLISECOND, 0)
            }

            try {
                expiryCalendar.timeInMillis
            } catch (e: Exception) {
                matchingMacDateError =
                    "MAC 已相符，但日期不是有效日曆日期：[$dateText]"
                continue
            }

            expiryCalendar.add(Calendar.DAY_OF_MONTH, 1)

            if (!Calendar.getInstance().before(expiryCalendar)) {
                matchingMacExpired = "MAC 已相符，但授權已到期：$dateText"
                continue
            }

            foundAuthorization = true

            val flag = if (columns.size >= 3) {
                cleanAuthorizationText(columns[2]).trim().uppercase(Locale.ROOT)
            } else {
                ""
            }

            when (flag) {
                "SSS" -> foundSpecialLevel = "SSS"
                "S" -> {
                    if (foundSpecialLevel != "SSS") {
                        foundSpecialLevel = "S"
                    }
                }
            }
        }

        if (foundAuthorization) {
            authorizationErrorMessage = ""
        } else {
            authorizationErrorMessage = buildString {
                append("授權檔已成功下載及解密。")
                append("\n目前機器 MAC：$normalizedDeviceMac")

                if (!matchingMacFound) {
                    append("\n\n診斷結果：找不到相同 MAC。")
                    append("\n以下是實際讀取的授權資料：")

                    if (diagnosticRows.isEmpty()) {
                        append("\n授權檔沒有可解析的資料列。")
                    } else {
                        diagnosticRows.forEach {
                            append("\n")
                            append(it)
                        }
                    }
                } else if (matchingMacDateError.isNotBlank()) {
                    append("\n\n診斷結果：")
                    append(matchingMacDateError)
                } else if (matchingMacExpired.isNotBlank()) {
                    append("\n\n診斷結果：")
                    append(matchingMacExpired)
                } else {
                    append("\n\nMAC 已找到，但沒有通過日期及授權條件。")
                    append("\n請檢查授權資料每一欄是否正確。")
                }

                append("\n\n授權資料行數：${lines.size}")
            }
        }

        return Pair(foundAuthorization, foundSpecialLevel)
    }

    private fun cleanAuthorizationText(value: String): String {
        return value
            .replace("\uFEFF", "")
            .replace("\u200B", "")
            .replace("\u200C", "")
            .replace("\u200D", "")
            .replace("\u2060", "")
            .replace("\u0000", "")
            .replace("\u00A0", " ")
            .replace("\u3000", " ")
    }

    // =====================================================
    // MAC 讀取及標準化
    // =====================================================

    private fun normalizeMacAddress(value: String): String {
        val cleaned = cleanAuthorizationText(value)
            .trim()
            .uppercase(Locale.ROOT)

        val macBuilder = StringBuilder(12)

        for (char in cleaned) {
            when {
                char in '0'..'9' || char in 'A'..'F' -> macBuilder.append(char)
                char == ':' || char == '-' || char == '.' || char.isWhitespace() -> Unit
                else -> return ""
            }
        }

        val mac = macBuilder.toString()

        if (mac.length != 12) return ""
        if (!mac.matches(Regex("[0-9A-F]{12}"))) return ""
        if (mac == "000000000000") return ""
        if (mac == "020000000000") return ""

        return mac
    }

    // 9MAX 專用測試：只允許讀取 Ethernet eth* 介面，絕不退回 WLAN MAC。
    // Native ioctl fallback: read Ethernet hardware address directly from kernel.
    private external fun nativeReadEthernetMac(): String?

    private fun readHardwareMac(): String {
        val diagnostics = mutableListOf<String>()

        // 9MAX Android 14：使用可由 ADB 授予的 DUMP 權限讀取 EthernetTracker。
        // 僅解析 eth0 的 hwAddress，絕不使用 WLAN。
        try {
            val process = ProcessBuilder("/system/bin/dumpsys", "ethernet")
                .redirectErrorStream(true)
                .start()
            val dumpText = process.inputStream.bufferedReader().use { it.readText() }
            process.waitFor()
            val match = Regex("""(?s)eth0:EthernetNetworkFactory.*?hwAddress:\s*([0-9A-Fa-f:.-]{12,17})""", RegexOption.IGNORE_CASE)
                .find(dumpText)
            val dumpMac = normalizeMacAddress(match?.groupValues?.get(1).orEmpty())
            if (dumpMac.isNotBlank()) {
                authorizationErrorMessage = "已由 Android Ethernet 系統服務取得 eth0 MAC"
                return dumpMac
            }
            diagnostics.add("dumpsys ethernet 未取得 eth0 hwAddress")
        } catch (e: Exception) {
            diagnostics.add("dumpsys ethernet 讀取失敗：${e.javaClass.simpleName}")
        }
        // 先直接讀取 Ethernet sysfs；只接受 eth* / en*，絕不使用 WLAN MAC。
        val sysNet = File("/sys/class/net")
        val sysInterfaces = try {
            sysNet.listFiles()?.map { it.name } ?: emptyList()
        } catch (e: Exception) {
            diagnostics.add("sysfs 網卡清單讀取失敗：${e.javaClass.simpleName}")
            emptyList()
        }
        val ethernetNames = (listOf("eth0") + sysInterfaces)
            .distinct()
            .filter {
                val name = it.lowercase(Locale.ROOT)
                name.startsWith("eth") || name.startsWith("en")
            }

        if (ethernetNames.isEmpty()) {
            diagnostics.add("sysfs 未列出 eth*/en* 網卡")
        }

        for (name in ethernetNames) {
            try {
                val addressFile = File("/sys/class/net/$name/address")
                val raw = addressFile.readText().trim()
                val mac = normalizeMacAddress(raw)
                if (mac.isNotBlank()) {
                    authorizationErrorMessage = "已由 /sys/class/net/$name/address 取得 Ethernet MAC"
                    return mac
                }
                diagnostics.add("$name/address 內容不是有效 MAC")
            } catch (e: Exception) {
                diagnostics.add("$name/address 讀取失敗：${e.javaClass.simpleName}")
            }
        }

        // sysfs 不可讀時，再嘗試 Android NetworkInterface API。
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()
        } catch (e: Exception) {
            diagnostics.add("NetworkInterface 查詢失敗：${e.javaClass.simpleName}")
            null
        }

        if (interfaces == null) {
            diagnostics.add("Android 未回傳網路介面清單")
        } else {
            val ethernet = mutableListOf<NetworkInterface>()
            while (interfaces.hasMoreElements()) {
                val item = interfaces.nextElement()
                val name = item.name.lowercase(Locale.ROOT)
                if (name.startsWith("eth") || name.startsWith("en")) {
                    ethernet.add(item)
                }
            }

            if (ethernet.isEmpty()) {
                diagnostics.add("NetworkInterface 未列出 eth*/en* 介面")
            }

            for (networkInterface in ethernet.sortedBy { it.name }) {
                try {
                    val hardwareAddress = networkInterface.hardwareAddress
                    if (hardwareAddress == null) {
                        diagnostics.add("${networkInterface.name} hardwareAddress=null")
                        continue
                    }

                    val rawMac = hardwareAddress.joinToString("") {
                        "%02X".format(it.toInt() and 0xFF)
                    }
                    val mac = normalizeMacAddress(rawMac)
                    if (mac.isNotBlank()) {
                        authorizationErrorMessage = "已由 NetworkInterface ${networkInterface.name} 取得 Ethernet MAC"
                        return mac
                    }
                    diagnostics.add("${networkInterface.name} 回傳的 MAC 格式無效")
                } catch (e: Exception) {
                    diagnostics.add("${networkInterface.name} 讀取失敗：${e.javaClass.simpleName}")
                }
            }
        }

        // Native ioctl：先查 eth0，再由核心介面清單尋找 eth*/en*，絕不查 WLAN。
        try {
            System.loadLibrary("hy_mac")
            val nativeRaw = nativeReadEthernetMac().orEmpty()
            val nativeMac = normalizeMacAddress(nativeRaw)
            if (nativeMac.isNotBlank()) {
                authorizationErrorMessage = "已由 Linux ioctl 取得 Ethernet MAC"
                return nativeMac
            }
            if (nativeRaw.startsWith("ERR:")) {
                diagnostics.add("Linux ioctl：${nativeRaw.removePrefix("ERR:")}")
            } else {
                diagnostics.add("Linux ioctl 未取得有效 Ethernet MAC")
            }
        } catch (e: UnsatisfiedLinkError) {
            diagnostics.add("Native MAC 模組載入失敗：${e.javaClass.simpleName}")
        } catch (e: Exception) {
            diagnostics.add("Linux ioctl 讀取失敗：${e.javaClass.simpleName}")
        }

        // 部分 Amlogic 韌體會把有線 MAC 放在明確標示 eth/ethernet 的系統屬性。
        // 只接受屬性名稱同時含 Ethernet 介面字樣與 MAC/address 字樣的項目。
        try {
            val process = ProcessBuilder("/system/bin/getprop").redirectErrorStream(true).start()
            val propertyText = process.inputStream.bufferedReader().use { it.readText() }
            process.waitFor()
            val propertyLines = propertyText.lineSequence()
            for (line in propertyLines) {
                val match = Regex("""^\[([^]]+)]\s*:\s*\[([^]]*)]$""").find(line.trim()) ?: continue
                val key = match.groupValues[1].lowercase(Locale.ROOT)
                val value = match.groupValues[2].trim()
                val ethernetKey = key.contains("eth") || key.contains("ethernet") || key.contains("gmac")
                val macKey = key.contains("mac") || key.contains("hwaddr") || key.contains("address")
                if (!ethernetKey || !macKey || value.isBlank()) continue
                val propertyMac = normalizeMacAddress(value)
                if (propertyMac.isNotBlank()) {
                    authorizationErrorMessage = "已由 Ethernet 系統屬性 $key 取得 MAC"
                    return propertyMac
                }
            }
            diagnostics.add("getprop 未找到明確標示 Ethernet 的 MAC 屬性")
        } catch (e: Exception) {
            diagnostics.add("Ethernet 系統屬性讀取失敗：${e.javaClass.simpleName}")
        }

        authorizationErrorMessage =
            "僅允許 Ethernet，未使用 WLAN。 " + diagnostics.joinToString("；")
        return ""
    }

    // =====================================================
    // 建立應用市場：不顯示載入文字，直接載入網頁
    // =====================================================

    private fun showMarket() {
        if (!authorized || normalizeMacAddress(authorizationDeviceMac).isBlank()) {
            authorized = false
            specialAuthorized = false
            specialAccessLevel = ""
            showAuthorizationDenied()
            return
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF101820.toInt())
        }

        webViewAssetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView = WebView(this)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.allowFileAccess = false

        webView.addJavascriptInterface(AndroidMarketBridge(), "AndroidMarket")
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                val localResponse = webViewAssetLoader.shouldInterceptRequest(request.url)
                if (localResponse != null) return localResponse

                // 舊版 WebView 可能不信任 GitHub Raw / jsDelivr 的 ISRG Root X1 鏈。
                // 改由具備系統 CA + 官方 ISRG Root X1 的 OkHttp 取得，仍保留主機名稱驗證。
                val requestHost = request.url.host.orEmpty()
                val requestPath = request.url.encodedPath.orEmpty()
                val isRawGitHub = requestHost == "raw.githubusercontent.com"
                val isManifestApi = requestHost == "api.github.com" &&
                    requestPath == "/repos/dylan0728-web/Market/contents/apps.json"
                val cdnPrefix = "/gh/dylan0728-web/Market@main/"
                val isJsDelivr = requestHost == "cdn.jsdelivr.net" &&
                    requestPath.startsWith(cdnPrefix)
                if (request.url.scheme != "https" ||
                    (!isRawGitHub && !isManifestApi && !isJsDelivr)
                ) {
                    return null
                }

                if (!request.method.equals("GET", ignoreCase = true)) {
                    return WebResourceResponse(
                        "text/plain",
                        "UTF-8",
                        405,
                        "Method Not Allowed",
                        mapOf("Access-Control-Allow-Origin" to "*"),
                        ByteArrayInputStream(ByteArray(0))
                    )
                }

                return try {
                    val upstreamUrl = if (isJsDelivr) {
                        val assetPath = Uri.decode(
                            requestPath.substringAfter(cdnPrefix)
                        )
                        "https://raw.githubusercontent.com/dylan0728-web/Market/main/" +
                            Uri.encode(assetPath, "/")
                    } else {
                        request.url.toString()
                    }

                    val upstreamRequest = Request.Builder()
                        .url(upstreamUrl)
                        .get()
                        .header("User-Agent", "HY-App-Market")
                        .header(
                            "Accept",
                            if (isManifestApi || isJsDelivr) "application/vnd.github.raw+json"
                            else "application/json"
                        )
                        .header("Cache-Control", "no-cache")
                        .build()

                    downloadHttpClient.newCall(upstreamRequest).execute().use { response ->
                        val responseBody = response.body
                        val bytes = responseBody?.bytes() ?: ByteArray(0)
                        val contentType = responseBody?.contentType()

                        val responseHeaders = mutableMapOf<String, String>()
                        response.headers.names().forEach { name ->
                            if (
                                !name.equals("Set-Cookie", ignoreCase = true) &&
                                !name.equals("Access-Control-Allow-Origin", ignoreCase = true)
                            ) {
                                responseHeaders[name] = response.headers.values(name).joinToString(", ")
                            }
                        }
                        responseHeaders["Access-Control-Allow-Origin"] = "*"
                        responseHeaders["Access-Control-Allow-Methods"] = "GET, OPTIONS"
                        responseHeaders["Access-Control-Allow-Headers"] = "*"

                        val mimeType = contentType?.let {
                            "${it.type}/${it.subtype}"
                        } ?: when {
                            request.url.path.orEmpty().endsWith(".json", ignoreCase = true) -> "application/json"
                            request.url.path.orEmpty().endsWith(".png", ignoreCase = true) -> "image/png"
                            request.url.path.orEmpty().endsWith(".webp", ignoreCase = true) -> "image/webp"
                            request.url.path.orEmpty().endsWith(".jpg", ignoreCase = true) ||
                                request.url.path.orEmpty().endsWith(".jpeg", ignoreCase = true) -> "image/jpeg"
                            else -> "application/octet-stream"
                        }
                        val charset = contentType?.charset(StandardCharsets.UTF_8)?.name() ?: "UTF-8"

                        WebResourceResponse(
                            mimeType,
                            charset,
                            response.code,
                            response.message.ifBlank { "OK" },
                            responseHeaders,
                            ByteArrayInputStream(bytes)
                        )
                    }
                } catch (e: Exception) {
                    WebResourceResponse(
                        "text/plain",
                        "UTF-8",
                        502,
                        "Bad Gateway",
                        mapOf("Access-Control-Allow-Origin" to "*"),
                        ByteArrayInputStream(
                            ("GitHub 資料讀取失敗：" + (e.message ?: "未知錯誤"))
                                .toByteArray(StandardCharsets.UTF_8)
                        )
                    )
                }
            }

            override fun onReceivedSslError(
                view: WebView,
                handler: SslErrorHandler,
                error: SslError
            ) {
                // 一律拒絕無效憑證，不略過、不繞過 HTTPS 驗證。
                handler.cancel()
                runOnUiThread {
                    Toast.makeText(
                        this@MainActivity,
                        "安全連線失敗：${error.primaryError}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        layout.addView(
            webView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT,
                1f
            )
        )

        setContentView(layout)
        webView.loadUrl(MARKET_URL)

        checkMarketUpdate()
    }

    // =====================================================
    // HY 市場自動更新檢查
    // =====================================================

    private fun getInstalledMarketVersionCode(): Long {
        val info = packageManager.getPackageInfo(packageName, 0)

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    private fun checkMarketUpdate() {
        if (BuildConfig.HY_TEST_BUILD) return
        if (!authorized || marketUpdateCheckStarted) return

        marketUpdateCheckStarted = true

        Thread {
            try {
                val freshApiUrl =
                    "$MARKET_UPDATE_API?check=${System.currentTimeMillis()}"

                val request = Request.Builder()
                    .url(freshApiUrl)
                    .get()
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .header("Cache-Control", "no-cache, no-store")
                    .header("Pragma", "no-cache")
                    .header("User-Agent", "HY-App-Market")
                    .build()

                val updateInfo = httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("GitHub 更新資訊 HTTP ${response.code}")
                    }

                    val body = response.body?.string()
                        ?: throw IOException("GitHub 沒有回傳更新資訊")

                    val release = JSONObject(body)

                    if (release.optBoolean("draft", false)) {
                        throw IOException("更新版本尚未正式發布")
                    }

                    val releaseBody = release.optString("body", "")

                    val versionCodeMatch = Regex(
                        "(?im)^\\s*versionCode\\s*=\\s*(\\d+)\\s*$"
                    ).find(releaseBody)

                    val versionNameMatch = Regex(
                        "(?im)^\\s*versionName\\s*=\\s*(.+?)\\s*$"
                    ).find(releaseBody)

                    val dateMatch = Regex(
                        "(?im)^\\s*date\\s*=\\s*(\\d{4}/\\d{2}/\\d{2})\\s*$"
                    ).find(releaseBody)

                    val remoteVersionCode =
                        versionCodeMatch?.groupValues?.get(1)?.toLongOrNull()
                            ?: throw IOException("更新版本號格式錯誤")

                    val remoteVersionName =
                        versionNameMatch?.groupValues?.get(1)?.trim()
                            ?: throw IOException("更新版本名稱不存在")

                    val remoteDate =
                        dateMatch?.groupValues?.get(1)
                            ?: "版本日期未提供"

                    val assets = release.optJSONArray("assets")
                        ?: throw IOException("更新 APK 檔案清單不存在")

                    var apkUrl = ""

                    for (i in 0 until assets.length()) {
                        val asset = assets.optJSONObject(i) ?: continue

                        if (
                            asset.optString("name") == MARKET_UPDATE_ASSET &&
                            asset.optLong("size", 0L) > 0L
                        ) {
                            apkUrl = asset.optString("browser_download_url", "")
                            break
                        }
                    }

                    if (
                        apkUrl.isBlank() ||
                        !apkUrl.startsWith(MARKET_UPDATE_PREFIX)
                    ) {
                        throw IOException("找不到正確的市場更新 APK")
                    }

                    val installedVersionCode = getInstalledMarketVersionCode()

                    if (remoteVersionCode > installedVersionCode) {
                        Triple(
                            remoteVersionName,
                            remoteDate,
                            apkUrl
                        )
                    } else {
                        null
                    }
                }

                if (updateInfo != null) {
                    runOnUiThread {
                        if (
                            isFinishing ||
                            isDestroyed ||
                            !authorized
                        ) return@runOnUiThread

                        showMarketUpdateDialog(
                            updateInfo.first,
                            updateInfo.second,
                            updateInfo.third
                        )
                    }
                }

            } catch (e: Exception) {
                // 更新檢查失敗不影響市場正常使用
            }
        }.start()
    }

    private fun showMarketUpdateDialog(
        versionName: String,
        versionDate: String,
        apkUrl: String
    ) {
        if (!authorized || isFinishing || isDestroyed) return

        AlertDialog.Builder(this)
            .setTitle("發現應用市場新版")
            .setMessage(
                "最新版本：$versionName\n" +
                    "版本日期：$versionDate\n\n" +
                    "是否立即更新應用市場？"
            )
            .setPositiveButton("立即更新") { _, _ ->
                downloadMarketUpdate(apkUrl)
            }
            .setNegativeButton("稍後更新") { dialog, _ ->
                dialog.dismiss()
            }
            .setCancelable(false)
            .show()
    }

    private fun downloadMarketUpdate(apkUrl: String) {
        if (!authorized) return

        if (!apkUrl.startsWith(MARKET_UPDATE_PREFIX)) {
            Toast.makeText(
                this,
                "市場更新網址不正確",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        if (marketUpdateDownloading) return

        marketUpdateDownloading = true

        Toast.makeText(
            this,
            "正在下載應用市場更新，請稍候...",
            Toast.LENGTH_LONG
        ).show()

        Thread {
            val downloadDirectory =
                getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir

            val apkFile = File(downloadDirectory, MARKET_UPDATE_FILE)
            val tempFile = File(downloadDirectory, "$MARKET_UPDATE_FILE.part")

            try {
                downloadWithRetry(
                    apkUrl,
                    tempFile,
                    MARKET_UPDATE_FILE
                )

                if (tempFile.length() <= 0L) {
                    throw IOException("市場更新檔案是空的")
                }

                if (apkFile.exists() && !apkFile.delete()) {
                    throw IOException("無法覆蓋舊的市場更新檔")
                }

                if (!tempFile.renameTo(apkFile)) {
                    tempFile.copyTo(apkFile, overwrite = true)
                    tempFile.delete()
                }

                if (!apkFile.exists() || apkFile.length() <= 0L) {
                    throw IOException("市場更新檔儲存失敗")
                }

                val archiveInfo = packageManager.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    0
                ) ?: throw IOException("下載檔案不是有效的 APK")

                if (archiveInfo.packageName != packageName) {
                    throw IOException("更新 APK 套件名稱不符，已停止安裝")
                }

                val uri = FileProvider.getUriForFile(
                    this,
                    "${this.packageName}.fileprovider",
                    apkFile
                )

                runOnUiThread {
                    marketUpdateDownloading = false

                    if (!authorized || isFinishing || isDestroyed) return@runOnUiThread

                    Toast.makeText(
                        this,
                        "市場更新檔下載完成，準備安裝",
                        Toast.LENGTH_SHORT
                    ).show()

                    openApkInstaller(uri, apkFile)
                }

            } catch (e: Exception) {
                tempFile.delete()

                runOnUiThread {
                    marketUpdateDownloading = false

                    Toast.makeText(
                        this,
                        "市場更新下載失敗：${e.message ?: "未知錯誤"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    // =====================================================
    // JavaScript 與 Android 溝通
    // =====================================================

    inner class AndroidMarketBridge {

        @JavascriptInterface
        fun isAuthorized(): Boolean = authorized

        @JavascriptInterface
        fun hasSpecialAccess(): Boolean = authorized && specialAccessLevel.isNotBlank()

        @JavascriptInterface
        fun getSpecialAccessLevel(): String {
            return if (authorized) specialAccessLevel else ""
        }

        @JavascriptInterface
        fun getDeviceMac(): String {
            return authorizationDeviceMac.ifBlank { readHardwareMac() }
        }

        @JavascriptInterface
        fun getAppVersionName(): String {
            return try {
                packageManager.getPackageInfo(packageName, 0).versionName ?: "未知"
            } catch (e: Exception) {
                "未知"
            }
        }

        @JavascriptInterface
        fun inspectApks(jsonText: String) {
            try {
                val input = JSONArray(jsonText)
                val installedPackages = packageManager.getInstalledPackages(0)
                val output = JSONArray()

                for (i in 0 until input.length()) {
                    val item = input.optJSONObject(i) ?: continue

                    val url = item.optString("url", "")
                    val fileName = item.optString("fileName", "")
                    val appName = item.optString("appName", "")

                    if (!canAccessApk(fileName)) continue

                    // 已知 APK 使用固定套件名稱，避免不同系統語系或 APP 顯示名稱造成漏判。
                    val knownPackage = when (fileName.uppercase(Locale.ROOT)) {
                        "H_S.APK" -> "com.hgtv.star"
                        "HG_S.APK" -> "com.hongguotv.nativeapp"
                        else -> ""
                    }
                    val isFileManagerPlus = fileName.equals(
                        "FileManager+_3.2.8.apk",
                        ignoreCase = true
                    )
                    // FileManager+ 只依安裝顯示名稱重新掃描，避免舊快取套件名稱造成漏判。
                    if (isFileManagerPlus) {
                        prefs.edit().remove("package_$fileName").apply()
                    }
                    var packageName = if (isFileManagerPlus) {
                        ""
                    } else {
                        knownPackage.ifBlank {
                            prefs.getString("package_$fileName", "") ?: ""
                        }
                    }
                    var installed = false
                    var installedLabel = appName
                    var installedVersion = item.optString("versionName", "")

                    val candidates = listOf(
                        appName,
                        fileName.substringBeforeLast(".")
                    ).map { normalizeName(it) }.filter { it.isNotBlank() }

                    if (packageName.isNotBlank()) {
                        try {
                            val info = packageManager.getPackageInfo(packageName, 0)
                            val cachedLabel = try {
                                packageManager.getApplicationLabel(
                                    info.applicationInfo!!
                                ).toString()
                            } catch (e: Exception) {
                                ""
                            }

                            // 沿用中午已驗證的快取判斷：套件仍存在就視為已安裝。
                            // 唯一排除：第一個紅果不可認領第二個紅果 TV 的套件。
                            val belongsToOtherMarketEntry =
                                fileName.equals("H_S.apk", true) &&
                                    packageName == "com.hongguotv.nativeapp"

                            if (!belongsToOtherMarketEntry) {
                                installed = true
                                installedVersion = info.versionName ?: installedVersion
                                installedLabel = cachedLabel.ifBlank { appName }
                            } else {
                                prefs.edit().remove("package_$fileName").apply()
                                packageName = ""
                            }
                        } catch (e: Exception) {
                            installed = false
                            // 快取的套件已不存在，清除舊資料，避免每次掃描都使用失效套件名稱。
                            prefs.edit().remove("package_$fileName").apply()
                            packageName = ""
                        }
                    }

                    // 已由其他市場 APK 項目記錄的套件，不可再靠相同顯示名稱分配給目前項目。
                    // 避免 H_S.apk 的「紅果」別名把 HG_S.apk 誤判成同一個 APP。
                    val packagesOwnedByOtherApks = mutableSetOf<String>()
                    for (j in 0 until input.length()) {
                        val other = input.optJSONObject(j) ?: continue
                        val otherFileName = other.optString("fileName", "")
                        if (otherFileName.isBlank() ||
                            otherFileName.equals(fileName, ignoreCase = true)
                        ) continue

                        val otherKnownPackage = when (otherFileName.uppercase(Locale.ROOT)) {
                            "H_S.APK" -> "com.hgtv.star"
                            "HG_S.APK" -> "com.hongguotv.nativeapp"
                            else -> ""
                        }
                        if (otherKnownPackage.isNotBlank()) {
                            packagesOwnedByOtherApks.add(otherKnownPackage)
                        }

                        val otherPackage = prefs.getString("package_$otherFileName", "") ?: ""
                        if (otherPackage.isNotBlank()) {
                            packagesOwnedByOtherApks.add(otherPackage)
                        }
                    }

                    if (!installed) {
                        for (info in installedPackages) {
                            if (!isFileManagerPlus &&
                                packagesOwnedByOtherApks.contains(info.packageName)
                            ) continue
                            if (
                                fileName.equals("H_S.apk", true) &&
                                info.packageName == "com.hongguotv.nativeapp"
                            ) continue
                            val label = try {
                                packageManager.getApplicationLabel(
                                    info.applicationInfo!!
                                ).toString()
                            } catch (e: Exception) {
                                ""
                            }

                            if (isMatchingInstalledAppLabel(fileName, candidates, label)) {
                                packageName = info.packageName
                                installed = true
                                installedLabel = label
                                installedVersion = info.versionName ?: installedVersion

                                prefs.edit()
                                    .putString("package_$fileName", packageName)
                                    .apply()
                                break
                            }
                        }
                    }

                    val result = JSONObject()
                    result.put("url", url)
                    result.put("appName", installedLabel)
                    result.put("packageName", if (installed) packageName else "")
                    result.put("versionName", installedVersion)
                    result.put("installed", installed)
                    output.put(result)
                }

                runOnUiThread {
                    if (authorized && ::webView.isInitialized) {
                        webView.evaluateJavascript(
                            "window.onApkMetadata && window.onApkMetadata($output);",
                            null
                        )
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(
                        this@MainActivity,
                        "讀取安裝資訊失敗：${e.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        @JavascriptInterface
        fun checkInstalled(packageName: String, url: String) {
            runOnUiThread {
                val installed = isPackageInstalled(packageName)
                val safeUrl = JSONObject.quote(url)
                val safePackage = JSONObject.quote(packageName)

                webView.evaluateJavascript(
                    "window.onAppCheckResult && window.onAppCheckResult($safeUrl,$installed,$safePackage);",
                    null
                )
            }
        }

        @JavascriptInterface
        fun startDownload(url: String, fileName: String) {
            runOnUiThread {
                if (!canAccessApk(fileName)) {
                    Toast.makeText(
                        this@MainActivity,
                        "無法下載此應用程式",
                        Toast.LENGTH_LONG
                    ).show()
                    sendProgress(url, 0, "failed")
                    return@runOnUiThread
                }

                downloadApk(url, fileName)
            }
        }

        @JavascriptInterface
        fun launchApp(packageName: String) {
            runOnUiThread { launchInstalledApp(packageName) }
        }

        @JavascriptInterface
        fun showInstalledActions(
            packageName: String,
            fileName: String,
            url: String,
            appName: String
        ) {
            runOnUiThread {
                this@MainActivity.showInstalledActions(
                    packageName,
                    fileName,
                    url,
                    appName
                )
            }
        }

        @JavascriptInterface
        fun showAppActions(
            packageName: String,
            fileName: String,
            url: String,
            appName: String,
            installed: Boolean,
            updateAvailable: Boolean
        ) {
            runOnUiThread {
                this@MainActivity.showInstalledActions(
                    packageName,
                    fileName,
                    url,
                    appName,
                    installed,
                    updateAvailable
                )
            }
        }

        @JavascriptInterface
        fun updateApp(packageName: String, fileName: String, url: String) {
            runOnUiThread {
                updateInstalledApp(packageName, fileName, url)
            }
        }

        @JavascriptInterface
        fun uninstallApp(packageName: String) {
            runOnUiThread { uninstallInstalledApp(packageName) }
        }

        @JavascriptInterface
        fun reinstallApp(packageName: String, fileName: String, url: String) {
            runOnUiThread { reinstallInstalledApp(packageName, fileName, url) }
        }
    }

    // =====================================================
    // APK 權限判斷
    // =====================================================

    private fun requiredSpecialLevel(fileName: String): String {
        val name = fileName.trim()

        return when {
            name.endsWith("_SSS.apk", ignoreCase = true) -> "SSS"
            name.endsWith("_S.apk", ignoreCase = true) -> "S"
            else -> ""
        }
    }

    private fun canAccessApk(fileName: String): Boolean {
        if (!authorized) return false

        return when (requiredSpecialLevel(fileName)) {
            "SSS" -> specialAccessLevel == "SSS"
            "S" -> specialAccessLevel == "S" || specialAccessLevel == "SSS"
            else -> true
        }
    }

    private fun normalizeName(value: String): String {
        return value.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }
    }

    /**
     * 比對已安裝應用程式名稱。
     * 一般 APK 維持完整名稱比對，避免把名稱相近的其他 APP 誤判。
     * 特殊影音 APK 可能因不同版本而使用繁體／簡體或不同品牌顯示名稱，
     * 因此只針對已知特殊 APK 檔名增加明確別名，不做全市場模糊比對。
     */
    private fun isMatchingInstalledAppLabel(
        fileName: String,
        candidates: List<String>,
        installedLabel: String
    ): Boolean {
        // FileManager+ 僅比對實際安裝 APP 的顯示名稱關鍵字；不影響其他 APK。
        if (fileName.equals("FileManager+_3.2.8.apk", ignoreCase = true)) {
            return Regex("file\\s*manager\\s*\\+", RegexOption.IGNORE_CASE)
                .containsMatchIn(installedLabel)
        }

        val normalizedLabel = normalizeName(installedLabel)
        if (normalizedLabel.isBlank()) return false

        if (candidates.contains(normalizedLabel)) return true

        val aliases = when (fileName.uppercase(Locale.ROOT)) {
            "H_S.APK" -> listOf(
                "紅果", "红果", "紅果短劇", "红果短剧",
                "紅果免費短劇", "红果免费短剧"
            )
            "G_SSS.APK" -> listOf("今日影視", "今日影视")
            "K_SSS.APK" -> listOf("可可影视", "可可影視")
            "W_SSS.APK" -> listOf("网飞猫", "網飛貓")
            "I_SSS.APK" -> listOf("愛壹帆", "爱壹帆")
            "D_SSS.APK" -> listOf("獨播庫", "独播库")
            "KB_SSS.APK" -> listOf("酷播")
            else -> emptyList()
        }.map { normalizeName(it) }

        if (aliases.isEmpty()) return false

        return aliases.any { alias ->
            normalizedLabel == alias ||
                (fileName.equals("H_S.apk", ignoreCase = true) &&
                    normalizedLabel.startsWith(alias))
        }
    }

    // =====================================================
    // 已安裝軟體：美化操作視窗
    // =====================================================

    private fun showInstalledActions(
        packageName: String,
        fileName: String,
        url: String,
        appName: String,
        installed: Boolean = true,
        updateAvailable: Boolean = false
    ) {
        if (!authorized) {
            Toast.makeText(
                this,
                "目前設備尚未取得市場授權",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        if ((installed && packageName.isBlank()) || fileName.isBlank()) {
            Toast.makeText(
                this,
                "應用程式資料不完整",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        if (!canAccessApk(fileName)) {
            Toast.makeText(
                this,
                "目前設備沒有此 APK 的使用權限",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        if (installed && !isPackageInstalled(packageName)) {
            Toast.makeText(
                this,
                "找不到已安裝的應用程式，正在更新清單",
                Toast.LENGTH_SHORT
            ).show()
            refreshInstalledState()
            return
        }

        val density = resources.displayMetrics.density

        fun dp(value: Int): Int {
            return (value * density).toInt()
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(18), dp(24), dp(18))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFF17232F.toInt())
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), 0xFF34495E.toInt())
            }
        }

        val title = TextView(this).apply {
            text = appName.ifBlank { "應用程式操作" }
            textSize = 23f
            setTextColor(0xFFFFFFFF.toInt())
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = android.view.Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(5))
        }

        val subtitle = TextView(this).apply {
            text = "請選擇要執行的操作"
            textSize = 15f
            setTextColor(0xFF9EADB9.toInt())
            gravity = android.view.Gravity.CENTER
            setPadding(dp(8), dp(3), dp(8), dp(18))
        }

        layout.addView(title)
        layout.addView(subtitle)

        val dialog = AlertDialog.Builder(this)
            .setView(layout)
            .setCancelable(true)
            .create()

        fun addAction(
            text: String,
            color: Int,
            action: () -> Unit
        ) {
            val button = TextView(this).apply {
                this.text = text
                textSize = 19f
                setTextColor(0xFFFFFFFF.toInt())
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = android.view.Gravity.CENTER
                isFocusable = true
                isFocusableInTouchMode = true
                minimumHeight = dp(54)
                setPadding(dp(12), dp(8), dp(12), dp(8))

                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(color)
                    cornerRadius = dp(10).toFloat()
                    setStroke(dp(1), 0xFF526779.toInt())
                }

                setOnFocusChangeListener { view, hasFocus ->
                    view.scaleX = if (hasFocus) 1.03f else 1f
                    view.scaleY = if (hasFocus) 1.03f else 1f

                    view.background =
                        android.graphics.drawable.GradientDrawable().apply {
                            setColor(
                                if (hasFocus) {
                                    0xFF36536B.toInt()
                                } else {
                                    color
                                }
                            )
                            cornerRadius = dp(10).toFloat()
                            setStroke(
                                dp(if (hasFocus) 2 else 1),
                                if (hasFocus) {
                                    0xFF65C8FF.toInt()
                                } else {
                                    0xFF526779.toInt()
                                }
                            )
                        }
                }

                setOnClickListener {
                    dialog.dismiss()
                    action()
                }
            }

            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(54)
            ).apply {
                bottomMargin = dp(10)
            }

            layout.addView(button, params)
        }

        if (installed) {
            addAction("開啟", 0xFF245B80.toInt()) {
                launchInstalledApp(packageName)
            }
            addAction("重裝", 0xFF286B55.toInt()) {
                reinstallInstalledApp(packageName, fileName, url)
            }
            addAction("卸載", 0xFF853C42.toInt()) {
                uninstallInstalledApp(packageName)
            }
            if (updateAvailable) {
                addAction("更新", 0xFF267A9B.toInt()) {
                    updateInstalledApp(packageName, fileName, url)
                }
            }
        } else {
            addAction("安裝", 0xFF286B55.toInt()) {
                installOrDownloadApk(url, fileName)
            }
        }

        dialog.show()

        dialog.window?.apply {
            setBackgroundDrawable(
                android.graphics.drawable.GradientDrawable().apply {
                    setColor(0xFF17232F.toInt())
                    cornerRadius = dp(18).toFloat()
                    setStroke(dp(1), 0xFF34495E.toInt())
                }
            )

            setLayout(
                dp(420),
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        handler.post {
            if (dialog.isShowing && layout.childCount > 2) {
                layout.getChildAt(2).requestFocus()
            }
        }
    }

    // 直接更新已安裝 APP：下載新版後交由 Android 安裝器覆蓋安裝，不先卸載。
    private fun updateInstalledApp(
        packageName: String,
        fileName: String,
        url: String
    ) {
        if (!authorized || !canAccessApk(fileName)) {
            Toast.makeText(this, "目前設備沒有此 APK 的更新權限", Toast.LENGTH_LONG).show()
            return
        }
        if (packageName.isBlank() || !isPackageInstalled(packageName)) {
            Toast.makeText(this, "找不到目前已安裝的應用程式，請重新整理清單", Toast.LENGTH_LONG).show()
            refreshInstalledState()
            return
        }
        if (!url.startsWith("https://github.com/dylan0728-web/Market/releases/download/")) {
            Toast.makeText(this, "更新下載網址不正確", Toast.LENGTH_LONG).show()
            return
        }
        val safeName = File(fileName).name
        if (safeName.isBlank() || !safeName.endsWith(".apk", true)) {
            Toast.makeText(this, "APK 檔案名稱不正確", Toast.LENGTH_LONG).show()
            return
        }
        if (activeDownloads.contains(url)) {
            Toast.makeText(this, "此 APK 正在下載中，請稍候", Toast.LENGTH_SHORT).show()
            return
        }

        activeDownloads.add(url)
        sendProgress(url, 0, "downloading")
        Thread {
            val directory = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
            val apkFile = File(directory, safeName)
            val tempFile = File(directory, "$safeName.update.part")
            try {
                downloadWithRetry(url, tempFile, safeName)
                if (!tempFile.exists() || tempFile.length() <= 0L) {
                    throw IOException("更新檔案是空的")
                }
                val archiveInfo = packageManager.getPackageArchiveInfo(tempFile.absolutePath, 0)
                    ?: throw IOException("無法讀取新版 APK 套件資訊")
                if (archiveInfo.packageName != packageName) {
                    throw IOException("新版 APK 套件不符：${archiveInfo.packageName}")
                }

                val installedInfo = packageManager.getPackageInfo(packageName, 0)
                @Suppress("DEPRECATION")
                val installedCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    installedInfo.longVersionCode
                } else {
                    installedInfo.versionCode.toLong()
                }
                @Suppress("DEPRECATION")
                val newCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    archiveInfo.longVersionCode
                } else {
                    archiveInfo.versionCode.toLong()
                }
                if (newCode <= installedCode) {
                    throw IOException("下載版本不是較新的版本，已取消更新")
                }

                val backupFile = File(directory, "$safeName.update.bak")
                backupFile.delete()
                if (apkFile.exists() && !apkFile.renameTo(backupFile)) {
                    throw IOException("無法保留原有 APK 檔案")
                }
                if (!tempFile.renameTo(apkFile)) {
                    tempFile.copyTo(apkFile, overwrite = true)
                    tempFile.delete()
                }
                if (!apkFile.exists() || apkFile.length() <= 0L) {
                    throw IOException("新版 APK 儲存失敗")
                }
                saveApkPackageName(safeName)
                val apkUri = FileProvider.getUriForFile(
                    this,
                    "${this.packageName}.fileprovider",
                    apkFile
                )
                runOnUiThread {
                    activeDownloads.remove(url)
                    sendProgress(url, 100, "complete")
                    openApkInstaller(apkUri, apkFile)
                }
            } catch (e: Exception) {
                tempFile.delete()
                runOnUiThread {
                    activeDownloads.remove(url)
                    sendProgress(url, 0, "failed")
                    Toast.makeText(
                        this,
                        "更新失敗：${e.message ?: "未知錯誤"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    private fun isPackageInstalled(packageName: String): Boolean {
        if (packageName.isBlank()) return false

        return try {
            packageManager.getPackageInfo(packageName, 0)
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun launchInstalledApp(packageName: String) {
        try {
            val intent = packageManager.getLaunchIntentForPackage(packageName)

            if (intent != null) {
                startActivity(intent)
            } else {
                Toast.makeText(
                    this,
                    "此軟體沒有可啟動的畫面",
                    Toast.LENGTH_SHORT
                ).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "無法開啟此軟體", Toast.LENGTH_SHORT).show()
        }
    }

    // =====================================================
    // 使用 PackageInstaller 正式解除安裝
    // =====================================================

    private fun openAppUninstallConfirmation(
        targetPackageName: String,
        reinstallUri: Uri? = null
    ) {
        try {
            val callbackIntent = Intent(
                this,
                MainActivity::class.java
            ).apply {
                action = ACTION_UNINSTALL_RESULT
                addFlags(
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }

            prefs.edit()
                .putString("pending_uninstall_package", targetPackageName)
                .putString(
                    "pending_reinstall_uri",
                    reinstallUri?.toString() ?: ""
                )
                .putBoolean("pending_is_reinstall", reinstallUri != null)
                .apply()

            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE
                } else {
                    0
                }

            val callback = PendingIntent.getActivity(
                this,
                targetPackageName.hashCode(),
                callbackIntent,
                flags
            )

            packageManager.packageInstaller.uninstall(
                targetPackageName,
                callback.intentSender
            )

            Toast.makeText(
                this,
                if (reinstallUri != null) {
                    "請在系統畫面確認解除安裝，完成後會接續安裝新版"
                } else {
                    "請在系統畫面確認解除安裝"
                },
                Toast.LENGTH_LONG
            ).show()

        } catch (e: Exception) {
            clearPendingUninstall()

            Toast.makeText(
                this,
                "無法啟動解除安裝：${e.message ?: "未知錯誤"}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun uninstallInstalledApp(packageName: String) {
        if (packageName.isBlank()) return

        if (!isPackageInstalled(packageName)) {
            Toast.makeText(
                this,
                "此應用程式已經卸載",
                Toast.LENGTH_SHORT
            ).show()
            refreshInstalledState()
            return
        }

        openAppUninstallConfirmation(packageName)
    }

    // =====================================================
    // 重裝 APP：先下載，再使用 PackageInstaller 卸載
    // =====================================================

    private fun reinstallInstalledApp(
        packageName: String,
        fileName: String,
        url: String
    ) {
        if (packageName.isBlank() || fileName.isBlank()) return

        if (!canAccessApk(fileName)) {
            Toast.makeText(this, "目前設備沒有此 APK 的使用權限", Toast.LENGTH_LONG).show()
            return
        }

        val safeName = File(fileName).name
        if (!safeName.endsWith(".apk", true)) {
            Toast.makeText(this, "APK 檔名不正確", Toast.LENGTH_LONG).show()
            return
        }

        val downloadDirectory =
            getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
        val apkFile = File(downloadDirectory, safeName)

        // 第二個紅果 HG_S.apk 每次重裝都重新抓取 Release 最新檔，
        // 避免沿用 App 私有下載目錄中的舊 APK。
        if (
            !safeName.equals("HG_S.apk", ignoreCase = true) &&
            apkFile.exists() &&
            apkFile.length() > 0L
        ) {
            beginReinstall(packageName, apkFile)
            return
        }

        if (!url.startsWith(
                "https://github.com/dylan0728-web/Market/releases/download/"
            )) {
            Toast.makeText(this, "重裝下載網址不正確", Toast.LENGTH_LONG).show()
            return
        }

        if (activeDownloads.contains(url)) {
            Toast.makeText(this, "此 APK 正在下載中，請稍候", Toast.LENGTH_SHORT).show()
            return
        }

        activeDownloads.add(url)
        Thread {
            val tempFile = File(downloadDirectory, "$safeName.part")
            try {
                downloadWithRetry(url, tempFile, safeName)
                if (tempFile.length() <= 0L) throw IOException("下載檔案是空的")
                if (apkFile.exists() && !apkFile.delete()) {
                    throw IOException("無法覆蓋舊 APK 檔案")
                }
                if (!tempFile.renameTo(apkFile)) {
                    tempFile.copyTo(apkFile, overwrite = true)
                    tempFile.delete()
                }
                if (!apkFile.exists() || apkFile.length() <= 0L) {
                    throw IOException("APK 儲存失敗")
                }
                saveApkPackageName(safeName)

                runOnUiThread {
                    activeDownloads.remove(url)
                    // HG_S.apk 重裝下載期間會回報實際傳輸百分比；
                    // 下載完成後立即送出完成狀態，清除最後停留的百分比，
                    // 再進入系統卸載／安裝流程，避免進度條卡在例如 71%。
                    sendProgress(url, 100, "complete")
                    beginReinstall(packageName, apkFile)
                }
            } catch (e: Exception) {
                tempFile.delete()
                runOnUiThread {
                    activeDownloads.remove(url)
                    sendProgress(url, 0, "failed")
                    Toast.makeText(
                        this,
                        "重裝檔案下載失敗：${e.message ?: "未知錯誤"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    // 重裝流程：先確認 APK 正確，再決定安裝或卸載後重裝
    private fun beginReinstall(packageName: String, apkFile: File) {
        try {
            val archiveInfo = packageManager.getPackageArchiveInfo(
                apkFile.absolutePath,
                0
            ) ?: throw IOException("下載檔案不是有效的 APK")

            if (archiveInfo.packageName != packageName) {
                throw IOException(
                    "APK 套件名稱不符：預期 $packageName，實際 ${archiveInfo.packageName}"
                )
            }

            val apkUri = FileProvider.getUriForFile(
                this,
                "${this.packageName}.fileprovider",
                apkFile
            )

            if (!isPackageInstalled(packageName)) {
                openApkInstaller(apkUri)
                return
            }

            openAppUninstallConfirmation(packageName, apkUri)

        } catch (e: Exception) {
            clearPendingUninstall()

            Toast.makeText(
                this,
                "無法開啟重裝流程：${e.message ?: "未知錯誤"}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    // =====================================================
    // PackageInstaller 卸載結果回呼
    // =====================================================

    private fun clearPendingUninstall() {
        prefs.edit()
            .remove("pending_uninstall_package")
            .remove("pending_reinstall_uri")
            .remove("pending_is_reinstall")
            .apply()
    }

    private fun handleUninstallResult(intent: Intent?) {
        if (intent?.action != ACTION_UNINSTALL_RESULT) return

        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS,
            PackageInstaller.STATUS_FAILURE
        )

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirmIntent = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(
                    Intent.EXTRA_INTENT,
                    Intent::class.java
                )
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_INTENT) as? Intent
            }

            if (confirmIntent != null) {
                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(confirmIntent)
            } else {
                clearPendingUninstall()
                Toast.makeText(
                    this,
                    "無法開啟系統卸載確認畫面",
                    Toast.LENGTH_LONG
                ).show()
            }
            return
        }

        val reinstall = prefs.getBoolean(
            "pending_is_reinstall",
            false
        )

        val reinstallUriText = prefs.getString(
            "pending_reinstall_uri",
            ""
        ) ?: ""

        clearPendingUninstall()

        if (status == PackageInstaller.STATUS_SUCCESS) {
            if (reinstall && reinstallUriText.isNotBlank()) {
                val reinstallUri = Uri.parse(reinstallUriText)

                handler.postDelayed({
                    if (!isFinishing && !isDestroyed) {
                        try {
                            openApkInstaller(reinstallUri)
                        } catch (e: Exception) {
                            Toast.makeText(
                                this,
                                "無法開啟新版安裝畫面：${e.message ?: "未知錯誤"}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }, 1000L)
            } else {
                Toast.makeText(
                    this,
                    "卸載成功",
                    Toast.LENGTH_SHORT
                ).show()
            }

            refreshInstalledState()
        } else {
            val message = intent.getStringExtra(
                PackageInstaller.EXTRA_STATUS_MESSAGE
            ) ?: "使用者取消或系統無法完成卸載"

            Toast.makeText(
                this,
                "卸載未完成：$message",
                Toast.LENGTH_LONG
            ).show()

            refreshInstalledState()
        }
    }

    // =====================================================
    // 重裝專用安裝流程：保留舊函式，不再用於重裝
    // =====================================================

    private fun installApkWithoutOpenScreen(uri: Uri) {
        Thread {
            var sessionId = -1

            try {
                val params = PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL
                )

                val session = packageManager.packageInstaller
                sessionId = session.createSession(params)

                session.openSession(sessionId).use { installSession ->
                    val input = contentResolver.openInputStream(uri)
                        ?: throw IOException("無法讀取重裝 APK")

                    input.use { source ->
                        installSession.openWrite(
                            "HY_REINSTALL.apk",
                            0,
                            -1
                        ).use { output ->
                            source.copyTo(output)
                            installSession.fsync(output)
                        }
                    }

                    val callbackIntent = Intent(
                        this,
                        MainActivity::class.java
                    ).apply {
                        action = ACTION_INSTALL_RESULT
                        addFlags(
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP
                        )
                    }

                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            PendingIntent.FLAG_MUTABLE
                        } else {
                            0
                        }

                    val callback = PendingIntent.getActivity(
                        this,
                        (System.currentTimeMillis() and 0x7FFFFFFF).toInt(),
                        callbackIntent,
                        flags
                    )

                    installSession.commit(callback.intentSender)
                }

            } catch (e: Exception) {
                if (sessionId >= 0) {
                    try {
                        packageManager.packageInstaller.abandonSession(sessionId)
                    } catch (ignored: Exception) {
                    }
                }

                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(
                            this,
                            "新版安裝失敗：${e.message ?: "未知錯誤"}",
                            Toast.LENGTH_LONG
                        ).show()
                        refreshInstalledState()
                    }
                }
            }
        }.start()
    }

    private fun handleInstallResult(intent: Intent?) {
        if (intent?.action != ACTION_INSTALL_RESULT) return

        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS,
            PackageInstaller.STATUS_FAILURE
        )

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirmIntent = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(
                    Intent.EXTRA_INTENT,
                    Intent::class.java
                )
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_INTENT) as? Intent
            }

            if (confirmIntent != null) {
                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(confirmIntent)
            } else {
                Toast.makeText(
                    this,
                    "無法開啟系統安裝確認畫面",
                    Toast.LENGTH_LONG
                ).show()
            }
            return
        }

        if (status == PackageInstaller.STATUS_SUCCESS) {
            // 安裝成功不顯示底部 Toast 提示
        } else {
            val message = intent.getStringExtra(
                PackageInstaller.EXTRA_STATUS_MESSAGE
            ) ?: "系統無法完成安裝"

            Toast.makeText(
                this,
                "新版安裝未完成：$message",
                Toast.LENGTH_LONG
            ).show()
        }

        refreshInstalledState()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUninstallResult(intent)
        handleInstallResult(intent)
    }

    // =====================================================
    // 更新網頁中的已安裝狀態
    // =====================================================

    private fun refreshInstalledState() {
        if (!::webView.isInitialized || !authorized) return

        handler.postDelayed({
            if (
                !isFinishing &&
                !isDestroyed &&
                ::webView.isInitialized &&
                authorized
            ) {
                webView.evaluateJavascript(
                    "window.refreshInstalledState && window.refreshInstalledState();",
                    null
                )
            }
        }, 500L)
    }

    // =====================================================
    // Android 5.1 相容性備援：確認下載檔案是包含 AndroidManifest.xml 的 APK ZIP 容器。
    // 不取代系統安裝驗證；只在舊系統 PackageManager 無法讀取套件資訊時使用。
    private fun hasValidApkContainer(file: File): Boolean {
        if (!file.isFile || file.length() < 4L) return false

        return try {
            ZipFile(file).use { zip ->
                val manifest = zip.getEntry("AndroidManifest.xml") ?: return false
                if (manifest.isDirectory || manifest.size == 0L) return false

                zip.getInputStream(manifest).use { input ->
                    val buffer = ByteArray(4096)
                    while (input.read(buffer) != -1) {
                        // 讀取完整 Manifest，讓 ZIP CRC/資料錯誤能被發現。
                    }
                }
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    // APK 下載：OkHttp 直接下載，避開 DownloadManager
    // =====================================================

    private fun installOrDownloadApk(url: String, fileName: String) {
        if (!canAccessApk(fileName)) {
            Toast.makeText(this, "無權限安裝此應用程式", Toast.LENGTH_LONG).show()
            return
        }

        val safeName = File(fileName).name
        val downloadDirectory =
            getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
        val apkFile = File(downloadDirectory, safeName)

        if (apkFile.exists() && apkFile.length() > 0L) {
            try {
                val info = packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
                    ?: throw IOException("本機安裝檔不是有效的 APK")
                val expected = prefs.getString("package_$safeName", null)
                if (!expected.isNullOrBlank() && expected != info.packageName) {
                    throw IOException("本機 APK 套件名稱不符")
                }
                val uri = FileProvider.getUriForFile(
                    this,
                    "${this.packageName}.fileprovider",
                    apkFile
                )
                openApkInstaller(uri)
                return
            } catch (e: Exception) {
                Toast.makeText(
                    this,
                    "本機安裝檔無法使用，重新下載：${e.message ?: "未知錯誤"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        downloadApk(url, safeName)
    }

    private fun deleteDownloadedApk(fileName: String) {
        val safeName = File(fileName).name
        if (safeName.isBlank() || !safeName.endsWith(".apk", true)) {
            Toast.makeText(this, "安裝檔名稱不正確", Toast.LENGTH_SHORT).show()
            return
        }

        val directory = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
        val targets = listOf(
            File(directory, safeName),
            File(directory, "$safeName.part"),
            File(directory, "$safeName.bak")
        )
        var found = false
        var failed = false
        targets.forEach { file ->
            if (file.exists()) {
                found = true
                if (!file.delete()) failed = true
            }
        }
        prefs.edit().remove("package_$safeName").apply()

        val message = when {
            failed -> "部分安裝檔刪除失敗"
            found -> "安裝檔已刪除"
            else -> "沒有可刪除的安裝檔"
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun downloadApk(url: String, fileName: String) {
        if (!canAccessApk(fileName)) {
            Toast.makeText(this, "無權限下載此應用程式", Toast.LENGTH_LONG).show()
            sendProgress(url, 0, "failed")
            return
        }

        if (!url.startsWith(
                "https://github.com/dylan0728-web/Market/releases/download/"
            )) {
            Toast.makeText(this, "下載網址不符合安全規則", Toast.LENGTH_LONG).show()
            sendProgress(url, 0, "failed")
            return
        }

        if (activeDownloads.contains(url)) {
            Toast.makeText(this, "此 APK 正在下載中", Toast.LENGTH_SHORT).show()
            return
        }

        val safeName = File(fileName).name

        if (safeName.isBlank() || !safeName.endsWith(".apk", true)) {
            Toast.makeText(this, "APK 檔案名稱不正確", Toast.LENGTH_LONG).show()
            sendProgress(url, 0, "failed")
            return
        }

        if (!canAccessApk(safeName)) {
            Toast.makeText(this, "無權限下載此應用程式", Toast.LENGTH_LONG).show()
            sendProgress(url, 0, "failed")
            return
        }

        activeDownloads.add(url)
        // 下載完成時才加入安裝佇列，依實際完成順序安排安裝。
        sendProgress(url, 0, "downloading")

        Thread {
            val downloadDirectory =
                getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir

            val apkFile = File(downloadDirectory, safeName)
            val tempFile = File(downloadDirectory, "$safeName.part")
            val backupFile = File(downloadDirectory, "$safeName.bak")

            try {
                downloadWithRetry(url, tempFile, safeName)

                if (!tempFile.exists() || tempFile.length() <= 0L) {
                    throw IOException("下載檔案是空的")
                }

                val archiveInfo = packageManager.getPackageArchiveInfo(
                    tempFile.absolutePath,
                    0
                )

                // Android 5.1 的舊版 PackageManager 對部分新版 APK 可能無法讀取套件資訊。
                // 舊系統解析失敗時，改以 ZIP/APK 結構檢查確認檔案不是 HTML 或不完整下載；
                // 最終是否可安裝，仍交由 Android 系統安裝程式判斷。
                if (archiveInfo == null) {
                    if (Build.VERSION.SDK_INT > Build.VERSION_CODES.LOLLIPOP_MR1 ||
                        !hasValidApkContainer(tempFile)
                    ) {
                        throw IOException("下載內容不是有效的 APK")
                    }
                }

                val archivePackageName = archiveInfo?.packageName
                if (archiveInfo != null && archivePackageName.isNullOrBlank()) {
                    throw IOException("無法讀取 APK 套件名稱")
                }

                val expectedPackageName = prefs.getString("package_$safeName", null)

                if (
                    !expectedPackageName.isNullOrBlank() &&
                    !archivePackageName.isNullOrBlank() &&
                    expectedPackageName != archivePackageName
                ) {
                    throw IOException(
                        "APK 套件名稱不符，預期：$expectedPackageName，實際：$archivePackageName"
                    )
                }

                val archiveVersionName = archiveInfo?.versionName
                    ?: if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.LOLLIPOP_MR1) {
                        "版本資訊由系統安裝器確認"
                    } else {
                        "未知版本"
                    }
                @Suppress("DEPRECATION")
                val archiveVersionCode =
                    if (archiveInfo == null) {
                        0L
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        archiveInfo.longVersionCode
                    } else {
                        archiveInfo.versionCode.toLong()
                    }

                backupFile.delete()
                var oldFileBackedUp = false

                try {
                    if (apkFile.exists()) {
                        if (!apkFile.renameTo(backupFile)) {
                            throw IOException("無法保留原有 APK")
                        }
                        oldFileBackedUp = true
                    }

                    if (!tempFile.renameTo(apkFile)) {
                        tempFile.copyTo(apkFile, overwrite = true)
                        tempFile.delete()
                    }

                    if (!apkFile.exists() || apkFile.length() <= 0L) {
                        throw IOException("APK 檔案替換失敗")
                    }

                    val finalInfo = packageManager.getPackageArchiveInfo(
                        apkFile.absolutePath,
                        0
                    )

                    if (finalInfo == null) {
                        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.LOLLIPOP_MR1 ||
                            !hasValidApkContainer(apkFile)
                        ) {
                            throw IOException("替換後的 APK 驗證失敗")
                        }
                    } else if (
                        !archivePackageName.isNullOrBlank() &&
                        finalInfo.packageName != archivePackageName
                    ) {
                        throw IOException("替換後 APK 套件名稱不一致")
                    }

                    backupFile.delete()

                } catch (replaceError: Exception) {
                    apkFile.delete()

                    if (oldFileBackedUp && backupFile.exists()) {
                        backupFile.renameTo(apkFile)
                    }

                    throw replaceError
                }

                saveApkPackageName(safeName)

                val uri = FileProvider.getUriForFile(
                    this,
                    "${this.packageName}.fileprovider",
                    apkFile
                )

                runOnUiThread {
                    activeDownloads.remove(url)
                    sendProgress(url, 100, "complete")

                    Toast.makeText(
                        this,
                        "下載完成：$archiveVersionName（$archiveVersionCode）",
                        Toast.LENGTH_LONG
                    ).show()

                    // 只在下載與檔案驗證全部完成後加入佇列，先完成者先安裝。
                    installQueue.addLast(
                        PendingApkInstall(
                            key = url,
                            uri = uri,
                            apkFile = apkFile,
                            ready = true
                        )
                    )
                    launchNextQueuedInstall()
                }

            } catch (e: Exception) {
                tempFile.delete()

                runOnUiThread {
                    activeDownloads.remove(url)
                    sendProgress(url, 0, "failed")
                    launchNextQueuedInstall()

                    Toast.makeText(
                        this,
                        "下載失敗：$safeName\n${e.message ?: "未知錯誤"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    private fun downloadWithRetry(
        url: String,
        destination: File,
        fileName: String
    ) {
        var lastError: Exception? = null

        for (attempt in 1..3) {
            try {
                destination.delete()

                // 使用清單提供的原始 Release URL，不附加自訂查詢參數，避免干擾 GitHub 轉址與 CDN 簽名
                val request = Request.Builder()
                    .url(url)
                    .get()
                    .header(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36"
                    )
                    .header("Accept", "application/octet-stream,*/*")
                    .header("Accept-Encoding", "identity")
                    .header("Cache-Control", "no-cache, no-store, max-age=0")
                    .header("Pragma", "no-cache")
                    .build()

                downloadHttpClient.newCall(request).execute().use { response ->

                    if (!response.isSuccessful) {
                        val code = response.code
                        val message = "HTTP $code"

                        if (
                            code == 403 ||
                            code == 404 ||
                            code == 408 ||
                            code == 410 ||
                            code == 429 ||
                            code == 500 ||
                            code == 502 ||
                            code == 503 ||
                            code == 504
                        ) {
                            throw RetryableDownloadException(
                                "GitHub 下載連結暫時失效：$message"
                            )
                        }

                        throw IOException("伺服器下載失敗：$message")
                    }

                    val body = response.body
                        ?: throw IOException("伺服器沒有回傳檔案")

                    val totalBytes = body.contentLength()
                    var downloadedBytes = 0L
                    var lastUpdateTime = 0L

                    body.byteStream().use { input ->
                        FileOutputStream(destination).use { output ->
                            val buffer = ByteArray(64 * 1024)

                            while (true) {
                                if (Thread.currentThread().isInterrupted) {
                                    throw IOException("下載已取消")
                                }

                                val count = input.read(buffer)
                                if (count == -1) break

                                output.write(buffer, 0, count)
                                downloadedBytes += count

                                val now = System.currentTimeMillis()

                                if (now - lastUpdateTime >= 500) {
                                    lastUpdateTime = now

                                    val percent = if (totalBytes > 0) {
                                        (downloadedBytes * 100L / totalBytes)
                                            .toInt()
                                            .coerceIn(0, 99)
                                    } else {
                                        0
                                    }

                                    sendProgress(url, percent, "downloading")
                                }
                            }

                            output.flush()
                        }
                    }

                    if (destination.length() <= 0L) {
                        throw IOException("下載檔案是空的")
                    }

                    if (
                        totalBytes > 0 &&
                        destination.length() != totalBytes
                    ) {
                        throw RetryableDownloadException(
                            "檔案大小不完整：${destination.length()}/$totalBytes"
                        )
                    }
                }

                return

            } catch (e: RetryableDownloadException) {
                lastError = e
                destination.delete()

                if (attempt < 3) {
                    runOnUiThread {
                        Toast.makeText(
                            this,
                            "$fileName 下載暫時失敗，重新嘗試 $attempt/3",
                            Toast.LENGTH_SHORT
                        ).show()
                    }

                    Thread.sleep(attempt * 1500L)
                }

            } catch (e: SSLHandshakeException) {
                destination.delete()
                throw IOException("HTTPS 憑證驗證失敗：${e.message ?: "伺服器憑證不受信任"}", e)

            } catch (e: IOException) {
                lastError = e
                destination.delete()

                if (attempt < 3) {
                    runOnUiThread {
                        Toast.makeText(
                            this,
                            "$fileName 網路連線中斷，重新嘗試 $attempt/3",
                            Toast.LENGTH_SHORT
                        ).show()
                    }

                    Thread.sleep(attempt * 1500L)
                }
            }
        }

        throw IOException(
            "連續 3 次下載失敗：${lastError?.message ?: "未知錯誤"}",
            lastError
        )
    }
    private class RetryableDownloadException(
        message: String
    ) : IOException(message)

    // =====================================================
    // 儲存 APK 套件名稱
    // =====================================================

    private fun saveApkPackageName(fileName: String) {
        try {
            val apkFile = File(
                getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    ?: filesDir,
                File(fileName).name
            )

            if (!apkFile.exists()) return

            val packageInfo = packageManager.getPackageArchiveInfo(
                apkFile.absolutePath,
                0
            ) ?: return

            val apkPackageName = packageInfo.packageName

            if (apkPackageName.isNotBlank()) {
                prefs.edit()
                    .putString("package_$fileName", apkPackageName)
                    .apply()
            }
        } catch (e: Exception) {
        }
    }

    private fun sendProgress(url: String, percent: Int, state: String) {
        val safeUrl = JSONObject.quote(url)
        val safeState = JSONObject.quote(state)

        runOnUiThread {
            if (::webView.isInitialized) {
                webView.evaluateJavascript(
                    "window.onApkDownloadProgress && " +
                        "window.onApkDownloadProgress(" +
                        "$safeUrl,$percent,$safeState);",
                    null
                )
            }
        }
    }

    // =====================================================
    // 一般 APK 安裝
    // =====================================================

    // 已存在的 APK（例如重裝）也加入同一安裝佇列。
    private fun openApkInstaller(uri: Uri, apkFile: File? = null) {
        installQueue.addLast(
            PendingApkInstall(
                key = "local:${System.currentTimeMillis()}:${installQueue.size}",
                uri = uri,
                apkFile = apkFile,
                ready = true
            )
        )
        launchNextQueuedInstall()
    }

    private fun removeQueuedInstall(key: String) {
        val iterator = installQueue.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().key == key) {
                iterator.remove()
                return
            }
        }
    }

    // 只啟動佇列最前面且已下載完成的 APK。
    private fun launchNextQueuedInstall() {
        if (installInProgress || installQueue.isEmpty()) return
        val next = installQueue.peekFirst()
        if (!next.ready) return
        installQueue.removeFirst()

        val uri = next.uri
        if (uri == null) {
            launchNextQueuedInstall()
            return
        }

        installInProgress = true
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !packageManager.canRequestPackageInstalls()
        ) {
            pendingInstallUri = uri
            pendingInstallFile = next.apkFile
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (e: Exception) {
                pendingInstallUri = null
                pendingInstallFile = null
                installInProgress = false
                Toast.makeText(
                    this,
                    "請到設定開啟 HY 市場的「允許安裝未知應用程式」權限後再安裝。",
                    Toast.LENGTH_LONG
                ).show()
                launchNextQueuedInstall()
            }
            return
        }
        installApk(uri, next.apkFile)
    }

    private fun installApk(uri: Uri, apkFile: File? = null) {
        val mimeType = "application/vnd.android.package-archive"

        fun buildInstallIntent(action: String, installUri: Uri): Intent {
            return Intent(action).apply {
                setDataAndType(installUri, mimeType)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (installUri.scheme == "content") {
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    clipData = android.content.ClipData.newUri(
                        contentResolver,
                        "HY APK",
                        installUri
                    )
                }
            }
        }

        try {
            pendingInstallCheck = true

            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.M) {
                // Android 5.1/6.0 舊版系統安裝器通常以 ACTION_VIEW + file://
                // 開啟本機 APK；部分舊 TV ROM 不支援 FileProvider content://。
                val legacyFile = apkFile ?: File(
                    getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir,
                    uri.lastPathSegment?.substringAfterLast('/') ?: ""
                )
                if (!legacyFile.exists() || legacyFile.length() <= 0L) {
                    throw IOException("本機 APK 檔案不存在或是空檔")
                }
                val fileUri = Uri.fromFile(legacyFile)
                try {
                    startActivity(buildInstallIntent(Intent.ACTION_VIEW, fileUri))
                } catch (fileError: ActivityNotFoundException) {
                    // 少數舊 ROM 仍可透過 FileProvider URI 開啟安裝器。
                    startActivity(buildInstallIntent(Intent.ACTION_VIEW, uri))
                }
            } else {
                startActivity(buildInstallIntent(Intent.ACTION_VIEW, uri))
            }
        } catch (e: Exception) {
            pendingInstallCheck = false
            installInProgress = false
            Toast.makeText(
                this,
                "無法開啟系統安裝程式。請確認裝置有系統 APK 安裝器。原因：${e.message ?: "未知錯誤"}",
                Toast.LENGTH_LONG
            ).show()
            launchNextQueuedInstall()
        }
    }

    // =====================================================
    // 返回應用市場
    // =====================================================

    override fun onResume() {
        super.onResume()

        val uri = pendingInstallUri
        if (uri != null) {
            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                packageManager.canRequestPackageInstalls()
            ) {
                val file = pendingInstallFile
                pendingInstallUri = null
                pendingInstallFile = null
                installApk(uri, file)
            } else {
                // 返回設定但未開啟權限，略過此項以免整個佇列停住。
                pendingInstallUri = null
                pendingInstallFile = null
                installInProgress = false
                Toast.makeText(
                    this,
                    "尚未允許 HY 市場安裝未知應用程式，已略過此 APK。",
                    Toast.LENGTH_LONG
                ).show()
                launchNextQueuedInstall()
            }
            return
        }

        if (pendingInstallCheck) {
            // 系統安裝器返回（完成或取消）後，才啟動下一個 APK。
            pendingInstallCheck = false
            installInProgress = false
            if (::webView.isInitialized) refreshInstalledState()
            launchNextQueuedInstall()
        }
    }

    // =====================================================
    // 遙控器返回鍵
    // =====================================================

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Android 5.1 部分 TV WebView 不會取得真正焦點，
        // 因此只要市場 WebView 顯示中，就由 Activity 優先接管方向鍵。
        if (::webView.isInitialized &&
            webView.isShown &&
            (
                event.keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT ||
                event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                event.keyCode == KeyEvent.KEYCODE_ENTER ||
                event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
                event.keyCode == 160
            )
        ) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    // 不要在每次方向鍵事件都重新 requestFocus()：
                    // 舊版 Android TV WebView 可能因此重新定位焦點並把頁面捲回頂端。
                    // Activity 已接管方向鍵，直接轉送給網頁即可。
                    webView.post {
                        webView.evaluateJavascript(
                            "if(window.handleNativeDpadKey){window.handleNativeDpadKey(${event.keyCode});}",
                            null
                        )
                    }
                    return true
                }
                KeyEvent.ACTION_UP -> return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(
        keyCode: Int,
        event: KeyEvent?
    ): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (::webView.isInitialized && webView.canGoBack()) {
                webView.goBack()
            } else {
                finish()
            }
            return true
        }

        return super.onKeyDown(keyCode, event)
    }

    // =====================================================
    // 關閉程式
    // =====================================================

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)

        authorized = false
        specialAuthorized = false
        specialAccessLevel = ""

        if (::webView.isInitialized) {
            webView.destroy()
        }

        super.onDestroy()
    }
}