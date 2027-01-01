package io.github.fabinhojcr.bettercap

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.DialogInterface
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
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
    private var replaceActive = false
    private var replaceMode = ""
    private var scriptDialogEditText: EditText? = null

    private val pickImageLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) Thread { handlePickedFile(uri, "repl_image", "image") }.start()
    }
    private val pickVideoLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) Thread { handlePickedFile(uri, "repl_video", "video") }.start()
    }
    private val pickScriptLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) Thread { handlePickedScript(uri) }.start()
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
                @JavascriptInterface fun openLog() = runOnUiThread { showLogDialog() }
                @JavascriptInterface fun closeApp() = runOnUiThread { closeAndExit() }
                @JavascriptInterface fun openReplaceMenu() = runOnUiThread { showReplaceMenuDialog() }
                @JavascriptInterface fun runDiag() {
                    Thread {
                        val out = collectDiagnostics()
                        runOnUiThread { webView.evaluateJavascript("showDiag(" + JSONObject.quote(out) + ");", null) }
                    }.start()
                }
                @JavascriptInterface fun checkForApkUpdate() {
                    if (updateInProgress) {
                        runOnUiThread { Toast.makeText(this@MainActivity, "Atualizacao ja em andamento...", Toast.LENGTH_SHORT).show() }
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
                            Toast.makeText(this@MainActivity, "Erro: ${t.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }, "Android")

            webViewClient = object : WebViewClient() {
                override fun onReceivedHttpAuthRequest(view: WebView?, handler: HttpAuthHandler?, host: String?, realm: String?) {
                    handler?.proceed("user", "pass")
                }
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    Log.i(TAG, "Pagina carregada: $url")
                    if (url != null && url.startsWith("http://127.0.0.1:$UI_PORT") && !hooksInjected) {
                        hooksInjected = true
                        injectHydraHooks()
                        webView.postDelayed({ updateReplaceButtonStateJs() }, 1500)
                    }
                }
                override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                    super.onReceivedError(view, errorCode, description, failingUrl)
                    Log.e(TAG, "Erro WebView: $errorCode - $description ($failingUrl)")
                }
            }
        }
        setContentView(webView)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else showCloseConfirmation()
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
                    if (startBettercap()) {
                        updateSplashStatus("Aguardando API REST (porta $API_PORT)...")
                        if (!waitForPort(API_PORT, 25000)) throw RuntimeException("api.rest nao respondeu em 25s")
                        updateSplashStatus("Carregando interface Hydra (porta $UI_PORT)...")
                        if (!waitForPort(UI_PORT, 15000)) throw RuntimeException("http.server nao respondeu em 15s")
                    } else {
                        updateSplashStatus("Modo visualizacao (sem root)...")
                        startMockApiServer()
                        startPreviewServer()
                        if (!waitForPort(API_PORT, 8000)) throw RuntimeException("mock nao respondeu")
                        if (!waitForPort(UI_PORT, 8000)) throw RuntimeException("preview nao respondeu")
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
                Log.i(TAG, "ReplacementServer na porta $p")
                return true
            } catch (t: Throwable) { Log.w(TAG, "Porta $p ocupada: ${t.message}") }
        }
        return false
    }

    private fun showReplaceMenuDialog() {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#151515"))
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        root.addView(TextView(this).apply {
            text = if (replaceActive) "Substituir Conteudo (ativo: ${replaceModeLabel()})" else "Substituir Conteudo"
            setTextColor(Color.WHITE); textSize = 17f; setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(12), dp(8), dp(12), dp(12))
        })

        fun row(icon: String, title: String, desc: String, color: Int, fn: () -> Unit) {
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; isClickable = true
                setPadding(dp(12), dp(12), dp(12), dp(12))
            }
            try {
                val v = TypedValue(); theme.resolveAttribute(android.R.attr.selectableItemBackground, v, true)
                r.setBackgroundResource(v.resourceId)
            } catch (_: Throwable) {}
            r.addView(TextView(this).apply {
                text = icon; setTextColor(Color.parseColor("#888888")); textSize = 22f; gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(36), ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            val tx = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            tx.addView(TextView(this).apply { text = title; setTextColor(color); textSize = 16f })
            tx.addView(TextView(this).apply { text = desc; setTextColor(Color.parseColor("#AAAAAA")); textSize = 13f; setPadding(0, dp(2), 0, 0) })
            r.addView(tx)
            r.setOnClickListener { fn() }
            root.addView(r)
            root.addView(View(this).apply {
                setBackgroundColor(Color.parseColor("#2A2A2A"))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
            })
        }

        val blue = Color.parseColor("#33B5E5")
        row("▣", "Substituir Imagens", "Substitua todas as imagens em paginas web com a especificada.", blue) {
            pickTargetThen { launchImageReplacement(it) }
        }
        row("▶", "Substituir Videos", "Substituir todos os videos do youtube em paginas web com o especificado.", blue) {
            pickTargetThen { launchVideoReplacement(it) }
        }
        row("✎", "Injetar Script", "Injetar um javascript em cada pagina da Web visitada.", blue) {
            pickTargetThen { launchScriptReplacement(it) }
        }
        row("≡", "Filtro Personalizado", "Substituir texto personalizado em paginas da Web com o especificado.", blue) {
            pickTargetThen { launchCustomFilterReplacement(it) }
        }
        if (replaceActive) {
            row("✕", "Desativar substituicao", "Parar http.proxy e arp.spoof.", Color.parseColor("#FF5555")) { deactivateReplace() }
        }
        AlertDialog.Builder(this).setView(ScrollView(this).apply { addView(root) }).create().show()
    }

    private fun launchImageReplacement(ip: String?) { prefs.edit().putString("pending_target", ip ?: "").apply(); pickImageLauncher.launch(arrayOf("image/*")) }
    private fun launchVideoReplacement(ip: String?) { prefs.edit().putString("pending_target", ip ?: "").apply(); pickVideoLauncher.launch(arrayOf("video/*")) }
    private fun launchScriptReplacement(ip: String?) { prefs.edit().putString("pending_target", ip ?: "").apply(); showInjectScriptDialog() }
    private fun launchCustomFilterReplacement(ip: String?) { prefs.edit().putString("pending_target", ip ?: "").apply(); showCustomFilterDialog() }

    private fun pickTargetThen(onPicked: (String?) -> Unit) {
        Thread {
            val hosts = fetchLanHosts()
            runOnUiThread {
                val d = resources.displayMetrics.density
                fun dp(v: Int) = (v * d).toInt()
                val root = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#151515"))
                    setPadding(dp(16), dp(12), dp(16), dp(8))
                }
                root.addView(TextView(this).apply { text = "Escolher alvo"; setTextColor(Color.WHITE); textSize = 18f; setTypeface(Typeface.DEFAULT, Typeface.BOLD) })
                root.addView(TextView(this).apply { text = "Selecione o dispositivo que recebera o ARP spoof e o proxy."; setTextColor(Color.parseColor("#AAAAAA")); textSize = 13f; setPadding(0, dp(4), 0, dp(8)) })

                val scroll = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(300)) }
                val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                scroll.addView(list)
                var dlg: AlertDialog? = null

                fun add(label: String, ip: String?, extra: String) {
                    val r = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL; isClickable = true; isFocusable = true
                        setPadding(dp(10), dp(12), dp(10), dp(12))
                    }
                    try {
                        val v = TypedValue(); theme.resolveAttribute(android.R.attr.selectableItemBackground, v, true)
                        r.setBackgroundResource(v.resourceId)
                    } catch (_: Throwable) {}
                    r.addView(TextView(this).apply { text = label; setTextColor(Color.WHITE); textSize = 15f })
                    r.addView(TextView(this).apply { text = extra; setTextColor(Color.parseColor("#AAAAAA")); textSize = 12f })
                    r.setOnClickListener {
                        try { dlg?.dismiss() } catch (_: Throwable) {}
                        onPicked(ip)
                    }
                    list.addView(r)
                }

                add("Todos os dispositivos", null, "Ataca a sub-rede inteira")
                for (h in hosts) {
                    val ip = h.optString("_target_ip", "")
                    if (ip.isEmpty()) continue
                    val mac = h.optString("mac", "?")
                    val host = h.optString("hostname", "")
                    add(ip, ip, "MAC: $mac  Host: $host")
                }
                if (hosts.isEmpty()) {
                    list.addView(TextView(this).apply {
                        text = "Nenhum host IPv4 encontrado.\nAtive net.probe/net.recon na aba LAN."
                        setTextColor(Color.parseColor("#FFAA00")); textSize = 13f; setPadding(dp(8), dp(12), dp(8), dp(8))
                    })
                }
                root.addView(scroll)
                dlg = AlertDialog.Builder(this).setView(root).setNegativeButton("Cancelar", null).create()
                dlg?.show()
            }
        }.start()
    }

    private fun fetchLanHosts(): List<JSONObject> {
        val list = ArrayList<JSONObject>()
        try {
            val c = (URL("http://127.0.0.1:$API_PORT/api/session").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"; connectTimeout = 5000; readTimeout = 10000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Authorization", "Basic " + Base64.encodeToString("user:pass".toByteArray(), Base64.NO_WRAP))
            }
            val body = if (c.responseCode in 200..299) c.inputStream.bufferedReader().readText() else ""
            c.disconnect()
            if (body.isNotEmpty()) {
                val obj = JSONObject(body)
                val gw = obj.optJSONObject("gateway")?.optString("ipv4", "") ?: ""
                val arr = obj.optJSONObject("lan")?.optJSONArray("hosts")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val h = arr.getJSONObject(i)
                        val ip = h.optString("ipv4", "").ifEmpty { h.optString("ip", "") }
                        if (ip.isEmpty() || ip.contains(":") || ip == gw) continue
                        h.put("_target_ip", ip)
                        list.add(h)
                    }
                }
            }
        } catch (t: Throwable) { Log.w(TAG, "fetchLanHosts: ${t.message}") }
        return list
    }

    private fun replaceModeLabel() = when (replaceMode) {
        "image" -> "Imagens"; "video" -> "Videos"; "script" -> "Script"; "custom" -> "Filtro Personalizado"; else -> replaceMode
    }

    private fun showInjectScriptDialog() {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#151515"))
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }
        layout.addView(Button(this).apply { text = "Escolher arquivo .js"; setOnClickListener { pickScriptLauncher.launch(arrayOf("*/*")) } })
        val et = EditText(this).apply {
            hint = "Codigo JavaScript..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 6; gravity = Gravity.TOP or Gravity.START
            setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#888888"))
            setBackgroundColor(Color.parseColor("#1E1E1E")); setPadding(dp(8), dp(8), dp(8), dp(8)); typeface = Typeface.MONOSPACE
            val f = File(replaceDir, "repl_script.js")
            if (f.exists()) try { setText(f.readText(Charsets.UTF_8)) } catch (_: Throwable) {}
        }
        layout.addView(et, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(180)))
        scriptDialogEditText = et
        val dlg = AlertDialog.Builder(this).setTitle("Injetar Script").setView(layout).setPositiveButton("Ativar", null).setNegativeButton("Cancelar", null).create()
        dlg.setOnShowListener {
            dlg.getButton(DialogInterface.BUTTON_POSITIVE)?.setOnClickListener {
                val code = et.text.toString()
                if (code.trim().isEmpty()) { Toast.makeText(this, "Digite o codigo JS", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
                Thread {
                    try {
                        File(replaceDir, "repl_script.js").writeText(code, Charsets.UTF_8)
                        val t = prefs.getString("pending_target", "") ?: ""
                        activateReplaceMode("script", t.ifEmpty { null })
                        runOnUiThread { Toast.makeText(this, "Script ativado", Toast.LENGTH_SHORT).show(); dlg.dismiss() }
                    } catch (e: Throwable) { runOnUiThread { Toast.makeText(this, "Erro: ${e.message}", Toast.LENGTH_LONG).show() } }
                }.start()
            }
        }
        dlg.setOnDismissListener { scriptDialogEditText = null }
        dlg.show()
    }

    private fun showCustomFilterDialog() {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val sc = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#202124")) }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(16), dp(18), dp(12)) }
        sc.addView(root)
        root.addView(TextView(this).apply { text = "Filtro Personalizado"; setTextColor(Color.WHITE); textSize = 20f; setTypeface(Typeface.DEFAULT, Typeface.BOLD) })
        root.addView(TextView(this).apply {
            text = "Digite um filtro de substituicao personalizado, incluindo uma string simples ou expressoes regulares."
            setTextColor(Color.parseColor("#CCCCCC")); textSize = 13f; setPadding(0, dp(8), 0, dp(16))
        })
        val hdr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        hdr.addView(TextView(this).apply { text = "DE"; setTextColor(Color.parseColor("#4DB8FF")); textSize = 13f; setTypeface(Typeface.DEFAULT, Typeface.BOLD); layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        hdr.addView(TextView(this).apply { text = "PARA"; setTextColor(Color.parseColor("#4DB8FF")); textSize = 13f; setTypeface(Typeface.DEFAULT, Typeface.BOLD); layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f); gravity = Gravity.CENTER_HORIZONTAL })
        root.addView(hdr)

        val rows = 7
        val deFields = ArrayList<EditText>(rows)
        val paraFields = ArrayList<EditText>(rows)
        var saved: JSONArray? = null
        try { val s = prefs.getString("custom_pairs", "") ?: ""; if (s.isNotEmpty
