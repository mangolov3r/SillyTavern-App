package com.personal.sillytavern

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val serverUrl = "http://127.0.0.1:8000"
    private val githubLatestReleaseApi =
        "https://api.github.com/repos/mangolov3r/SillyTavern-App/releases/latest"

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestNotificationPermission()
        createAlertChannel()
        startKeepAliveService()

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
        }

        // JS Bridge for SillyTavern Extension (Notifications + Theme Color Sync + Manual Update Check)
        webView.addJavascriptInterface(STBridge(), "STAndroid")

        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectThemeObserver()
            }
        }

        webView.loadUrl(serverUrl)

        // Check GitHub Releases for app updates
        checkForUpdates(silentIfLatest = true)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    moveTaskToBack(true) // Back button minimizes instead of killing server session
                }
            }
        })
    }

    private fun getInstalledVersionCode(): Long {
        val info = packageManager.getPackageInfo(packageName, 0)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    private fun checkForUpdates(silentIfLatest: Boolean) {
        Thread {
            try {
                val conn = (URL(githubLatestReleaseApi).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "SillyTavern-App-Updater")
                    connectTimeout = 8000
                    readTimeout = 8000
                }

                if (conn.responseCode != 200) {
                    if (!silentIfLatest) {
                        runOnUiThread {
                            Toast.makeText(this, "업데이트 확인 실패 (HTTP ${conn.responseCode})", Toast.LENGTH_SHORT).show()
                        }
                    }
                    return@Thread
                }

                val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                val tagName = json.optString("tag_name", "")
                val remoteCode = tagName.substringAfterLast(".").toLongOrNull() ?: 0L
                val currentCode = getInstalledVersionCode()

                val assets = json.optJSONArray("assets")
                var apkUrl: String? = null
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.getJSONObject(i)
                        val name = asset.optString("name", "")
                        if (name.endsWith(".apk")) {
                            apkUrl = asset.optString("browser_download_url", null)
                            break
                        }
                    }
                }

                if (remoteCode > currentCode && !apkUrl.isNullOrBlank()) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            AlertDialog.Builder(this)
                                .setTitle("새 업데이트 있음 ($tagName)")
                                .setMessage("최신 버전의 SillyTavern 앱이 있습니다. 지금 업데이트할까요?")
                                .setPositiveButton("업데이트") { _, _ ->
                                    downloadAndInstallApk(apkUrl)
                                }
                                .setNegativeButton("나중에", null)
                                .show()
                        }
                    }
                } else if (!silentIfLatest) {
                    runOnUiThread {
                        Toast.makeText(this, "현재 최신 버전입니다.", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                if (!silentIfLatest) {
                    runOnUiThread {
                        Toast.makeText(this, "업데이트 확인 중 오류: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }.start()
    }

    private fun downloadAndInstallApk(apkUrl: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            Toast.makeText(this, "먼저 '이 출처의 앱 허용'을 켜주세요.", Toast.LENGTH_LONG).show()
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName")
            )
            startActivity(settingsIntent)
            return
        }

        Toast.makeText(this, "업데이트 다운로드 중...", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val apkFile = File(cacheDir, "update.apk")
                if (apkFile.exists()) apkFile.delete()

                val conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15000
                    readTimeout = 30000
                }
                conn.inputStream.use { input ->
                    apkFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }

                runOnUiThread {
                    val apkUri = FileProvider.getUriForFile(
                        this,
                        "$packageName.fileprovider",
                        apkFile
                    )
                    val installIntent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(apkUri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(installIntent)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "다운로드 실패: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun injectThemeObserver() {
        val js = """
            (function() {
                function syncTheme() {
                    try {
                        const bg = getComputedStyle(document.body).backgroundColor || '#1e1e1e';
                        if (window.STAndroid && window.STAndroid.setThemeColor) {
                            window.STAndroid.setThemeColor(bg);
                        }
                    } catch (e) {}
                }
                syncTheme();
                setInterval(syncTheme, 2000);
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun startKeepAliveService() {
        val intent = Intent(this, KeepAliveService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    100
                )
            }
        }
    }

    private fun createAlertChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            ALERT_CHANNEL_ID,
            "SillyTavern 메시지 및 오류 알림",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "아웃풋 도착, 번역 완료 또는 오류 발생 시 팝업 알림을 표시합니다."
        }
        manager.createNotificationChannel(channel)
    }

    inner class STBridge {
        @JavascriptInterface
        fun notify(title: String, body: String) {
            val openIntent = Intent(this@MainActivity, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                this@MainActivity,
                (System.currentTimeMillis() % 10000).toInt(),
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(this@MainActivity, ALERT_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

            val manager = getSystemService(NotificationManager::class.java)
            manager.notify((System.currentTimeMillis() % 100000).toInt(), notification)
        }

        @JavascriptInterface
        fun checkUpdate() {
            runOnUiThread {
                checkForUpdates(silentIfLatest = false)
            }
        }

        @JavascriptInterface
        fun setThemeColor(cssColor: String) {
            runOnUiThread {
                val color = parseCssColor(cssColor) ?: return@runOnUiThread
                window.statusBarColor = color
                window.navigationBarColor = color
                val luminance = (0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)) / 255
                val isLight = luminance > 0.5
                val controller = WindowInsetsControllerCompat(window, window.decorView)
                controller.isAppearanceLightStatusBars = isLight
                controller.isAppearanceLightNavigationBars = isLight
            }
        }

        private fun parseCssColor(css: String): Int? {
            return try {
                val trimmed = css.trim()
                if (trimmed.startsWith("#")) {
                    Color.parseColor(trimmed)
                } else if (trimmed.startsWith("rgb")) {
                    val nums = trimmed.substringAfter("(").substringBefore(")").split(",")
                    val r = nums[0].trim().toInt()
                    val g = nums[1].trim().toInt()
                    val b = nums[2].trim().toInt()
                    Color.rgb(r, g, b)
                } else null
            } catch (e: Exception) {
                null
            }
        }
    }

    companion object {
        const val ALERT_CHANNEL_ID = "st_alert_channel"
    }
}
