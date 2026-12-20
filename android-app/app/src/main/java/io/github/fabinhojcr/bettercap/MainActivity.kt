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
    private val TAG = "Bettercap"

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.allowFileAccess = true
            settings.allowContentAccess = true
            settings.allowFileAccessFromFileURLs = true
            settings.allowUniversalAccessFromFileURLs = true
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            settings.mediaPlaybackRequiresUserGesture = false
            setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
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
                    Log.i(TAG, "Pagina carregada: $url")
                }
                override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                    super.onReceivedError(view, errorCode, description, failingUrl)
                    Log.e(TAG, "Erro no WebView: $errorCode - $description (URL: $failingUrl)")
                }
            }
        }
        setContentView(webView)

        Toast.makeText(this, "Iniciando bettercap...", Toast.LENGTH_SHORT).show()

        Thread {
            try {
                startBettercap()
                if (!waitForPort(API_PORT, 25000)) {
                    throw RuntimeException("api.rest nao respondeu na porta $API_PORT em 25s")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Startup error", t)
                runOnUiThread {
                    Toast.makeText(this, "Erro: ${t.message}", Toast.LENGTH_LONG).show()
                }
            }
            runOnUiThread { webView.loadUrl("file:///android_asset/ui/index.html") }
        }.start()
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

        val gateway = "192.168.1.1"
        // 1) mata qualquer bettercap antigo (pkill -f casa pelo caminho)
        // 2) rm libera o inode (mesmo se o antigo estiver em D-state, o arquivo no disco fica livre)
        // 3) cp copia o novo binario
        // 4) inicia com -autostart api.rest (sem "api.rest on" no eval -> nao duplica)
        val cmd = "pkill -9 -f '/data/local/tmp/bettercap' 2>/dev/null || true; " +
                "sleep 2; " +
                "rm -f /data/local/tmp/bettercap 2>/dev/null || true; " +
                "cp ${cacheBin.absolutePath} /data/local/tmp/bettercap && " +
                "chmod 700 /data/local/tmp/bettercap && " +
                "cd /data/local/tmp && " +
                "( tail -f /dev/null | /data/local/tmp/bettercap -no-history -gateway-override $gateway -autostart api.rest -eval "set api.rest.port $API_PORT" > /data/local/tmp/bettercap.log 2>&1 & ) && " +
                "echo started"

        val proc = ProcessBuilder("su", "-c", cmd)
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
