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
import android.view.View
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
    private var hooksInjected = false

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

            isFocusable = true
            isFocusableInTouchMode = true
            requestFocus(View.FOCUS_DOWN)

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
                    if (url != null && url.startsWith("http://127.0.0.1:$UI_PORT") && !hooksInjected) {
                        hooksInjected = true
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
                "echo '--- ls replace.js ---'; ls -la /data/local/tmp/replace.js 2>&1; " +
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

                function injectStyle() {
                    if (document.getElementById('bc-extra-style')) return;
                    var st = document.createElement('style');
                    st.id = 'bc-extra-style';
                    st.textContent =
                        '.bc-extra-on { color: #4da6ff !important; } ' +
                        '.bc-extra-on i { color: #4da6ff !important; } ' +
                        'ui-main-header ul.navbar-nav { flex-wrap: wrap !important; } ' +
                        'ui-main-header ul.navbar-nav li.nav-item { position: relative !important; } ' +
                        'ui-main-header ul.navbar-nav li.nav-item > a.nav-link { ' +
                        '  display: flex !important; flex-direction: column !important; ' +
                        '  align-items: center !important; justify-content: flex-start !important; ' +
                        '  text-align: center !important; padding: 4px 5px !important; ' +
                        '  min-width: 50px !important; height: auto !important; line-height: 1.15 !important; ' +
                        '} ' +
                        'ui-main-header ul.navbar-nav li.nav-item > a.nav-link > i { ' +
                        '  margin: 0 0 3px 0 !important; font-size: 18px !important; display: inline-block !important; ' +
                        '} ' +
                        'ui-main-header ul.navbar-nav li.nav-item > a.nav-link .nav-text { ' +
                        '  display: block !important; visibility: visible !important; opacity: 1 !important; ' +
                        '  font-size: 10px !important; line-height: 1.1 !important; color: inherit !important; ' +
                        '  margin: 0 !important; padding: 0 !important; white-space: nowrap !important; ' +
                        '}';
                    document.head.appendChild(st);
                }

                function removeOldExtras() {
                    var oldSpan = document.getElementById('bc-extra-buttons');
                    if (oldSpan && oldSpan.parentNode) oldSpan.parentNode.removeChild(oldSpan);
                    var olds = document.querySelectorAll('li[data-bc-extra]');
                    for (var i = 0; i < olds.length; i++) {
                        if (olds[i].getAttribute('data-bc-extra') !== 'v5') {
                            if (olds[i].parentNode) olds[i].parentNode.removeChild(olds[i]);
                        }
                    }
                }

                function findTargetNav(header) {
                    var navs = header.querySelectorAll('ul.navbar-nav');
                    var best = null;
                    for (var i = 0; i < navs.length; i++) {
                        if ((navs[i].textContent || '').indexOf('Advanced') !== -1 ||
                            (navs[i].innerHTML || '').indexOf('fa-cogs') !== -1 ||
                            (navs[i].innerHTML || '').indexOf('fa-cog') !== -1) {
                            return navs[i];
                        }
                        if (!best || navs[i].querySelectorAll('li').length > best.querySelectorAll('li').length) {
                            best = navs[i];
                        }
                    }
                    return best;
                }

                function findAdvancedLi(nav) {
                    var lis = nav.querySelectorAll('li');
                    for (var i = 0; i < lis.length; i++) {
                        var t = (lis[i].textContent || '').trim();
                        var html = lis[i].innerHTML || '';
                        if (t.indexOf('Advanced') !== -1 || html.indexOf('fa-cog') !== -1) return lis[i];
                    }
                    return null;
                }

                function getLiLabel(li) {
                    var a = li.querySelector('a') || li;
                    var nt = a.querySelector('.nav-text');
                    if (nt && (nt.textContent || '').trim().length > 0) return (nt.textContent || '').trim();
                    var spans = a.querySelectorAll('span');
                    for (var i = 0; i < spans.length; i++) {
                        var sp = spans[i];
                        if (sp.className && String(sp.className).indexOf('badge') !== -1) continue;
                        if (sp.querySelector('i')) continue;
                        var t = (sp.textContent || '').trim();
                        if (t) return t;
                    }
                    var clone = li.cloneNode(true);
                    var badges = clone.querySelectorAll('.badge, .badge-pill, [class*="badge"]');
                    for (var b = 0; b < badges.length; b++) {
                        if (badges[b].parentNode) badges[b].parentNode.removeChild(badges[b]);
                    }
                    var icons = clone.querySelectorAll('i');
                    for (var j = 0; j < icons.length; j++) {
                        if (icons[j].parentNode) icons[j].parentNode.removeChild(icons[j]);
                    }
                    return (clone.textContent || '').trim();
                }

                function findSampleLi(nav, advancedLi) {
                    var preferred = ['Events', 'LAN', 'Caplets', 'GPS', 'CAN', 'WiFi'];
                    var lis = nav.querySelectorAll('li');
                    for (var p = 0; p < preferred.length; p++) {
                        for (var i = 0; i < lis.length; i++) {
                            if (lis[i] === advancedLi) continue;
                            if (getLiLabel(lis[i]) === preferred[p] && lis[i].querySelector('a')) {
                                return lis[i];
                            }
                        }
                    }
                    for (var j = 0; j < lis.length; j++) {
                        if (lis[j] === advancedLi) continue;
                        var txt = getLiLabel(lis[j]);
                        var html = lis[j].innerHTML || '';
                        if (lis[j].querySelector('a') && txt !== 'Advanced' && txt !== 'Logout') {
                            return lis[j];
                        }
                        if (lis[j].querySelector('a') && html.indexOf('fa-') !== -1 && html.indexOf('fa-cog') === -1 && html.indexOf('fa-sign-out') === -1) {
                            return lis[j];
                        }
                    }
                    return null;
                }

                function iconPrefixFrom(iconEl) {
                    var prefix = 'fa';
                    if (!iconEl || !iconEl.className) return prefix;
                    var cls = ' ' + iconEl.className + ' ';
                    if (cls.indexOf(' fa-solid ') !== -1) return 'fa-solid';
                    if (cls.indexOf(' fa-regular ') !== -1) return 'fa-regular';
                    if (cls.indexOf(' fa-brands ') !== -1) return 'fa-brands';
                    if (cls.indexOf(' fas ') !== -1) return 'fas';
                    if (cls.indexOf(' far ') !== -1) return 'far';
                    if (cls.indexOf(' fab ') !== -1) return 'fab';
                    if (cls.indexOf(' fal ') !== -1) return 'fal';
                    if (cls.indexOf(' fa ') !== -1) return 'fa';
                    if (cls.indexOf('fas') !== -1) return 'fas';
                    if (cls.indexOf('far') !== -1) return 'far';
                    if (cls.indexOf('fa-') !== -1) return 'fa';
                    return prefix;
                }

                function replaceIcon(a, prefix, iconClass) {
                    var icon = a.querySelector('i');
                    if (!icon) {
                        icon = document.createElement('i');
                        a.insertBefore(icon, a.firstChild);
                    }
                    var keep = [];
                    var classes = (icon.className || '').split(/\s+/);
                    for (var i = 0; i < classes.length; i++) {
                        var c = classes[i];
                        if (!c) continue;
                        if (c === 'fa' || c === 'fas' || c === 'far' || c === 'fal' || c === 'fab' ||
                            c === 'fa-solid' || c === 'fa-regular' || c === 'fa-brands' ||
                            c === 'fa-light' || c === 'fa-thin' || c === 'fa-duotone') continue;
                        if (c === 'fa-fw' || c === 'fa-2x' || c === 'fa-3x' || c === 'fa-4x' || c === 'fa-5x' ||
                            c === 'fa-spin' || c === 'fa-pulse' || c === 'fa-border' || c === 'fa-inverse' ||
                            c === 'fa-stack' || c === 'fa-li' || c === 'fa-ul' ||
                            c.indexOf('fa-rotate-') === 0 || c.indexOf('fa-flip-') === 0 || c.indexOf('fa-pull-') === 0) {
                            keep.push(c);
                        } else if (c.indexOf('fa-') === 0) {
                            // descarta o glifo antigo
                        } else {
                            keep.push(c);
                        }
                    }
                    icon.className = [prefix, iconClass].concat(keep).join(' ');
                }

                function replaceLabel(a, text) {
                    var labels = a.querySelectorAll('.nav-text');
                    var label = labels.length > 0 ? labels[0] : null;
                    if (!label) {
                        var spans = a.querySelectorAll('span');
                        for (var i = 0; i < spans.length; i++) {
                            var sp = spans[i];
                            if (sp.className && String(sp.className).indexOf('badge') !== -1) continue;
                            if (sp.querySelector('i')) continue;
                            if ((sp.textContent || '').trim().length > 0) {
                                label = sp;
                                break;
                            }
                        }
                    }
                    if (!label) {
                        var divs = a.querySelectorAll('div');
                        for (var d = 0; d < divs.length; d++) {
                            if ((divs[d].textContent || '').trim().length > 0) {
                                label = divs[d];
                                break;
                            }
                        }
                    }
                    if (!label) {
                        label = document.createElement('span');
                        label.className = 'nav-text';
                        a.appendChild(label);
                        var childNodes = Array.prototype.slice.call(a.childNodes);
                        for (var c = 0; c < childNodes.length; c++) {
                            var node = childNodes[c];
                            if (node.nodeType === 3 && node.nodeValue && node.nodeValue.trim().length > 0) {
                                a.removeChild(node);
                            }
                        }
                    }
                    label.className = (label.className ? label.className + ' ' : '') + 'nav-text';
                    label.textContent = text;
                    label.style.display = 'block';
                }

                function removeBadges(li) {
                    var badges = li.querySelectorAll('.badge, .badge-pill, [class*="badge"]');
                    for (var i = 0; i < badges.length; i++) {
                        if (badges[i].parentNode) badges[i].parentNode.removeChild(badges[i]);
                    }
                }

                var nativeLabelMap = {
                    'fa-terminal': 'Events',
                    'fa-sitemap': 'LAN',
                    'fa-network-wired': 'LAN',
                    'fa-wifi': 'WiFi',
                    'fa-bluetooth': 'BLE',
                    'fa-bluetooth-b': 'BLE',
                    'fa-keyboard': 'HID',
                    'fa-car': 'CAN',
                    'fa-globe': 'GPS',
                    'fa-satellite': 'GPS',
                    'fa-scroll': 'Caplets',
                    'fa-file': 'Caplets',
                    'fa-file-alt': 'Caplets',
                    'fa-cogs': 'Advanced',
                    'fa-cog': 'Advanced',
                    'fa-sign-out-alt': 'Logout',
                    'fa-sign-out': 'Logout'
                };

                function labelFromIcon(li) {
                    var icon = li.querySelector('i');
                    if (!icon) return '';
                    var classes = (icon.className || '').split(/\s+/);
                    for (var i = 0; i < classes.length; i++) {
                        var c = classes[i];
                        if (nativeLabelMap[c]) return nativeLabelMap[c];
                        for (var key in nativeLabelMap) {
                            if (c.indexOf(key) === 0) return nativeLabelMap[key];
                        }
                    }
                    return '';
                }

                function ensureAllLabels() {
                    var header = document.querySelector('ui-main-header');
                    if (!header) return;
                    var items = header.querySelectorAll('ul.navbar-nav li.nav-item');
                    for (var i = 0; i < items.length; i++) {
                        var li = items[i];
                        var a = li.querySelector('a.nav-link') || li.querySelector('a');
                        if (!a) continue;
                        var existing = a.querySelector('.nav-text');
                        var text = '';
                        if (li.id === 'bc-btn-http-li') text = 'HTTP';
                        else if (li.id === 'bc-btn-sniff-li') text = 'Sniff';
                        else if (li.id === 'bc-btn-arp-li') text = 'ARP';
                        else if (li.id === 'bc-btn-dns-li') text = 'DNS';
                        else if (li.id === 'bc-btn-https-li') text = 'HTTPS';
                        else if (li.id === 'bc-btn-any-li') text = 'Any';
                        else if (li.id === 'bc-btn-tcp-li') text = 'TCP';
                        else if (li.id === 'bc-btn-replace-li') text = 'Replace';
                        else if (li.getAttribute('data-bc-label')) text = li.getAttribute('data-bc-label');
                        else if (existing && (existing.textContent || '').trim().length > 0) text = (existing.textContent || '').trim();
                        else text = labelFromIcon(li);

                        if (!text) {
                            var clone = li.cloneNode(true);
                            var badges = clone.querySelectorAll('.badge, .badge-pill, [class*="badge"]');
                            for (var b = 0; b < badges.length; b++) {
                                if (badges[b].parentNode) badges[b].parentNode.removeChild(badges[b]);
                            }
                            var icons = clone.querySelectorAll('i');
                            for (var j = 0; j < icons.length; j++) {
                                if (icons[j].parentNode) icons[j].parentNode.removeChild(icons[j]);
                            }
                            text = (clone.textContent || '').trim();
                        }

                        if (text) {
                            replaceLabel(a, text);
                        }
                    }
                }

                function addToolbarButtons() {
                    var header = document.querySelector('ui-main-header');
                    if (!header) return false;

                    var targetNav = findTargetNav(header);
                    if (!targetNav) return false;

                    var advancedLi = findAdvancedLi(targetNav);
                    if (!advancedLi) return false;

                    var existing = [
                        'bc-btn-http-li',
                        'bc-btn-sniff-li',
                        'bc-btn-arp-li',
                        'bc-btn-dns-li',
                        'bc-btn-https-li',
                        'bc-btn-any-li',
                        'bc-btn-tcp-li',
                        'bc-btn-replace-li'
                    ];
                    var allPresent = true;
                    for (var e = 0; e < existing.length; e++) {
                        var el = document.getElementById(existing[e]);
                        if (!el || el.getAttribute('data-bc-extra') !== 'v5' || el.parentNode !== targetNav) {
                            allPresent = false;
                            break;
                        }
                    }
                    if (allPresent) {
                        ensureAllLabels();
                        return true;
                    }

                    removeOldExtras();
                    for (var e2 = 0; e2 < existing.length; e2++) {
                        var oldEl = document.getElementById(existing[e2]);
                        if (oldEl && oldEl.parentNode) oldEl.parentNode.removeChild(oldEl);
                    }

                    var sampleLi = findSampleLi(targetNav, advancedLi);
                    if (!sampleLi) return false;
                    var sampleIcon = sampleLi.querySelector('i');
                    var prefix = iconPrefixFrom(sampleIcon);

                    var btns = [
                        { id: 'bc-btn-http-li',  icon: 'fa-exchange-alt', text: 'HTTP',  cmd: 'http.proxy',  title: 'http.proxy on/off' },
                        { id: 'bc-btn-sniff-li', icon: 'fa-eye',          text: 'Sniff', cmd: 'net.sniff',   title: 'net.sniff on/off' },
                        { id: 'bc-btn-arp-li',   icon: 'fa-crosshairs',   text: 'ARP',   cmd: 'arp.spoof',   title: 'arp.spoof on/off' },
                        { id: 'bc-btn-dns-li',   icon: 'fa-server',       text: 'DNS',   cmd: 'dns.spoof',   title: 'dns.spoof on/off' },
                        { id: 'bc-btn-https-li', icon: 'fa-lock',         text: 'HTTPS', cmd: 'https.proxy', title: 'https.proxy on/off' },
                        { id: 'bc-btn-any-li',   icon: 'fa-random',       text: 'Any',   cmd: 'any.proxy',   title: 'any.proxy on/off' },
                        { id: 'bc-btn-tcp-li',   icon: 'fa-plug',         text: 'TCP',   cmd: 'tcp.proxy',   title: 'tcp.proxy on/off' },
                        {
                            id: 'bc-btn-replace-li',
                            icon: 'fa-magic',
                            text: 'Replace',
                            title: 'MITM + HTTP proxy + replace.js (toggle)',
                            onCmd:  'arp.spoof on; set http.proxy.script /data/local/tmp/replace.js; set http.proxy.sslstrip true; http.proxy on',
                            offCmd: 'http.proxy off; arp.spoof off'
                        }
                    ];

                    for (var b = 0; b < btns.length; b++) {
                        var def = btns[b];
                        var li = sampleLi.cloneNode(true);
                        li.id = def.id;
                        li.setAttribute('data-bc-extra', 'v5');
                        li.setAttribute('data-bc-label', def.text);
                        li.style.cursor = 'pointer';
                        removeBadges(li);

                        var a = li.querySelector('a');
                        if (!a) {
                            a = document.createElement('a');
                            a.className = 'nav-link';
                            li.appendChild(a);
                        }
                        a.setAttribute('href', '#');
                        a.title = def.title;
                        a.setAttribute('data-state', 'off');
                        if (a.classList) a.classList.remove('active');

                        replaceIcon(a, prefix, def.icon);
                        replaceLabel(a, def.text);

                        a.onclick = null;
                        (function(anchor, d){
                            anchor.addEventListener('click', function(e) {
                                e.preventDefault();
                                e.stopPropagation();
                                var state = anchor.getAttribute('data-state') || 'off';
                                var next = (state === 'off') ? 'on' : 'off';
                                anchor.setAttribute('data-state', next);
                                if (next === 'on') {
                                    if (anchor.classList) anchor.classList.add('bc-extra-on');
                                } else {
                                    if (anchor.classList) anchor.classList.remove('bc-extra-on');
                                }
                                var toSend;
                                if (d.onCmd && d.offCmd) {
                                    toSend = (next === 'on') ? d.onCmd : d.offCmd;
                                } else {
                                    toSend = d.cmd + ' ' + next;
                                }
                                sendCommand(toSend);
                            });
                        })(a, def);

                        targetNav.insertBefore(li, advancedLi);
                    }

                    ensureAllLabels();
                    return true;
                }

                injectStyle();
                removeOldExtras();
                var attempts = 0;
                var timer = setInterval(function() {
                    if (addToolbarButtons()) {
                        clearInterval(timer);
                    } else {
                        attempts++;
                        if (attempts > 120) clearInterval(timer);
                    }
                    ensureAllLabels();
                }, 500);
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

        // Copia replace.js dos assets (se existir)
        val replaceScript = File(cacheDir, "replace.js")
        try {
            assets.open("replace.js").use { inp ->
                replaceScript.outputStream().use { out -> inp.copyTo(out) }
            }
            Log.i(TAG, "replace.js copiado dos assets")
        } catch (e: Throwable) {
            Log.w(TAG, "replace.js nao encontrado nos assets: ${e.message}")
        }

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
            "set net.show.sort ip asc\n" +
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
                "cp ${replaceScript.absolutePath} /data/local/tmp/replace.js 2>/dev/null || true; " +
                "chmod 644 /data/local/tmp/replace.js 2>/dev/null || true; " +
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
