package net.assaga.hub

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Runs one home-server app full screen, as if it were its own installed app. */
class WebAppActivity : ComponentActivity() {

    companion object {
        const val EXTRA_APP = "app_id"
        /** Optional path or URL inside the app to open (from a hub notification). */
        const val EXTRA_URL = "app_url"
        const val TAILSCALE_PKG = "com.tailscale.ipn"
        private const val STATE_APP = "hub_app_id"

        private val POLYFILLS = """
            (function () {
              if (typeof AbortSignal === 'undefined') return;
              if (!AbortSignal.timeout) AbortSignal.timeout = function (ms) {
                var c = new AbortController();
                setTimeout(function () { c.abort(new DOMException('signal timed out', 'TimeoutError')); }, ms);
                return c.signal;
              };
              if (!AbortSignal.any) AbortSignal.any = function (signals) {
                var c = new AbortController();
                for (var i = 0; i < signals.length; i++) {
                  var s = signals[i];
                  if (s.aborted) { c.abort(s.reason); return c.signal; }
                  s.addEventListener('abort', function (e) { c.abort(e.target.reason); }, { once: true });
                }
                return c.signal;
              };
            })();
            // WebView does not pass <a download="name"> to the app: remember it on click.
            document.addEventListener('click', function (e) {
              var a = e.target && e.target.closest && e.target.closest('a[download]');
              if (a && a.download && window.AssagaHub) AssagaHub.downloadName(a.href, a.download);
            }, true);
        """.trimIndent()
    }

    private lateinit var app: HubApp
    private lateinit var web: WebView
    private lateinit var bar: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var progress: ProgressBar
    private lateinit var offline: View
    private lateinit var offlineText: TextView
    private lateinit var root: FrameLayout
    private var fullscreenView: View? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null

    /** href → file name, from <a download="…"> clicks (see POLYFILLS). */
    val downloadNames = java.util.concurrent.ConcurrentHashMap<String, String>()

    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebPermission: PermissionRequest? = null
    private var pendingGeo: Pair<String, GeolocationPermissions.Callback>? = null

    private val dp get() = resources.displayMetrics.density
    private fun Int.px() = (this * dp).toInt()

    // ------------------------------------------------------------------ pickers

    private val fileChooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val cb = fileCallback ?: return@registerForActivityResult
        fileCallback = null
        val data = r.data
        val uris: Array<Uri>? = when {
            r.resultCode != RESULT_OK || data == null -> null
            data.clipData != null -> Array(data.clipData!!.itemCount) { data.clipData!!.getItemAt(it).uri }
            data.data != null -> arrayOf(data.data!!)
            else -> null
        }
        cb.onReceiveValue(uris)
    }

    private val pickForDrive = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) startDriveUpload(uris.map { UploadItem(it) })
    }

    private val pickFolderForDrive = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree == null) return@registerForActivityResult
        runCatching { contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) { FolderWalker.collect(this@WebAppActivity, tree) }
            if (items.isEmpty()) toast("התיקייה ריקה") else startDriveUpload(items)
        }
    }

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        pendingWebPermission?.let { req ->
            val granted = req.resources.filter { r ->
                when (r) {
                    PermissionRequest.RESOURCE_VIDEO_CAPTURE -> res[Manifest.permission.CAMERA] ?: has(Manifest.permission.CAMERA)
                    PermissionRequest.RESOURCE_AUDIO_CAPTURE -> res[Manifest.permission.RECORD_AUDIO] ?: has(Manifest.permission.RECORD_AUDIO)
                    else -> false
                }
            }
            if (granted.isEmpty()) req.deny() else req.grant(granted.toTypedArray())
            pendingWebPermission = null
        }
        pendingGeo?.let { (origin, cb) ->
            cb.invoke(origin, has(Manifest.permission.ACCESS_FINE_LOCATION) || has(Manifest.permission.ACCESS_COARSE_LOCATION), false)
            pendingGeo = null
        }
    }

    private fun has(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    /** URL of the page now in the WebView (read by [HubBridge] from its binder thread). */
    @Volatile var pageUrl: String? = null

    private val smsPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        SmsSync.schedule(this)
        SmsSync.kick(this)
        web.evaluateJavascript("window.dispatchEvent(new Event('assagahub:sms'))", null)
    }

    /** After NOC linked this phone: ask for SMS (and contacts, for names) and start uploading. */
    fun requestSmsPermissions() {
        val need = listOf(Manifest.permission.READ_SMS, Manifest.permission.READ_CONTACTS).filterNot(::has)
        if (need.isEmpty()) SmsSync.kick(this) else smsPermissions.launch(need.toTypedArray())
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val found = AppStore.find(this, intent.getStringExtra(EXTRA_APP) ?: intent.data?.lastPathSegment)
        if (found == null) {
            toast("האפליקציה לא נמצאה ב-HUB")
            finish(); return
        }
        app = found
        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = false
        buildUi()
        configureWebView()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    fullscreenView != null -> exitFullscreen()
                    web.canGoBack() -> web.goBack()
                    else -> goHub() // close this app; nothing of it stays behind in recents
                }
            }
        })
        val deep = deepLink(intent)
        when {
            deep != null -> web.loadUrl(deep)
            savedInstanceState?.getString(STATE_APP) == app.id -> web.restoreState(savedInstanceState)
            else -> web.loadUrl(app.url)
        }
        if (app.isDrive) TransferService.onUploadFinished = { if (!isDestroyed) web.reload() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!::app.isInitialized) return
        val id = intent.getStringExtra(EXTRA_APP) ?: intent.data?.lastPathSegment
        if (id != null && id != app.id) {
            if (AppStore.find(this, id) == null) { toast("האפליקציה לא נמצאה ב-HUB"); return }
            // Another app was asked for (notification, icon, AssagaHub.openApp): this window
            // becomes that app, so there is still only one.
            recreate(); return
        }
        deepLink(intent)?.let { web.loadUrl(it) }
    }

    /** EXTRA_URL resolved against the app's address; only pages on the app's own host. */
    private fun deepLink(i: Intent?): String? {
        val raw = i?.getStringExtra(EXTRA_URL)?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            val base = java.net.URI(app.url)
            val u = base.resolve(raw)
            if (u.scheme == base.scheme && u.host == base.host && u.port == base.port) u.toString() else null
        }.getOrNull()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!::web.isInitialized) return
        outState.putString(STATE_APP, app.id)
        web.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        if (::web.isInitialized) web.onResume()
    }

    override fun onPause() {
        super.onPause()
        if (::web.isInitialized) web.onPause()
        CookieManager.getInstance().flush()
    }

    /**
     * A live MJPEG stream (the printer camera) keeps its connection open even when the app is
     * hidden, and the camera serves only a few viewers: a forgotten window used to block the
     * next one. Drop the stream while hidden and reopen it on return.
     */
    private var streamParked: String? = null

    private fun isStream(url: String?) = url != null && "action=stream" in url

    override fun onStop() {
        super.onStop()
        if (!::web.isInitialized || isFinishing) return
        val url = web.url
        if (isStream(url) || isStream(app.url) && url == null) {
            streamParked = url ?: app.url
            web.stopLoading()
            web.loadUrl("about:blank")
        }
    }

    override fun onRestart() {
        super.onRestart()
        streamParked?.let { web.loadUrl(it) }
        streamParked = null
    }

    override fun onDestroy() {
        if (::app.isInitialized && app.isDrive) TransferService.onUploadFinished = null
        if (::web.isInitialized) {
            (web.parent as? ViewGroup)?.removeView(web)
            web.destroy()
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------------ UI

    private fun iconButton(res: Int, desc: String, onClick: (View) -> Unit) = ImageButton(this).apply {
        setImageResource(res)
        contentDescription = desc
        setColorFilter(Hub.INK)
        val tv = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
        setBackgroundResource(tv.resourceId)
        layoutParams = LinearLayout.LayoutParams(44.px(), 44.px())
        setOnClickListener(onClick)
        tooltipText = desc
    }

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Hub.BG) }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Slim bar: home, the app's mark and name, actions. RTL like the rest of the hub.
        bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(6.px(), 0, 6.px(), 0)
            setBackgroundColor(Hub.BG)
        }
        val markBg = GradientDrawable().apply { cornerRadius = 8.px().toFloat(); setColor(app.color.toInt()) }
        val markLp = LinearLayout.LayoutParams(30.px(), 30.px()).apply { marginStart = 8.px(); marginEnd = 10.px() }
        val mark: View = app.iconRes?.let { res ->
            android.widget.ImageView(this).apply {
                setImageResource(res)
                setColorFilter(0xFF121212.toInt())
                setPadding(5.px(), 5.px(), 5.px(), 5.px())
                background = markBg
                layoutParams = markLp
            }
        } ?: TextView(this).apply {
            text = app.mark
            setTextColor(0xFF121212.toInt())
            textSize = if (app.mark.length > 1) 11f else 14f
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, 900, false)
            gravity = Gravity.CENTER
            background = markBg
            layoutParams = markLp
        }
        titleView = TextView(this).apply {
            text = app.name
            setTextColor(Hub.INK)
            textSize = 15f
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, 700, false)
            letterSpacing = 0.02f
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        }
        bar.addView(iconButton(R.drawable.ic_hub, "חזרה ל-HUB") { goHub() })
        bar.addView(mark)
        bar.addView(titleView)
        if (app.isDrive) bar.addView(iconButton(R.drawable.ic_upload, "העלאה מהטלפון") { v -> driveMenu(v) })
        bar.addView(iconButton(R.drawable.ic_reload, "רענון") { web.reload() })
        bar.addView(iconButton(R.drawable.ic_more, "עוד") { v -> moreMenu(v) })

        // Thin line in the app's color under the bar. It doubles as the page-load progress.
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = android.content.res.ColorStateList.valueOf(app.color.toInt())
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Hub.LINE)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 2.px())
            scaleY = 1f
        }

        web = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)
            setBackgroundColor(Hub.BG)
        }

        column.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, 52.px()))
        column.addView(progress)
        column.addView(web)
        root.addView(column, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        offline = buildOffline()
        root.addView(offline, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        offline.isVisible = false

        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            if (fullscreenView != null) {
                v.updatePadding(0, 0, 0, 0)
            } else {
                val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
                v.updatePadding(sys.left, sys.top, sys.right, maxOf(sys.bottom, ime.bottom))
            }
            WindowInsetsCompat.CONSUMED
        }
    }

    private fun buildOffline(): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Hub.BG)
            setPadding(32.px(), 32.px(), 32.px(), 32.px())
            isClickable = true
        }
        val code = TextView(this).apply {
            text = ":${app.port}"
            setTextColor(app.color.toInt())
            textSize = 44f
            typeface = android.graphics.Typeface.MONOSPACE
            gravity = Gravity.CENTER
        }
        val title = TextView(this).apply {
            text = "${app.name} לא עונה"
            setTextColor(Hub.INK)
            textSize = 22f
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, 800, false)
            gravity = Gravity.CENTER
            setPadding(0, 12.px(), 0, 6.px())
        }
        offlineText = TextView(this).apply {
            setTextColor(Hub.MUTED)
            textSize = 15f
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.25f)
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(0, 28.px(), 0, 0)
        }
        row.addView(pill("נסה שוב", filled = true) { offline.isVisible = false; web.reload() })
        row.addView(pill("פתח Tailscale", filled = false) { openTailscale() })
        box.addView(code); box.addView(title); box.addView(offlineText); box.addView(row)
        return box
    }

    private fun pill(label: String, filled: Boolean, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 15f
        typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, 700, false)
        setTextColor(if (filled) 0xFF121212.toInt() else Hub.INK)
        gravity = Gravity.CENTER
        setPadding(22.px(), 12.px(), 22.px(), 12.px())
        background = GradientDrawable().apply {
            cornerRadius = 100.px().toFloat()
            if (filled) setColor(Hub.ACCENT) else { setColor(Color.TRANSPARENT); setStroke(1.px(), Hub.LINE_STRONG) }
        }
        layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = 6.px(); marginEnd = 6.px() }
        setOnClickListener { onClick() }
    }

    private fun showOffline(reason: String) {
        offlineText.text = "$reason\nבדקו ש-Tailscale מחובר בטלפון ושהשרת HOME-BIG פועל."
        offline.isVisible = true
    }

    /** Closes this app and shows the hub (started if this window came from a home-screen icon). */
    private fun goHub() {
        if (isTaskRoot) startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    private fun openTailscale() {
        val i = packageManager.getLaunchIntentForPackage(TAILSCALE_PKG)
        if (i != null) startActivity(i) else toast("Tailscale לא מותקן בטלפון")
    }

    private fun moreMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, "פתיחה בדפדפן")
            menu.add(0, 2, 0, "העתקת הכתובת")
            if (Shortcuts.canPin(this@WebAppActivity)) menu.add(0, 3, 0, "הוספה למסך הבית")
            menu.add(0, 4, 0, "חזרה לדף הראשי של האפליקציה")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> openExternal(web.url ?: app.url)
                    2 -> {
                        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(app.name, web.url ?: app.url))
                        toast("הכתובת הועתקה")
                    }
                    3 -> Shortcuts.pin(this@WebAppActivity, app)
                    4 -> web.loadUrl(app.url)
                }
                true
            }
        }.show()
    }

    private fun driveMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, "העלאת קבצים לתיקייה הפתוחה")
            menu.add(0, 2, 0, "העלאת תיקייה שלמה")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> pickForDrive.launch(arrayOf("*/*"))
                    2 -> pickFolderForDrive.launch(null)
                }
                true
            }
        }.show()
    }

    /** DRIVE's address is /folder/<id> while a folder is open: upload straight into it. */
    private fun currentDriveFolder(): String? =
        Regex("/folder/([^/?#]+)").find(web.url ?: "")?.groupValues?.get(1)

    private fun startDriveUpload(items: List<UploadItem>) {
        TransferService.enqueue(this, Transfer.Upload(items, currentDriveFolder(), null))
        toast("מעלה ${items.size} קבצים — ההתקדמות בהתראות")
    }

    // ------------------------------------------------------------------ WebView

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(web, true)
        }
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportZoom(true)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = true
            setGeolocationEnabled(true)
            userAgentString = "$userAgentString AssagaHub/1.0"
        }
        web.addJavascriptInterface(HubBridge(this, app), "AssagaHub")
        WebView.setWebContentsDebuggingEnabled(true) // lets chrome://inspect / adb read page errors
        // Older WebViews (before Chrome 116) lack AbortSignal.any/timeout, which ASSAGA TV uses.
        if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            androidx.webkit.WebViewCompat.addDocumentStartJavaScript(web, POLYFILLS, setOf("*"))
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                val uri = req.url
                val scheme = uri.scheme ?: return false
                if (scheme == "http" || scheme == "https") {
                    if (uri.host == Uri.parse(app.url).host) return false
                    openExternal(uri.toString()); return true
                }
                if (scheme == "intent") {
                    runCatching { startActivity(Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)) }
                    return true
                }
                openExternal(uri.toString()); return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                pageUrl = url
                progress.isVisible = true
            }

            override fun onPageFinished(view: WebView, url: String?) {
                progress.progress = 100
                progress.postDelayed({ progress.progress = 0 }, 250)
            }

            override fun onReceivedError(view: WebView, req: WebResourceRequest, err: WebResourceError) {
                if (!req.isForMainFrame) return
                val reason = when (err.errorCode) {
                    ERROR_HOST_LOOKUP -> "השם homebox-1 לא נמצא — כנראה ש-Tailscale מנותק."
                    ERROR_TIMEOUT, ERROR_CONNECT -> "השרת לא ענה בזמן."
                    else -> err.description?.toString() ?: "שגיאת רשת"
                }
                showOffline(reason)
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, p: Int) {
                progress.progress = if (p >= 100) 0 else p
            }

            override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = cb
                val i = params.createIntent().apply {
                    if (params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    if (params.acceptTypes.all { it.isBlank() }) type = "*/*"
                }
                return try {
                    fileChooser.launch(i); true
                } catch (e: ActivityNotFoundException) {
                    fileCallback = null; false
                }
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (fullscreenView != null) { callback.onCustomViewHidden(); return }
                fullscreenView = view
                fullscreenCallback = callback
                root.addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    hide(WindowInsetsCompat.Type.systemBars())
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
                ViewCompat.requestApplyInsets(root)
            }

            override fun onHideCustomView() = exitFullscreen()

            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val need = mutableListOf<String>()
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in request.resources) need += Manifest.permission.CAMERA
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in request.resources) need += Manifest.permission.RECORD_AUDIO
                    if (need.isEmpty()) { request.deny(); return@runOnUiThread }
                    pendingWebPermission = request
                    permissions.launch(need.toTypedArray())
                }
            }

            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                pendingGeo = origin to callback
                permissions.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            }
        }

        web.setDownloadListener { url, userAgent, disposition, mime, _ ->
            val name = fileNameFrom(disposition) ?: downloadNames.remove(url)
            when {
                url.startsWith("blob:") || url.startsWith("data:") -> saveBlob(url, name, mime)
                else -> {
                    TransferService.enqueue(this, Transfer.Download(url, name, mime, userAgent))
                    toast("ההורדה התחילה — Download/ASSAGA")
                }
            }
        }
    }

    /** blob: links only exist inside the page, so the page itself reads them and hands the bytes over. */
    private fun saveBlob(url: String, name: String?, mime: String?) {
        val js = """
            (async () => {
              try {
                const b = await (await fetch(${q(url)})).blob();
                const r = new FileReader();
                r.onload = () => AssagaHub.saveDataUrl(r.result, ${q(name ?: "")}, b.type || ${q(mime ?: "")});
                r.readAsDataURL(b);
              } catch (e) { AssagaHub.toast('ההורדה נכשלה'); }
            })();
        """.trimIndent()
        web.evaluateJavascript(js, null)
    }

    private fun q(s: String) = org.json.JSONObject.quote(s)

    private fun exitFullscreen() {
        val v = fullscreenView ?: return
        root.removeView(v)
        fullscreenView = null
        fullscreenCallback?.onCustomViewHidden()
        fullscreenCallback = null
        WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        ViewCompat.requestApplyInsets(root)
    }

    private fun openExternal(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            toast("אין אפליקציה שיכולה לפתוח את הקישור")
        }
    }

    fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
