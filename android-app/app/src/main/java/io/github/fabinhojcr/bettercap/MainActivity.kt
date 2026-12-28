package io.github.fabinhojcr.bettercap

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.view.ViewGroup
import android.webkit.HttpAuthHandler
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val API_PORT = 8081
    private val UI_PORT = 8088
    private val TAG = "Bettercap"
    private var previewServer: AssetServer? = null
    private var mockApiServer: MockApiServer? = null
    private var lastStartupError: String = ""

    private var updateDialog: AlertDialog? = null
    private var updateStatusText: TextView? = null
    private var updateProgressBar: ProgressBar? = null
    @Volatile private var updateInProgress = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            settings.mediaPlaybackRequiresUserGesture = false

            addJavascriptInterface(object {
                @JavascriptInterface
                fun openLog() { runOnUiThread { showLogDialog() } }
                @JavascriptInterface
                fun closeApp() { runOnUiThread { closeAndExit() } }
                @JavascriptInterface
                fun runDiag() {
                    Thread {
                        val out = collectDiagnostics()
                        runOnUiThread {
                            webView.evaluateJavascript("showDiag(" + JSONObject.quote(out) + ");", null)
                        }
                    }.start()
                }
                @JavascriptInterface
                fun checkForApkUpdate() {
                    if (updateInProgress) {
                        runOnUiThread {
                            Toast.makeText(this@MainActivity, "Atualizacao ja em andamento...", Toast.LENGTH_SHORT).show()
                        }
                        return
                    }
                    updateInProgress = true
                    runOnUiThread {
                        try {
                            try { updateDialog?.dismiss() } catch (_: Throwable) {}
                            createUpdateDialog().show()
                            updateDialogUi(null, "Consultando GitHub...", indeterminate = true)
                            Thread { performApkUpdateCheck() }.start()
                        } catch (t: Throwable) {
                            updateInProgress = false
                            Toast.makeText(this@MainActivity, "Erro ao abrir dialogo: ${t.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }, "Android")

            webViewClient = object : WebViewClient() {
                override fun onReceivedHttpAuthRequest(
                    view: WebView?, handler: HttpAuthHandler?,
                    host: String?, realm: String?
                ) { handler?.proceed("user", "pass") }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    Log.i(TAG, "Pagina carregada: " + url)
                    if (url != null && url.startsWith("http://127.0.0.1:$UI_PORT")) {
                        injectHydraHooks()
                    }
                }

                override fun onReceivedError(
                    view: WebView?, errorCode: Int,
                    description: String?, failingUrl: String?
                ) {
                    super.onReceivedError(view, errorCode, description, failingUrl)
                    Log.e(TAG, "Erro no WebView: $errorCode - $description (URL: $failingUrl)")
                }
            }
        }
        setContentView(webView)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    showCloseConfirmation()
                }
            }
        })

        webView.loadDataWithBaseURL("http://127.0.0.1/", buildSplashHtml(), "text/html", "UTF-8", null)

        Thread {
            try {
                val alreadyRunning = waitForPort(API_PORT, 500) && waitForPort(UI_PORT, 500)
                if (alreadyRunning) {
                    updateSplashStatus("Bettercap ja esta rodando...")
                } else {
                    updateSplashStatus("Iniciando motor Bettercap...")
                    val startedWithRoot = startBettercap()

                    if (startedWithRoot) {
                        updateSplashStatus("Aguardando API REST (porta $API_PORT)...")
                        if (!waitForPort(API_PORT, 25000)) {
                            throw RuntimeException("api.rest nao respondeu na porta $API_PORT em 25s")
                        }
                        updateSplashStatus("Carregando interface Hydra (porta $UI_PORT)...")
                        if (!waitForPort(UI_PORT, 15000)) {
                            throw RuntimeException("http.server nao respondeu na porta $UI_PORT em 15s")
                        }
                    } else {
                        updateSplashStatus("Modo visualizacao (sem root)...")
                        startMockApiServer()
                        startPreviewServer()
                        if (!waitForPort(API_PORT, 8000)) {
                            throw RuntimeException("servidor mock nao respondeu na porta $API_PORT")
                        }
                        if (!waitForPort(UI_PORT, 8000)) {
                            throw RuntimeException("servidor de preview nao respondeu na porta $UI_PORT")
                        }
                    }
                }
            } catch (t: Throwable) {
                lastStartupError = t.message ?: "Erro desconhecido"
                Log.e(TAG, "Startup error", t)
                updateSplashError(lastStartupError)
            }

            runOnUiThread { webView.loadUrl("http://127.0.0.1:$UI_PORT/") }
        }.start()
    }

    private fun createUpdateDialog(): AlertDialog {
        val density = resources.displayMetrics.density
        val padH = (24 * density).toInt()
        val padV = (16 * density).toInt()

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV)
        }

        updateStatusText = TextView(this).apply {
            text = "Consultando GitHub..."
            textSize = 14f
        }

        updateProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (16 * density).toInt()
            }
        }

        layout.addView(updateStatusText)
        layout.addView(updateProgressBar)

        val builder = AlertDialog.Builder(this)
            .setTitle("Atualizacao de APK")
            .setView(layout)
            .setCancelable(false)
            .setPositiveButton("OK", null)

        val dialog = builder.create()
        dialog.setOnShowListener {
            val ok = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            if (ok != null) {
                ok.isEnabled = false
                ok.setOnClickListener { dialog.dismiss() }
            }
        }
        updateDialog = dialog
        return dialog
    }

    private fun updateDialogUi(
        percent: Int?,
        message: String,
        enableOk: Boolean = false,
        indeterminate: Boolean = false
    ) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val dialog = updateDialog ?: return@runOnUiThread
            if (!dialog.isShowing) {
                try {
                    dialog.show()
                } catch (_: Throwable) {
                    return@runOnUiThread
                }
            }
            updateStatusText?.text = message
            updateProgressBar?.apply {
                isIndeterminate = indeterminate
                if (!indeterminate && percent != null) {
                    progress = percent.coerceIn(0, 100)
                }
            }
            val ok = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            if (ok != null) {
                ok.isEnabled = enableOk
            }
            if (enableOk) {
                dialog.setCancelable(true)
            }
        }
    }

    private fun launchSystemInstaller(apkFile: File) {
        runOnUiThread {
            try {
                val uri: Uri = FileProvider.getUriForFile(
                    this,
                    "$packageName.fileprovider",
                    apkFile
                )
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
                updateDialogUi(
                    100,
                    "Instalador do Android aberto.\nConfirme a instalacao na tela.",
                    enableOk = true,
                    indeterminate = false
                )
            } catch (t: Throwable) {
                updateDialogUi(
                    null,
                    "Falha ao abrir instalador:\n${t.message ?: "Erro desconhecido"}",
                    enableOk = true,
                    indeterminate = false
                )
            }
        }
    }

    private fun performApkUpdateCheck() {
        try {
            updateDialogUi(null, "Consultando GitHub (releases/latest)...", indeterminate = true)

            val apiUrl = URL("https://api.github.com/repos/fabinhojcr/bettercap/releases/latest")
            val conn = (apiUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("User-Agent", "BettercapAndroidPort")
                setRequestProperty("Accept", "application/vnd.github+json")
                connectTimeout = 15000
                readTimeout = 20000
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            conn.disconnect()

            if (code !in 200..299) {
                throw RuntimeException("GitHub API HTTP $code")
            }

            val json = JSONObject(body)
            val tagName = json.optString("tag_name", "")
            val releaseName = json.optString("name", "")
            val assets = json.optJSONArray("assets")
            var downloadUrl = ""
            var fileName = ""
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    val name = a.optString("name", "")
                    if (name.endsWith(".apk")) {
                        downloadUrl = a.optString("browser_download_url", "")
                        fileName = name
                        break
                    }
                }
            }
            if (downloadUrl.isEmpty()) {
                throw RuntimeException("Nenhum APK encontrado na release '$tagName'")
            }

            val regex = Regex("(\\d+)")
            val remoteBuildFromName = regex.find(releaseName)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val remoteBuildFromTag = regex.find(tagName)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val remoteBuild = if (remoteBuildFromName > 0) remoteBuildFromName else remoteBuildFromTag

            val pInfo = packageManager.getPackageInfo(packageName, 0)
            val currentCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pInfo.versionCode.toLong()
            }

            updateDialogUi(
                null,
                "Instalado: build $currentCode\nGitHub: $remoteBuild ($releaseName)\nVerificando atualizacoes...",
                indeterminate = true
            )

            if (remoteBuild > 0L && remoteBuild <= currentCode) {
                updateDialogUi(
                    100,
                    "Sem atualizacoes.\nInstalado: build $currentCode\nGitHub: $remoteBuild ($releaseName)",
                    enableOk = true,
                    indeterminate = false
                )
                return
            }

            updateDialogUi(0, "Baixando $releaseName ($fileName)...", indeterminate = true)

            val apkFile = File(filesDir, "update.apk")
            if (apkFile.exists()) apkFile.delete()

            val dlConn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("User-Agent", "BettercapAndroidPort")
                connectTimeout = 20000
                readTimeout = 120000
                instanceFollowRedirects = true
            }

            dlConn.inputStream.use { inp ->
                FileOutputStream(apkFile).use { out ->
                    val totalBytes = dlConn.contentLengthLong
                    val buf = ByteArray(64 * 1024)
                    var downloaded = 0L
                    var lastUpdateTime = 0L
                    var lastPercent = -1

                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        downloaded += n

                        val now = System.currentTimeMillis()
                        if (totalBytes > 0) {
                            val percent = ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 100)
                            if (percent != lastPercent && (now - lastUpdateTime >= 150 || percent == 100)) {
                                lastPercent = percent
                                lastUpdateTime = now
                                val dlMb = downloaded / (1024.0 * 1024.0)
                                val totMb = totalBytes / (1024.0 * 1024.0)
                                val msg = String.format(
                                    Locale.getDefault(),
                                    "Baixando %s...\n%.1f MB / %.1f MB (%d%%)",
                                    releaseName, dlMb, totMb, percent
                                )
                                updateDialogUi(percent, msg, indeterminate = false)
                            }
                        } else {
                            if (now - lastUpdateTime >= 250) {
                                lastUpdateTime = now
                                val dlMb = downloaded / (1024.0 * 1024.0)
                                val msg = String.format(
                                    Locale.getDefault(),
                                    "Baixando %s...\n%.1f MB baixados",
                                    releaseName, dlMb
                                )
                                updateDialogUi(null, msg, indeterminate = true)
                            }
                        }
                    }

                    if (totalBytes > 0 && lastPercent < 100) {
                        updateDialogUi(100, "Download concluido.", indeterminate = false)
                    }
                }
            }
            dlConn.disconnect()

            updateDialogUi(
                100,
                "Download concluido.\nPreparando instalacao...",
                enableOk = false,
                indeterminate = false
            )

            val rootOk = trySuCommand("id").ok
            if (rootOk) {
                updateDialogUi(
                    null,
                    "Instalando via root (pm install -r)...",
                    enableOk = false,
                    indeterminate = true
                )
                val res = trySuCommand(
                    "cp \"${apkFile.absolutePath}\" /data/local/tmp/update.apk && " +
                    "chmod 644 /data/local/tmp/update.apk && " +
                    "pm install -r /data/local/tmp/update.apk"
                )
                if (res.ok) {
                    val outTrim = res.output.trim()
                    val extra = if (outTrim.isNotEmpty()) "\n$outTrim" else ""
                    updateDialogUi(
                        100,
                        "Instalacao concluida via root!$extra\nFeche e abra o app para usar a nova versao.",
                        enableOk = true,
                        indeterminate = false
                    )
                } else {
                    updateDialogUi(
                        null,
                        "Falha ao instalar via root:\n${res.output.trim().take(300)}\nAbrindo instalador do Android...",
                        enableOk = false,
                        indeterminate = false
                    )
                    launchSystemInstaller(apkFile)
                }
            } else {
                updateDialogUi(
                    100,
                    "Download concluido.\nAbrindo instalador do Android...",
                    enableOk = false,
                    indeterminate = false
                )
                launchSystemInstaller(apkFile)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Erro na atualizacao APK", t)
            updateDialogUi(
                null,
                "Erro ao verificar/baixar atualizacao:\n${t.message ?: "Erro desconhecido"}",
                enableOk = true,
                indeterminate = false
            )
        } finally {
            updateInProgress = false
        }
    }

    data class SuResult(val ok: Boolean, val binary: String, val exit: Int, val output: String)

    private fun trySuCommand(cmd: String): SuResult {
        val candidates = listOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/su/bin/su",
            "/debug_ramdisk/su",
            "su"
        )
        var last = SuResult(false, "", -1, "nenhum su encontrado")
        for (bin in candidates) {
            try {
                val proc = ProcessBuilder(bin, "-c", cmd)
                    .redirectErrorStream(true)
                    .start()
                val out = proc.inputStream.bufferedReader().readText()
                val exit = proc.waitFor()
                last = SuResult(exit == 0, bin, exit, out)
                if (exit == 0) return last
            } catch (_: Throwable) {
            }
        }
        return last
    }

    private fun collectDiagnostics(): String {
        val sb = StringBuilder()
        sb.appendLine("== DISPOSITIVO ==")
        sb.appendLine("ABIs: " + Build.SUPPORTED_ABIS.joinToString())
        sb.appendLine("Android: " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")")

        sb.appendLine()
        sb.appendLine("== TESTE DE SU ==")
        val idRes = trySuCommand("id")
        sb.appendLine("binario usado: " + idRes.binary)
        sb.appendLine("exit: " + idRes.exit)
        sb.appendLine("saida: " + idRes.output.trim())

        sb.appendLine()
        sb.appendLine("== COMANDO DIAGNOSTICO ==")
        val diagCmd = "echo '--- id ---'; id; " +
                "echo '--- uname ---'; uname -a; " +
                "echo '--- mount local/tmp ---'; mount | grep local/tmp; " +
                "echo '--- ls bettercap ---'; ls -la /data/local/tmp/bettercap 2>&1; " +
                "echo '--- bettercap -version ---'; /data/local/tmp/bettercap -version 2>&1; " +
                "echo '--- ps ---'; ps -A | grep bettercap 2>&1 || echo sem_processo; " +
                "echo '--- log tail ---'; tail -n 40 /data/local/tmp/bettercap.log 2>&1 || echo sem_log"
        val diagRes = trySuCommand(diagCmd)
        sb.appendLine("binario: " + diagRes.binary + " exit: " + diagRes.exit)
        sb.appendLine(diagRes.output.trim())

        if (lastStartupError.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("== ULTIMO ERRO DO APP ==")
            sb.appendLine(lastStartupError)
        }
        return sb.toString()
    }

    override fun onDestroy() {
        try { updateDialog?.dismiss() } catch (_: Throwable) {}
        if (!isChangingConfigurations) {
            stopBettercap()
            try { previewServer?.stop() } catch (_: Throwable) {}
            try { mockApiServer?.stop() } catch (_: Throwable) {}
        }
        super.onDestroy()
    }

    private fun stopBettercap() {
        trySuCommand("pkill bettercap 2>&1 || killall bettercap 2>&1 || true")
    }

    private fun closeAndExit() {
        stopBettercap()
        try { previewServer?.stop() } catch (_: Throwable) {}
        try { mockApiServer?.stop() } catch (_: Throwable) {}
        finish()
    }

    private fun showCloseConfirmation() {
        AlertDialog.Builder(this)
            .setTitle("Fechar Bettercap?")
            .setMessage("O motor Bettercap sera encerrado e o app fechado.")
            .setPositiveButton("Fechar") { _, _ -> closeAndExit() }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun injectHydraHooks() {
        val js = """
            (function(){
                if (document.getElementById('android-close-btn') === null) {
                    var btn=document.createElement('button');
                    btn.id='android-close-btn';
                    btn.textContent='\u2715';
                    btn.title='Fechar app';
                    btn.style.cssText='position:fixed;bottom:12px;right:12px;z-index:2147483647;width:44px;height:44px;border-radius:50%;background:rgba(200,50,50,0.9);color:#fff;border:none;font-size:20px;font-weight:bold;box-shadow:0 2px 8px rgba(0,0,0,0.5);cursor:pointer;opacity:0.85;';
                    btn.onclick=function(){ Android.closeApp(); };
                    document.body.appendChild(btn);
                }
                if (window.__bcUpdateHooked) return;
                window.__bcUpdateHooked = true;
                var origOpen = XMLHttpRequest.prototype.open;
                var origSend = XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.open = function(method, url) {
                    this.__bcMethod = method;
                    this.__bcUrl = url;
                    return origOpen.apply(this, arguments);
                };
                XMLHttpRequest.prototype.send = function(body) {
                    try {
                        if (this.__bcMethod && String(this.__bcMethod).toUpperCase() === 'POST'
                            && this.__bcUrl && String(this.__bcUrl).indexOf('/api/session') !== -1
                            && body && String(body).indexOf('update.check') !== -1) {
                            if (window.Android && Android.checkForApkUpdate) {
                                Android.checkForApkUpdate();
                            }
                        }
                    } catch(e) {}
                    return origSend.apply(this, arguments);
                };
                if (window.fetch) {
                    var origFetch = window.fetch;
                    window.fetch = function(input, init) {
                        try {
                            var url = typeof input === 'string' ? input : (input && input.url) || '';
                            var body = init && init.body ? String(init.body) : '';
                            if (url.indexOf('/api/session') !== -1 && body.indexOf('update.check') !== -1) {
                                if (window.Android && Android.checkForApkUpdate) {
                                    Android.checkForApkUpdate();
                                }
                            }
                        } catch(e) {}
                        return origFetch.apply(this, arguments);
                    };
                }

                function sendCommand(cmd) {
                    var auth = 'Basic ' + btoa('user:pass');
                    fetch('http://127.0.0.1:8081/api/session', {
                        method: 'POST',
                        headers: {
                            'Content-Type': 'application/json',
                            'Authorization': auth
                        },
                        body: JSON.stringify({ cmd: cmd })
                    }).then(function(r){ return r.text(); })
                      .then(function(t){ console.log('CMD: ' + t); })
                      .catch(function(e){ console.error('CMD erro: ' + e); });
                }

                function removeOldExtras() {
                    var oldSpan = document.getElementById('bc-extra-buttons');
                    if (oldSpan && oldSpan.parentNode) oldSpan.parentNode.removeChild(oldSpan);
                    var oldLis = document.querySelectorAll('li[data-bc-extra="1"]');
                    for (var k = 0; k < oldLis.length; k++) {
                        if (oldLis[k].parentNode) oldLis[k].parentNode.removeChild(oldLis[k]);
                    }
                }

                function addToolbarButtons() {
                    var header = document.querySelector('ui-main-header');
                    if (!header) return false;

                    var navs = header.querySelectorAll('ul.navbar-nav');
                    var targetNav = null;
                    var maxCount = 0;
                    for (var i = 0; i < navs.length; i++) {
                        if (navs[i].children.length > maxCount) {
                            maxCount = navs[i].children.length;
                            targetNav = navs[i];
                        }
                    }
                    if (!targetNav) return false;

                    if (document.getElementById('bc-btn-http-li')) return true;

                    var firstIcon = targetNav.querySelector('i');
                    var prefix = 'fa';
                    if (firstIcon && firstIcon.className) {
                        var cls = (' ' + firstIcon.className + ' ');
                        if (cls.indexOf(' fas ') !== -1) prefix = 'fas';
                        else if (cls.indexOf(' far ') !== -1) prefix = 'far';
                        else if (cls.indexOf(' fa ') !== -1) prefix = 'fa';
                    }

                    var sampleLi = null;
                    for (var s = 0; s < targetNav.children.length; s++) {
                        var ch = targetNav.children[s];
                        if (ch.tagName === 'LI' && ch.querySelector('a.nav-link')) {
                            var txt = (ch.textContent || '').trim();
                            if (txt !== 'Logout' && txt !== 'Advanced' && txt !== 'Caplets') {
                                sampleLi = ch;
                                break;
                            }
                        }
                    }

                    var btns = [
                        { id: 'bc-btn-http',  icon: 'fa-exchange-alt', cmd: 'http.proxy', title: 'http.proxy on/off' },
                        { id: 'bc-btn-sniff', icon: 'fa-eye',          cmd: 'net.sniff',  title: 'net.sniff on/off' },
                        { id: 'bc-btn-arp',   icon: 'fa-crosshairs',   cmd: 'arp.spoof',  title: 'arp.spoof on/off' },
                        { id: 'bc-btn-dns',   icon: 'fa-server',       cmd: 'dns.spoof',  title: 'dns.spoof on/off' }
                    ];

                    var logoutLi = null;
                    for (var j = targetNav.children.length - 1; j >= 0; j--) {
                        var c = targetNav.children[j];
                        if (c.tagName === 'LI' && c.textContent && c.textContent.indexOf('Logout') !== -1) {
                            logoutLi = c;
                            break;
                        }
                    }

                    btns.forEach(function(b) {
                        var li;
                        if (sampleLi) {
                            li = sampleLi.cloneNode(true);
                        } else {
                            li = document.createElement('li');
                            li.className = 'nav-item';
                        }
                        li.id = b.id + '-li';
                        li.setAttribute('data-bc-extra', '1');
                        li.style.cursor = 'pointer';

                        var a = li.querySelector('a.nav-link');
                        if (!a) {
                            a = document.createElement('a');
                            a.className = 'nav-link';
                            li.appendChild(a);
                        }
                        a.removeAttribute('href');
                        a.setAttribute('href', '#');
                        a.title = b.title;
                        a.setAttribute('data-state', 'off');
                        a.style.opacity = '0.45';

                        while (a.firstChild) a.removeChild(a.firstChild);
                        var icon = document.createElement('i');
                        icon.className = prefix + ' ' + b.icon;
                        a.appendChild(icon);

                        var badge = li.querySelector('.badge');
                        if (badge && badge.parentNode) badge.parentNode.removeChild(badge);

                        a.addEventListener('click', function(e) {
                            e.preventDefault();
                            e.stopPropagation();
                            var state = a.getAttribute('data-state') || 'off';
                            var next = (state === 'off') ? 'on' : 'off';
                            a.setAttribute('data-state', next);
                            a.style.opacity = (next === 'on') ? '1' : '0.45';
                            sendCommand(b.cmd + ' ' + next);
                        });

                        if (logoutLi && logoutLi.parentNode === targetNav) {
                            targetNav.insertBefore(li, logoutLi);
                        } else {
                            targetNav.appendChild(li);
                        }
                    });

                    return true;
                }

                removeOldExtras();
                var attempts = 0;
                var timer = setInterval(function() {
                    if (addToolbarButtons()) {
                        clearInterval(timer);
                    } else {
                        attempts++;
                        if (attempts > 120) clearInterval(timer);
                    }
                }, 500);

                if (window.MutationObserver) {
                    var observer = new MutationObserver(function() {
                        addToolbarButtons();
                    });
                    observer.observe(document.body, { childList: true, subtree: true });
                }
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun showLogDialog() {
        Thread {
            val res = trySuCommand("tail -100 /data/local/tmp/bettercap.log 2>/dev/null || echo '(log vazio)'")
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle("bettercap.log")
                    .setMessage(res.output)
                    .setPositiveButton("OK", null)
                    .show()
            }
        }.start()
    }

    private inner class AssetServer(port: Int) : NanoHTTPD(port) {
        override fun serve(session: IHTTPSession): Response {
            var path = session.uri
            if (path == "/" || path.isEmpty()) path = "/index.html"
            val clean = path.removePrefix("/")
            val mime = when {
                clean.endsWith(".html") -> "text/html"
                clean.endsWith(".js") -> "application/javascript"
                clean.endsWith(".css") -> "text/css"
                clean.endsWith(".png") -> "image/png"
                clean.endsWith(".jpg") || clean.endsWith(".jpeg") -> "image/jpeg"
                clean.endsWith(".svg") -> "image/svg+xml"
                clean.endsWith(".json") -> "application/json"
                clean.endsWith(".ico") -> "image/x-icon"
                clean.endsWith(".woff") -> "font/woff"
                clean.endsWith(".woff2") -> "font/woff2"
                clean.endsWith(".ttf") -> "font/ttf"
                clean.endsWith(".map") -> "application/json"
                else -> "application/octet-stream"
            }
            return try {
                val bytes = assets.open("ui/$clean").use { it.readBytes() }
                newFixedLengthResponse(Response.Status.OK, mime, ByteArrayInputStream(bytes), bytes.size.toLong())
            } catch (_: Throwable) {
                try {
                    val bytes = assets.open("ui/index.html").use { it.readBytes() }
                    newFixedLengthResponse(Response.Status.OK, "text/html", ByteArrayInputStream(bytes), bytes.size.toLong())
                } catch (e: Throwable) {
                    newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found")
                }
            }
        }
    }

    private inner class MockApiServer(port: Int) : NanoHTTPD(port) {
        private fun withCors(resp: Response): Response {
            resp.addHeader("Access-Control-Allow-Origin", "*")
            resp.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            resp.addHeader("Access-Control-Allow-Headers", "Content-Type, Authorization")
            return resp
        }

        override fun serve(session: IHTTPSession): Response {
            if (session.method == Method.OPTIONS) {
                return withCors(newFixedLengthResponse(Response.Status.OK, "text/plain", ""))
            }
            val uri = session.uri
            return when {
                uri == "/api/session" && session.method == Method.GET ->
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json", loadMockSession()))
                uri == "/api/session" && session.method == Method.POST -> {
                    val body = HashMap<String, String>()
                    try { session.parseBody(body) } catch (_: Throwable) {}
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json", "{\"success\":true}"))
                }
                uri.startsWith("/api/events") ->
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json", "[]"))
                uri.startsWith("/api/") ->
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json", "{}"))
                else ->
                    withCors(newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found"))
            }
        }
    }

    private fun loadMockSession(): String {
        return try {
            assets.open("mock_session.json").use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (_: Throwable) {
            "{\"version\":\"2.43.0\",\"os\":\"android\",\"arch\":\"amd64\",\"active\":true,\"modules\":[],\"lan\":{\"hosts\":[]}}"
        }
    }

    private fun startMockApiServer() {
        try {
            mockApiServer?.stop()
            mockApiServer = MockApiServer(API_PORT).also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
            Log.i(TAG, "Servidor mock da API iniciado na porta $API_PORT")
        } catch (t: Throwable) {
            Log.e(TAG, "Erro ao iniciar servidor mock da API", t)
            throw t
        }
    }

    private fun startPreviewServer() {
        try {
            previewServer?.stop()
            previewServer = AssetServer(UI_PORT).also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
            Log.i(TAG, "Servidor de preview iniciado na porta $UI_PORT")
        } catch (t: Throwable) {
            Log.e(TAG, "Erro ao iniciar servidor de preview", t)
            throw t
        }
    }

    private fun updateSplashStatus(text: String) {
        runOnUiThread {
            val escaped = text.replace("'", "\\'")
            webView.evaluateJavascript(
                "var el=document.getElementById('status'); if(el) el.innerText='$escaped';", null
            )
        }
    }

    private fun updateSplashError(text: String) {
        runOnUiThread {
            val escaped = text.replace("'", "\\'")
            webView.evaluateJavascript(
                "var sp=document.getElementById('spinner'); if(sp) sp.style.display='none';" +
                "var el=document.getElementById('status'); if(el){ el.innerText='Erro: $escaped'; el.style.color='#ff6b6b'; }",
                null
            )
        }
    }

    private fun buildSplashHtml(): String {
        var logoDataUri = ""
        try {
            assets.open("ui/assets/images/logo.png").use { inp ->
                val bytes = inp.readBytes()
                logoDataUri = "data:image/png;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
            }
        } catch (_: Throwable) {}

        val imgTag = if (logoDataUri.isNotEmpty())
            "<img class='logo' src='$logoDataUri' alt='Bettercap' />" else ""

        return "<!DOCTYPE html><html><head><meta charset='utf-8'>" +
                "<meta name='viewport' content='width=device-width, initial-scale=1'>" +
                "<style>" +
                "html,body{margin:0;padding:0;height:100%;background:#111315;color:#e8eaed;" +
                "font-family:monospace,sans-serif;display:flex;align-items:center;justify-content:center;}" +
                ".wrap{text-align:center;padding:24px;max-width:85%;}" +
                ".logo{width:120px;height:120px;object-fit:contain;margin-bottom:16px;}" +
                "h1{font-size:1.4rem;color:#00d492;margin:0 0 6px 0;letter-spacing:1px;}" +
                ".credit{font-size:0.95rem;color:#9aa0a6;margin-bottom:22px;}" +
                ".spinner{width:32px;height:32px;border:3px solid #2a2e33;border-top-color:#00d492;" +
                "border-radius:50%;animation:spin 1s linear infinite;margin:0 auto 14px auto;}" +
                "@keyframes spin{to{transform:rotate(360deg);}}" +
                "#status{font-size:0.9rem;color:#bdc1c6;margin-bottom:16px;}" +
                ".btn{background:#1e2127;color:#00d492;border:1px solid #00d492;padding:8px 18px;" +
                "border-radius:6px;font-family:inherit;font-size:0.85rem;cursor:pointer;margin:4px;}" +
                ".btn:active{background:#00d492;color:#111315;}" +
                ".btn-danger{background:#3a1e1e;color:#ff6b6b;border-color:#ff6b6b;}" +
                ".btn-danger:active{background:#ff6b6b;color:#111315;}" +
                "#diagOverlay{display:none;position:fixed;inset:0;background:#0d0f12;color:#e8eaed;z-index:99999;" +
                "padding:16px;overflow:auto;text-align:left;}" +
                "#diagOverlay pre{white-space:pre-wrap;word-break:break-word;font-size:0.8rem;margin:8px 0;}" +
                "</style>" +
                "<script>" +
                "function showDiag(txt){ var o=document.getElementById('diagOverlay');" +
                "document.getElementById('diagText').innerText=txt; o.style.display='block'; }" +
                "function hideDiag(){ document.getElementById('diagOverlay').style.display='none'; }" +
                "</script>" +
                "</head><body>" +
                "<div class='wrap'>" +
                imgTag +
                "<h1>Bettercap</h1>" +
                "<div class='credit'>Port Android por Fabinhojcr</div>" +
                "<div id='spinner' class='spinner'></div>" +
                "<div id='status'>Preparando ambiente...</div>" +
                "<div>" +
                "<button class='btn' onclick='Android.openLog()'>Ver log</button>" +
                "<button class='btn' onclick='Android.runDiag()'>Diagnostico root</button>" +
                "<button class='btn btn-danger' onclick='Android.closeApp()'>Fechar app</button>" +
                "</div>" +
                "</div>" +
                "<div id='diagOverlay'>" +
                "<button class='btn' onclick='hideDiag()'>Voltar</button>" +
                "<pre id='diagText'></pre>" +
                "</div>" +
                "</body></html>"
    }

    private fun copyAssetDir(assetPath: String, destDir: File) {
        val children = assets.list(assetPath) ?: return
        if (children.isEmpty()) {
            destDir.parentFile?.mkdirs()
            assets.open(assetPath).use { inp -> destDir.outputStream().use { out -> inp.copyTo(out) } }
        } else {
            destDir.mkdirs()
            for (child in children) copyAssetDir("$assetPath/$child", File(destDir, child))
        }
    }

    private fun pickBinaryAsset(): String {
        for (abi in Build.SUPPORTED_ABIS) {
            when {
                abi.startsWith("arm64") -> return "bettercap_android_arm64"
                abi.startsWith("x86_64") -> return "bettercap_android_x86_64"
            }
        }
        throw RuntimeException("ABI nao suportada: " + Build.SUPPORTED_ABIS.joinToString())
    }

    private fun startBettercap(): Boolean {
        val assetName = pickBinaryAsset()
        val cacheBin = File(cacheDir, assetName)
        assets.open(assetName).use { inp -> cacheBin.outputStream().use { out -> inp.copyTo(out) } }
        cacheBin.setExecutable(true, false)

        val cacheUi = File(cacheDir, "ui")
        cacheUi.deleteRecursively()
        copyAssetDir("ui", cacheUi)

        val caplet = File(cacheDir, "bettercap-ui.cap")
        caplet.writeText(
            "set api.rest.address 127.0.0.1\n" +
            "set api.rest.port $API_PORT\n" +
            "set api.rest.username user\n" +
            "set api.rest.password pass\n" +
            "set http.server.address 127.0.0.1\n" +
            "set http.server.port $UI_PORT\n" +
            "set http.server.path /data/local/tmp/ui\n" +
            "set https.server.certificate /data/local/tmp/bettercap-httpd.cert.pem\n" +
            "set https.server.key /data/local/tmp/bettercap-httpd.key.pem\n" +
            "set https.proxy.certificate /data/local/tmp/bettercap-ca.cert.pem\n" +
            "set https.proxy.key /data/local/tmp/bettercap-ca.key.pem\n" +
            "set dns.proxy.certificate /data/local/tmp/bettercap-ca.cert.pem\n" +
            "set dns.proxy.key /data/local/tmp/bettercap-ca.key.pem\n" +
            "set zerogod.advertise.certificate /data/local/tmp/bettercap-zerogod.cert.pem\n" +
            "set zerogod.advertise.key /data/local/tmp/bettercap-zerogod.key.pem\n" +
            "set wifi.handshakes.file /data/local/tmp/bettercap-wifi-handshakes.pcap\n" +
            "api.rest on\n" +
            "http.server on\n"
        )

        val cmd = "pkill -9 -x bettercap 2>/dev/null || true; " +
                "sleep 2; " +
                "mkdir -p /data/local/tmp/home /data/local/tmp/caplets /data/local/tmp/ui 2>/dev/null || true; " +
                "rm -f /data/local/tmp/bettercap 2>/dev/null || true; " +
                "rm -rf /data/local/tmp/ui 2>/dev/null || true; " +
                "cp ${cacheBin.absolutePath} /data/local/tmp/bettercap && " +
                "chmod 700 /data/local/tmp/bettercap && " +
                "cp -r ${cacheUi.absolutePath} /data/local/tmp/ui && " +
                "chmod -R 755 /data/local/tmp/ui && " +
                "cp ${caplet.absolutePath} /data/local/tmp/bettercap-ui.cap && " +
                "cd /data/local/tmp && " +
                "export HOME=/data/local/tmp/home && " +
                "/data/local/tmp/bettercap -version || { echo EXEC_FAIL; exit 1; }; " +
                "GW=\$(ip route 2>/dev/null | awk '/^default/ {print \$3; exit}'); " +
                "[ -z \"\$GW\" ] && GW=192.168.1.1; " +
                "echo \"gateway=\$GW\" > /data/local/tmp/bettercap.log; " +
                "( /data/local/tmp/bettercap -no-history -caplets-path /data/local/tmp/caplets -gateway-override \$GW -caplet /data/local/tmp/bettercap-ui.cap >> /data/local/tmp/bettercap.log 2>&1 < /dev/null & ) && " +
                "echo started"

        val res = trySuCommand(cmd)
        Log.i(TAG, "asset=$assetName suRes ok=${res.ok} bin=${res.binary} exit=${res.exit} output=${res.output}")
        if (!res.ok) {
            lastStartupError = "su falhou (bin=${res.binary}, exit=${res.exit}): ${res.output.trim()}"
            return false
        }
        if (!res.output.contains("started")) {
            lastStartupError = "comando nao retornou 'started': ${res.output.trim()}"
            return false
        }
        return true
    }

    private fun waitForPort(port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                Socket("127.0.0.1", port).use { return true }
            } catch (_: Exception) { Thread.sleep(250) }
        }
        return false
    }
}
