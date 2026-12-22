package io.github.fabinhojcr.bettercap

import android.annotation.SuppressLint
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.webkit.HttpAuthHandler
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.net.Socket

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val API_PORT = 8081
    private val UI_PORT = 8088
    private val TAG = "Bettercap"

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

            webViewClient = object : WebViewClient() {
                override fun onReceivedHttpAuthRequest(
                    view: WebView?,
                    handler: HttpAuthHandler?,
                    host: String?,
                    realm: String?
                ) {
                    handler?.proceed("user", "pass")
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    Log.i(TAG, "Pagina carregada: " + url)
                }

                override fun onReceivedError(
                    view: WebView?,
                    errorCode: Int,
                    description: String?,
                    failingUrl: String?
                ) {
                    super.onReceivedError(view, errorCode, description, failingUrl)
                    Log.e(TAG, "Erro no WebView: $errorCode - $description (URL: $failingUrl)")
                }
            }
        }
        setContentView(webView)

        Toast.makeText(this, "Iniciando bettercap + Hydra...", Toast.LENGTH_SHORT).show()

        Thread {
            try {
                startBettercap()
                if (!waitForPort(API_PORT, 25000)) {
                    throw RuntimeException("api.rest nao respondeu na porta $API_PORT em 25s")
                }
                if (!waitForPort(UI_PORT, 15000)) {
                    throw RuntimeException("http.server nao respondeu na porta $UI_PORT em 15s")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Startup error", t)
                runOnUiThread {
                    Toast.makeText(this, "Erro: ${t.message}", Toast.LENGTH_LONG).show()
                }
            }
            runOnUiThread {
                webView.loadUrl("http://127.0.0.1:$UI_PORT/")
            }
        }.start()
    }

    private fun copyAssetDir(assetPath: String, destDir: File) {
        val children = assets.list(assetPath) ?: return
        if (children.isEmpty()) {
            destDir.parentFile?.mkdirs()
            assets.open(assetPath).use { inp ->
                destDir.outputStream().use { out -> inp.copyTo(out) }
            }
        } else {
            destDir.mkdirs()
            for (child in children) {
                copyAssetDir("$assetPath/$child", File(destDir, child))
            }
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

    private fun startBettercap() {
        val assetName = pickBinaryAsset()
        val cacheBin = File(cacheDir, assetName)
        assets.open(assetName).use { inp ->
            cacheBin.outputStream().use { out -> inp.copyTo(out) }
        }
        cacheBin.setExecutable(true, false)

        // Extrai a Hydra (assets/ui) para cacheDir/ui
        val cacheUi = File(cacheDir, "ui")
        cacheUi.deleteRecursively()
        copyAssetDir("ui", cacheUi)

        // Cria o caplet local apontando para a UI extraida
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

        val gateway = "192.168.1.1"
        val cmd = "pkill -9 -x bettercap 2>/dev/null || true; " +
                "sleep 2; " +
                "rm -f /data/local/tmp/bettercap 2>/dev/null || true; " +
                "rm -rf /data/local/tmp/ui 2>/dev/null || true; " +
                "cp ${cacheBin.absolutePath} /data/local/tmp/bettercap && " +
                "chmod 700 /data/local/tmp/bettercap && " +
                "cp -r ${cacheUi.absolutePath} /data/local/tmp/ui && " +
                "chmod -R 755 /data/local/tmp/ui && " +
                "cp ${caplet.absolutePath} /data/local/tmp/bettercap-ui.cap && " +
                "cd /data/local/tmp && " +
                "setsid sh -c 'nohup /data/local/tmp/bettercap -no-history -gateway-override $gateway -caplet /data/local/tmp/bettercap-ui.cap > /data/local/tmp/bettercap.log 2>&1 < /dev/null &' > /dev/null 2>&1 < /dev/null & " +
                "echo started"

        val proc = ProcessBuilder("su", "-i", "-c", cmd)
            .redirectErrorStream(true)
            .start()

        val output = proc.inputStream.bufferedReader().readText()
        val exit = proc.waitFor()
        Log.i(TAG, "asset=$assetName su exit=$exit output=$output")

        if (exit != 0 || !output.contains("started")) {
            throw RuntimeException("su falhou (exit=$exit). Output: $output")
        }
    }

    private fun waitForPort(port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                Socket("127.0.0.1", port).use { return true }
            } catch (_: Exception) {
                Thread.sleep(250)
            }
        }
        return false
    }
}
