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
    private val UI_PORT = 8080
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
            }
        }
        setContentView(webView)

        Toast.makeText(this, "Solicitando root e iniciando bettercap...", Toast.LENGTH_SHORT).show()

        Thread {
            try {
                startBettercap()
                if (!waitForPort(API_PORT, 25000)) {
                    throw RuntimeException("api.rest nao respondeu na porta $API_PORT em 25s")
                }
                if (!waitForPort(UI_PORT, 10000)) {
                    Log.w(TAG, "ui nao respondeu na porta $UI_PORT, usando api.rest como fallback")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Startup error", t)
                runOnUiThread {
                    Toast.makeText(this, "Erro: ${t.message}", Toast.LENGTH_LONG).show()
                }
            }
            runOnUiThread { webView.loadUrl("http://127.0.0.1:$UI_PORT/") }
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

        val tmpPath = "/data/local/tmp/bettercap"
        val gateway = "192.168.1.1"
        val evalCmd = "set net.gateway $gateway; set api.rest.port $API_PORT; set ui.port $UI_PORT; ui on; api.rest on"
        val cmd = """
            pkill -x bettercap 2>/dev/null;
            sleep 1;
            cp ${cacheBin.absolutePath} $tmpPath &&
            chmod 700 $tmpPath &&
            cd /data/local/tmp &&
            ( tail -f /dev/null | $tmpPath -no-history -gateway-override $gateway -autostart api.rest -eval "$evalCmd" > /data/local/tmp/bettercap.log 2>&1 & ) &&
            echo started
        """.trimIndent()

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
