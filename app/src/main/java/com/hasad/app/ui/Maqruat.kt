package com.hasad.app.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.hasad.app.data.FileItem
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * «مقروءات» داخل «حصاد»: تطبيق الويب كاملًا بكل أقسامه وإعداداته في تبويب،
 * وكتب «حصاد» تنتقل إليه مباشرة دون مشاركة.
 *
 * الملف يُقدَّم للصفحة من رابط محلي مؤقت على نطاق «مقروءات» نفسه
 * (…/seer/__local/<رمز>)، يعترضه التطبيق فيقرأ الملف من الجهاز. فلا يغادر الملف الجوال،
 * ولا يُعطى تليجرام أو حسابك لصفحة الويب أي صلاحية.
 */
object Maqruat {
    const val BASE = "https://aszs111.github.io/seer/"
    private const val LOCAL = BASE + "__local/"
    val BOOK = setOf("pdf", "epub", "docx", "txt", "html", "htm", "md")

    /** يطلب فتح تبويب «مقروءات» (يراقبه MainActivity). */
    val open = mutableStateOf(false)

    private var web: WebView? = null
    private var ready = false
    private val pending = ArrayList<Pair<String, String>>()
    private val served = ConcurrentHashMap<String, Pair<Uri, String>>()
    private var holder: android.content.MutableContextWrapper? = null

    /** لاختيار ملف من داخل «مقروءات» (زر «ملف عندك»). */
    var chooser: ValueCallback<Array<Uri>>? = null
    var launchChooser: ((Intent) -> Unit)? = null

    fun isBook(f: FileItem) = f.displayName.substringAfterLast('.', "").lowercase() in BOOK ||
        f.origName.substringAfterLast('.', "").lowercase() in BOOK ||
        f.mime in setOf("application/pdf", "application/epub+zip", "text/plain", "text/html",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document")

    /** يرسل كتابًا من «حصاد» إلى «مقروءات» ويفتح تبويبه. */
    fun send(f: FileItem) {
        val u = f.uri ?: return
        val token = UUID.randomUUID().toString()
        served[token] = Uri.parse(u) to f.mime.ifBlank { "application/octet-stream" }
        var name = f.displayName.ifBlank { f.origName }
        val ext = f.origName.substringAfterLast('.', "")
        if (ext.isNotEmpty() && !name.endsWith(".$ext", true)) name += ".$ext"
        synchronized(pending) { pending.add(LOCAL + token to name) }
        open.value = true
        flush()
    }

    private fun flush() {
        val w = web ?: return
        if (!ready) return
        val items = synchronized(pending) { pending.toList().also { pending.clear() } }
        items.forEach { (url, name) ->
            val js = "(function f(n){if(window.mqImport){window.mqImport(${JSONObject.quote(url)},${JSONObject.quote(name)})}else if(n<60){setTimeout(function(){f(n+1)},250)}})(0)"
            w.post { w.evaluateJavascript(js, null) }
        }
    }

    private fun intercept(ctx: Context, url: String): WebResourceResponse? {
        if (!url.startsWith(LOCAL)) return null
        val (uri, mime) = served[url.removePrefix(LOCAL).substringBefore('?')] ?: return WebResourceResponse("text/plain", "utf-8", 404, "Not found", emptyMap(), null)
        return try {
            WebResourceResponse(mime, null, 200, "OK", mapOf("Cache-Control" to "no-store"), ctx.contentResolver.openInputStream(uri))
        } catch (e: Exception) { WebResourceResponse("text/plain", "utf-8", 404, "Not found", emptyMap(), null) }
    }

    private fun inside(u: Uri): Boolean {
        val h = u.host ?: return false
        return (h == "aszs111.github.io" && (u.path ?: "").startsWith("/seer")) ||
            h.endsWith("dropbox.com") || h.endsWith("dropboxapi.com")
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun webView(ctx: Context): WebView {
        web?.let { holder?.baseContext = ctx; return it }
        val h = android.content.MutableContextWrapper(ctx); holder = h
        val w = WebView(h)
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = false
            userAgentString = "$userAgentString HasadApp"
            textZoom = 100
        }
        runCatching {
            ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? = intercept(h.applicationContext, request.url.toString())
            })
        }
        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? = intercept(h.applicationContext, request.url.toString())
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (u.scheme == "https" && inside(u)) return false
                // Claude وGoogle وغيرها تُفتح خارج التطبيق (Google يمنع تسجيل الدخول داخل WebView)
                runCatching { view.context.startActivity(Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                return true
            }
            override fun onPageFinished(view: WebView, url: String) {
                if (url.startsWith(BASE)) { ready = true; Handler(Looper.getMainLooper()).postDelayed({ flush() }, 300) }
            }
        }
        w.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                chooser?.onReceiveValue(null); chooser = cb
                val l = launchChooser ?: run { cb.onReceiveValue(null); chooser = null; return false }
                l(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")); return true
            }
        }
        w.loadUrl(BASE)
        web = w
        return w
    }

    fun onChooserResult(code: Int, data: Intent?) {
        val cb = chooser ?: return; chooser = null
        cb.onReceiveValue(if (code == Activity.RESULT_OK) data?.data?.let { arrayOf(it) } else null)
    }

    /** زر الرجوع داخل «مقروءات»: يرجع صفحة إن أمكن. */
    fun back(): Boolean { val w = web ?: return false; if (w.canGoBack()) { w.goBack(); return true }; return false }
}

@Composable
fun MaqruatScreen() {
    AndroidView(factory = { c -> Maqruat.webView(c).also { (it.parent as? ViewGroup)?.removeView(it) } },
        modifier = Modifier.fillMaxSize())
}
