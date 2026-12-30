package io.github.fabinhojcr.bettercap

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ContentResolver
import android.content.DialogInterface
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.net.NetworkInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.util.Base64
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.HttpAuthHandler
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Socket
import java.net.URL
import java.util.Collections
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val API_PORT = 8081
    private val UI_PORT = 8088
    private val TAG = "Bettercap"
    private var previewServer: AssetServer? = null
    private var mockApiServer: MockApiServer? = null
    private var mediaServer: ReplacementServer? = null
    private var mediaServerPort: Int = 0
    private var lastStartupError: String = ""

    private var updateDialog: AlertDialog? = null
    private var updateStatusText: TextView? = null
    private var updateProgressBar: ProgressBar? = null
    @Volatile private var updateInProgress = false
    private var hooksInjected = false

    private lateinit var prefs: SharedPreferences
    private lateinit var replaceDir: File
    private var replaceActive: Boolean = false
    private var replaceMode: String = ""

    private var scriptDialogEditText: EditText? = null

    private val pickImageLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                Thread { handlePickedFile(uri, "repl_image", "image") }.start()
            }
        }

    private val pickVideoLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                Thread { handlePickedFile(uri, "repl_video", "video") }.start()
            }
        }

    private val pickScriptLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                Thread { handlePickedScript(uri) }.start()
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prefs = getSharedPreferences("bc_replace", MODE_PRIVATE)
        replaceDir = File(filesDir, "repl").also { it.mkdirs() }
        replaceActive = false
        replaceMode = ""
        prefs.edit().putBoolean("active", false).putString("mode", "").apply()

        startReplacementServerIfNeeded()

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
                fun openReplaceMenu() { runOnUiThread { showReplaceMenuDialog() } }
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
                        webView.postDelayed({ updateReplaceButtonStateJs() }, 1500)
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

    private fun startReplacementServerIfNeeded(): Boolean {
        if (mediaServer != null && mediaServerPort > 0) return true
        for (p in 8090..8099) {
            try {
                val srv = ReplacementServer(p, replaceDir)
                srv.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
                mediaServer = srv
                mediaServerPort = p
                Log.i(TAG, "ReplacementServer iniciado na porta $p")
                return true
            } catch (t: Throwable) {
                Log.w(TAG, "Porta $p ocupada: ${t.message}")
            }
        }
        return false
    }

    private fun showReplaceMenuDialog() {
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#151515"))
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }

        val header = TextView(this).apply {
            text = if (replaceActive) "Substituir Conteudo (ativo: ${replaceModeLabel()})" else "Substituir Conteudo"
            setTextColor(Color.WHITE)
            textSize = 17f
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(12), dp(8), dp(12), dp(12))
        }
        root.addView(header)

        fun addRow(icon: String, title: String, desc: String, titleColor: Int, onClick: () -> Unit) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                setPadding(dp(12), dp(12), dp(12), dp(12))
            }
            try {
                val outValue = TypedValue()
                theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
                row.setBackgroundResource(outValue.resourceId)
            } catch (_: Throwable) {}

            val iconView = TextView(this).apply {
                text = icon
                setTextColor(Color.parseColor("#888888"))
                textSize = 22f
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(36), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val titleView = TextView(this).apply {
                text = title
                setTextColor(titleColor)
                textSize = 16f
            }
            val descView = TextView(this).apply {
                text = desc
                setTextColor(Color.parseColor("#AAAAAA"))
                textSize = 13f
                setPadding(0, dp(2), 0, 0)
            }
            texts.addView(titleView)
            texts.addView(descView)
            row.addView(iconView)
            row.addView(texts)
            row.setOnClickListener { onClick() }
            root.addView(row)

            val divider = View(this).apply {
                setBackgroundColor(Color.parseColor("#2A2A2A"))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
            }
            root.addView(divider)
        }

        val blue = Color.parseColor("#33B5E5")

        addRow(
            "\u25A3",
            "Substituir Imagens",
            "Substitua todas as imagens em paginas web com a especificada.",
            blue
        ) {
            pickImageLauncher.launch(arrayOf("image/*"))
        }

        addRow(
            "\u25B6",
            "Substituir Videos",
            "Substituir todos os videos do youtube em paginas web com o especificado.",
            blue
        ) {
            pickVideoLa
