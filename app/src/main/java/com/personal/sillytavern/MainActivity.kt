package com.personal.sillytavern

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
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

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var isUnlocked = false

    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            filePathCallback?.onReceiveValue(uris)
            filePathCallback = null
        }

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

        webView.addJavascriptInterface(STBridge(), "STAndroid")

        // 파일 불러오기(캐릭터 카드 PNG/JSON 업로드)
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                return try {
                    val intent = params?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    fileChooserLauncher.launch(intent)
                    true
                } catch (e: Exception) {
                    filePathCallback = null
                    false
                }
            }
        }

        // 파일 다운로드 (일반 URL + blob: 캐릭터/JSON 저장)
        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (url.startsWith("blob:") || url.startsWith("data:")) {
                val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                downloadBlobViaJs(url, fileName, mimeType ?: "application/octet-stream")
            } else {
                try {
                    val request = DownloadManager.Request(Uri.parse(url)).apply {
                        setMimeType(mimeType)
                        addRequestHeader("cookie", CookieManager.getInstance().getCookie(url))
                        addRequestHeader("User-Agent", userAgent)
                        setTitle(URLUtil.guessFileName(url, contentDisposition, mimeType))
                        setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        setDestinationInExternalPublicDir(
                            Environment.DIRECTORY_DOWNLOADS,
                            URLUtil.guessFileName(url, contentDisposition, mimeType)
                        )
                    }
                    val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
                    dm.enqueue(request)
                    Toast.makeText(this, "다운로드를 시작했습니다.", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(this, "다운로드 실패: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        // 외부 링크는 기본 브라우저로 열기
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val host = uri.host ?: return false
                return if (host == "127.0.0.1" || host == "localhost") {
                    false
                } else {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                    } catch (_: Exception) { }
                    true
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectThemeObserver()
                injectAsmrAndToggle()
            }
        }

        authenticateAndLoad()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    moveTaskToBack(true)
                }
            }
        })
    }

    private fun authenticateAndLoad() {
        val biometricManager = BiometricManager.from(this)
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL

        if (biometricManager.canAuthenticate(authenticators) != BiometricManager.BIOMETRIC_SUCCESS) {
            // 기기에 잠금(지문/PIN)이 설정되어 있지 않으면 바로 실행
            isUnlocked = true
            webView.loadUrl(serverUrl)
            checkForUpdates(silentIfLatest = true)
            return
        }

        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(this, executor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                super.onAuthenticationSucceeded(result)
                isUnlocked = true
                webView.loadUrl(serverUrl)
                checkForUpdates(silentIfLatest = true)
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                super.onAuthenticationError(errorCode, errString)
                Toast.makeText(this@MainActivity, "인증 취소됨: $errString", Toast.LENGTH_SHORT).show()
                finish()
            }
        })

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle("SillyTavern 잠금 해제")
            .setSubtitle("앱을 열려면 지문 또는 기기 잠금을 인증하세요")
            .setAllowedAuthenticators(authenticators)
            .build()

        prompt.authenticate(promptInfo)
    }

    private fun downloadBlobViaJs(blobUrl: String, fileName: String, mimeType: String) {
        val safeName = fileName.replace("'", "")
        val safeMime = mimeType.replace("'", "")
        val js = """
            (async function() {
                try {
                    const res = await fetch('$blobUrl');
                    const blob = await res.blob();
                    const reader = new FileReader();
                    reader.onloadend = function() {
                        window.STAndroid.saveBase64File(reader.result, '$safeName', '$safeMime');
                    };
                    reader.readAsDataURL(blob);
                } catch (e) {
                    console.error('Blob download failed', e);
                }
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun getSoundMode(): String {
        val prefs = getSharedPreferences("st_prefs", Context.MODE_PRIVATE)
        return prefs.getString("sound_mode", "asmr") ?: "asmr" // asmr | vibrate | silent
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

    private fun injectAsmrAndToggle() {
        val initialMode = getSoundMode()
        val js = """
            (function() {
                if (window.__stAsmrInstalled) return;
                window.__stAsmrInstalled = true;

                let mode = '$initialMode'; // asmr | vibrate | silent
                let audioCtx = null;

                function ensureCtx() {
                    if (!audioCtx) {
                        const AC = window.AudioContext || window.webkitAudioContext;
                        if (AC) audioCtx = new AC();
                    }
                    if (audioCtx && audioCtx.state === 'suspended') {
                        audioCtx.resume().catch(() => {});
                    }
                }

                // 부드러운 ASMR 타건음 / 클릭음 합성
                function playAsmr(type) {
                    if (mode === 'silent') return;
                    if (mode === 'vibrate') {
                        if (window.STAndroid && window.STAndroid.vibrate) {
                            window.STAndroid.vibrate(type === 'key' ? 12 : 20);
                        }
                        return;
                    }
                    try {
                        ensureCtx();
                        if (!audioCtx) return;
                        const now = audioCtx.currentTime;
                        const osc = audioCtx.createOscillator();
                        const gain = audioCtx.createGain();
                        const filter = audioCtx.createBiquadFilter();

                        if (type === 'key') {
                            // 낮은 톤의 부드러운 기계식/우드 타건음
                            osc.type = 'triangle';
                            osc.frequency.setValueAtTime(160 + Math.random() * 40, now);
                            osc.frequency.exponentialRampToValueAtTime(55, now + 0.045);
                            filter.type = 'lowpass';
                            filter.frequency.setValueAtTime(650, now);
                            gain.gain.setValueAtTime(0.08, now);
                            gain.gain.exponentialRampToValueAtTime(0.001, now + 0.05);
                            osc.connect(filter);
                            filter.connect(gain);
                            gain.connect(audioCtx.destination);
                            osc.start(now);
                            osc.stop(now + 0.055);
                        } else {
                            // 톡 하는 맑은 물방울/버튼 클릭 ASMR
                            osc.type = 'sine';
                            osc.frequency.setValueAtTime(420, now);
                            osc.frequency.exponentialRampToValueAtTime(180, now + 0.035);
                            gain.gain.setValueAtTime(0.06, now);
                            gain.gain.exponentialRampToValueAtTime(0.001, now + 0.04);
                            osc.connect(gain);
                            gain.connect(audioCtx.destination);
                            osc.start(now);
                            osc.stop(now + 0.045);
                        }
                    } catch (e) {}
                }

                document.addEventListener('keydown', () => playAsmr('key'), true);
                document.addEventListener('click', (e) => {
                    if (e.target && e.target.id === '__st_asmr_btn') return;
                    if (e.target && e.target.closest('button, a, .menu_button, .fa-solid, .interactable')) {
                        playAsmr('tap');
                    }
                }, true);

                // 우측 하단 작은 사운드/진동/무음 토글 버튼
                const labels = { asmr: '🔊', vibrate: '📳', silent: '🔇' };
                const btn = document.createElement('button');
                btn.id = '__st_asmr_btn';
                btn.textContent = labels[mode] || '🔊';
                btn.style.cssText = 'position:fixed;right:12px;bottom:72px;z-index:99999;width:36px;height:36px;border-radius:50%;border:1px solid rgba(255,255,255,0.25);background:rgba(0,0,0,0.45);color:#fff;font-size:16px;backdrop-filter:blur(6px);display:flex;align-items:center;justify-content:center;padding:0;';
                btn.addEventListener('click', (e) => {
                    e.stopPropagation();
                    mode = mode === 'asmr' ? 'vibrate' : (mode === 'vibrate' ? 'silent' : 'asmr');
                    btn.textContent = labels[mode];
                    if (window.STAndroid && window.STAndroid.setSoundMode) {
                        window.STAndroid.setSoundMode(mode);
                    }
                    playAsmr('tap');
                });
                document.body.appendChild(btn);
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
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
                                .setPositiveButton("업데이트") { _, _ -> downloadAndInstallApk(apkUrl) }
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
                    apkFile.outputStream().use { output -> input.copyTo(output) }
                }

                runOnUiThread {
                    val apkUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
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
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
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
        fun saveBase64File(dataUrl: String, fileName: String, mimeType: String) {
            try {
                val base64 = dataUrl.substringAfter(",")
                val bytes = Base64.decode(base64, Base64.DEFAULT)
                val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val file = File(downloadsDir, fileName.ifBlank { "sillytavern_export.json" })
                file.writeBytes(bytes)
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "저장 완료: Download/${file.name}", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "파일 저장 실패: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        @JavascriptInterface
        fun setSoundMode(mode: String) {
            getSharedPreferences("st_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString("sound_mode", mode)
                .apply()
        }

        @JavascriptInterface
        fun vibrate(ms: Long) {
            try {
                val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager
                    vm.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    getSystemService(VIBRATOR_SERVICE) as Vibrator
                }
                vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            } catch (_: Exception) { }
        }

        @JavascriptInterface
        fun checkUpdate() {
            runOnUiThread { checkForUpdates(silentIfLatest = false) }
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
                    Color.rgb(nums[0].trim().toInt(), nums[1].trim().toInt(), nums[2].trim().toInt())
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
