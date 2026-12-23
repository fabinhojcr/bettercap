package io.github.fabinhojcr.bettercap

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.webkit.HttpAuthHandler
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream
import java.io.File
import java.net.Socket

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val API_PORT = 8081
    private val UI_PORT = 8088
    private val TAG = "Bettercap"
    private var previewServer: AssetServer? = null
    private var mockApiServer: MockApiServer? = null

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
                        injectFloatingCloseButton()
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
            } catch (t: Throwable) {
                Log.e(TAG, "Startup error", t)
                updateSplashError(t.message ?: "Erro desconhecido")
            }

            runOnUiThread { webView.loadUrl("http://127.0.0.1:$UI_PORT/") }
        }.start()
    }

    override fun onDestroy() {
        stopBettercap()
        try { previewServer?.stop() } catch (_: Throwable) {}
        try { mockApiServer?.stop() } catch (_: Throwable) {}
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: android.content.Intent?) {
        stopBettercap()
        super.onTaskRemoved(rootIntent)
    }

    private fun stopBettercap() {
        try {
            ProcessBuilder("su", "-c", "pkill -9 -x bettercap 2>/dev/null || true")
                .redirectErrorStream(true)
                .start()
            Log.i(TAG, "pkill enviado para bettercap")
        } catch (t: Throwable) {
            Log.w(TAG, "Falha ao encerrar bettercap: ${t.message}")
        }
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

    private fun injectFloatingCloseButton() {
        val js = """
            (function() {
                if (document.getElementById('android-close-btn')) return;
                var btn = document.createElement('button');
                btn.id = 'android-close-btn';
                btn.textContent = '\u2715';
                btn.title = 'Fechar app';
                btn.style.cssText = 'position:fixed;bottom:12px;right:12px;z-index:2147483647;width:44px;height:44px;border-radius:50%;background:rgba(200,50,50,0.9);color:#fff;border:none;font-size:20px;font-weight:bold;box-shadow:0 2px 8px rgba(0,0,0,0.5);cursor:pointer;opacity:0.85;';
                btn.onclick = function(){ Android.closeApp(); };
                document.body.appendChild(btn);
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun showLogDialog() {
        Thread {
            val log = try {
                val proc = ProcessBuilder(
                    "su", "-c",
                    "tail -100 /data/local/tmp/bettercap.log 2>/dev/null || echo '(log vazio)'"
                ).redirectErrorStream(true).start()
                proc.inputStream.bufferedReader().readText().also { proc.waitFor() }
            } catch (t: Throwable) {
                "Erro ao ler log: ${t.message}"
            }
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle("bettercap.log")
                    .setMessage(log)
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
                "</style></head><body>" +
                "<div class='wrap'>" +
                imgTag +
                "<h1>Bettercap</h1>" +
                "<div class='credit'>Port Android por Fabinhojcr</div>" +
                "<div id='spinner' class='spinner'></div>" +
                "<div id='status'>Preparando ambiente...</div>" +
                "<div>" +
                "<button class='btn' onclick='Android.openLog()'>Ver log</button>" +
                "<button class='btn btn-danger' onclick='Android.closeApp()'>Fechar app</button>" +
                "</div>" +
                "</div></body></html>"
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
            "api.rest on\n" +
            "http.server on\n"
        )

        val cmd = "pkill -9 -x bettercap 2>/dev/null || true; " +
                "sleep 2; " +
                "rm -f /data/local/tmp/bettercap 2>/dev/null || true; " +
                "rm -rf /data/local/tmp/ui 2>/dev/null || true; " +
                "cp ${cacheBin.absolutePath} /data/local/tmp/bettercap && " +
                "chmod 700 /data/local/tmp/bettercap && " +
                "cp -r ${cacheUi.absolutePath} /data/local/tmp/ui && " +
                "chmod -R 755 /data/local/tmp/ui && " +
                "cp ${caplet.absolutePath} /data/local/tmp/bettercap-ui.cap && " +
                "GW=\$(ip route 2>/dev/null | awk '/^default/ {print \$3; exit}'); " +
                "[ -z \"\$GW\" ] && GW=192.168.1.1; " +
                "echo \"gateway=\$GW\" >> /data/local/tmp/bettercap.log; " +
                "cd /data/local/tmp && " +
                "setsid sh -c \"nohup /data/local/tmp/bettercap -no-history -gateway-override \$GW -caplet /data/local/tmp/bettercap-ui.cap >> /data/local/tmp/bettercap.log 2>&1 < /dev/null &\" > /dev/null 2>&1 < /dev/null & " +
                "echo started"

        return try {
            val proc = ProcessBuilder("su", "-i", "-c", cmd)
                .redirectErrorStream(true).start()
            val output = proc.inputStream.bufferedReader().readText()
            val exit = proc.waitFor()
            Log.i(TAG, "asset=$assetName su exit=$exit output=$output")
            if (exit == 0 && output.contains("started")) true
            else {
                Log.w(TAG, "Root indisponivel ou su falhou (exit=$exit). Ativando modo visualizacao.")
                false
            }
        } catch (t: Throwable) {
            Log.w(TAG, "su nao encontrado ou falhou. Ativando modo visualizacao: ${t.message}")
            false
        }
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
