package com.example.presentation

import android.annotation.SuppressLint
import android.net.http.SslError
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.ui.theme.DarkBackground

private const val LOGIN_URL =
    "https://accounts.google.com/ServiceLogin?service=youtube" +
        "&continue=https://music.youtube.com"

// The signed-in page config carries which account this session is
// (SESSION_INDEX); requests must repeat it as X-Goog-AuthUser or a
// second/brand account silently acts on the first one.
private const val SESSION_INDEX_SCRIPT =
    "(function(){try{var y=window.yt&&window.yt.config_;" +
        "var c=window.ytcfg;" +
        "var n=(c&&c.get)?c.get('SESSION_INDEX'):undefined;" +
        "if(n==null&&y)n=y.SESSION_INDEX;" +
        "return n==null?'':String(n);}catch(e){return '';}})()"

/** Credential pages must never load over plain http: a downgraded
 *  google.com/youtube.com navigation in the sign-in flow is upgraded
 *  to https. Other hosts (an institution's identity provider for
 *  Workspace accounts) are left as they are. */
private fun httpsUpgraded(uri: android.net.Uri): android.net.Uri {
    val host = uri.host?.lowercase() ?: return uri
    val googleHost = host == "google.com" || host.endsWith(".google.com") ||
        host == "youtube.com" || host.endsWith(".youtube.com")
    if (uri.scheme != "http" || !googleHost) return uri
    val builder = uri.buildUpon().scheme("https")
    // An explicit :80 would otherwise carry over and the upgraded
    // https URL would point at the plain-http port and fail.
    if (uri.port == 80) builder.encodedAuthority(host)
    return builder.build()
}

/**
 * Google sign-in for online mode (stage 4). The user signs in on Google's
 * own page inside a WebView; Flora only reads the resulting session
 * cookies for music.youtube.com and stores them locally. The password
 * never touches Flora code.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun OnlineLoginScreen(
    viewModel: MusicViewModel,
    entry: Int,
    onBack: () -> Unit,
    onDone: () -> Unit
) {
    // Plain holder, not snapshot state: assigning it in the AndroidView
    // factory must not trigger recomposition.
    val webViewRef = remember { arrayOfNulls<WebView>(1) }
    // Set when the screen leaves composition: a delayed capture
    // (3s script fallback / 8s stall fallback) landing afterwards
    // must not save the session and yank navigation to onDone from
    // wherever the user went after abandoning login.
    val disposedRef = remember { booleanArrayOf(false) }
    // Which entry this screen instance started. Survives rotation/
    // process death, so a recreated WebView for the same entry
    // resumes from the existing cookie jar instead of wiping it and
    // restarting sign-in from the email step. A later entry gets a
    // new entry number from the caller and starts clean again:
    // AnimatedContent restores rememberSaveable state when a screen
    // is re-entered, so a plain "started" boolean stayed true after
    // logout and the old jar was never wiped on the next login.
    var startedEntry by rememberSaveable { mutableStateOf(-1) }
    val resumeLogin = startedEntry == entry
    var loadError by remember { mutableStateOf<String?>(null) }
    // System back steps back inside the multi-step Google sign-in
    // (password, 2FA) instead of abandoning it to Home; only at the
    // first page does it leave the login screen. Registered after the
    // app-wide handler, so this one wins while login is open.
    BackHandler {
        val view = webViewRef[0]
        if (view != null && view.canGoBack()) view.goBack() else onBack()
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBackground)
            .statusBarsPadding()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Kembali", tint = Color.White)
            }
            Text(
                "Masuk ke YouTube Music",
                color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp
            )
        }

        // A network failure used to leave a blank WebView with no way
        // forward but leaving the screen; say what happened and offer
        // a retry in place.
        loadError?.let { message ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    message,
                    color = Color(0xFFFCA5A5), fontSize = 14.sp,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = {
                    loadError = null
                    val view = webViewRef[0]
                    if (view?.url != null) view.reload() else view?.loadUrl(LOGIN_URL)
                }) {
                    Text("Coba lagi")
                }
            }
        }

        AndroidView(
            modifier = Modifier.fillMaxSize(),
            onRelease = {
                disposedRef[0] = true
                if (webViewRef[0] === it) webViewRef[0] = null
                it.destroy()
            },
            factory = { context ->
                WebView(context).apply {
                    webViewRef[0] = this
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    // The sign-in page never needs local files or
                    // content providers; leave both doors shut on
                    // the page where the password is typed.
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    // Pinch zoom for the sign-in page (small text,
                    // large font scales); no on-screen zoom buttons.
                    settings.setSupportZoom(true)
                    settings.builtInZoomControls = true
                    settings.displayZoomControls = false
                    // Google's flow opens popups (account recovery,
                    // help, some verification steps); without multiple
                    // windows support those taps silently do nothing.
                    settings.setSupportMultipleWindows(true)
                    settings.javaScriptCanOpenWindowsAutomatically = true
                    webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(
                            view: WebView?,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: android.os.Message?
                        ): Boolean {
                            val parent = view ?: return false
                            val transport = resultMsg?.obj
                                as? WebView.WebViewTransport ?: return false
                            // Load the popup's target in the main
                            // WebView so capture/back keep working.
                            val popup = WebView(parent.context)
                            // window.open('') followed by the opener
                            // setting popup.location only reaches the
                            // interceptor below if the popup can run
                            // script; with JS off that flow silently
                            // went nowhere.
                            popup.settings.javaScriptEnabled = true
                            popup.settings.allowFileAccess = false
                            popup.settings.allowContentAccess = false
                            popup.webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    popupView: WebView?,
                                    request: WebResourceRequest?
                                ): Boolean {
                                    val uri = request?.url
                                    if (uri != null &&
                                        (uri.scheme == "https" ||
                                            uri.scheme == "http")
                                    ) {
                                        // loadUrl bypasses the main
                                        // client's shouldOverrideUrlLoading,
                                        // so apply its https upgrade here.
                                        parent.loadUrl(httpsUpgraded(uri).toString())
                                        // The popup has done its one
                                        // job; leaving it alive leaked
                                        // a WebView per popup tap.
                                        popupView?.let { pv -> pv.post { pv.destroy() } }
                                    }
                                    return true
                                }
                            }
                            transport.webView = popup
                            resultMsg?.sendToTarget()
                            return true
                        }
                    }
                    settings.userAgentString =
                        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    webViewClient = object : WebViewClient() {
                        private var captureStarted = false
                        private var completed = false
                        private var fallbackScheduled = false
                        // Bounds the 8s cookie rechecks below (~2
                        // minutes): an anonymous landing on the
                        // music page must not poll the jar forever.
                        private var fallbackAttempts = 0
                        // Bumped when the user navigates away from
                        // music.youtube.com mid-capture (back to the
                        // account chooser to switch accounts): the
                        // pending script retries / 3s fallback of
                        // the old capture must not then save that
                        // account's cookies and yank navigation to
                        // onDone, and a later landing must be able
                        // to capture the new account instead.
                        private var captureGeneration = 0

                        private fun usableCookies(): String? =
                            CookieManager.getInstance()
                                .getCookie("https://music.youtube.com")
                                // A substring match also passes an empty
                                // SAPISID value; require a usable session.
                                ?.takeIf {
                                    com.example.online.YouTubeMusicClient
                                        .hasUsableSession(it)
                                }

                        private fun complete(cookies: String, authUser: Int) {
                            if (completed || disposedRef[0]) return
                            completed = true
                            if (viewModel.saveOnlineSession(cookies, authUser)) {
                                onDone()
                            } else {
                                // Saving failed (disk full): stay on
                                // the login screen and let the retry
                                // reload recapture from the jar,
                                // instead of navigating away as if
                                // login had succeeded while Settings
                                // silently shows "not signed in".
                                completed = false
                                captureStarted = false
                                loadError = "Sesi gagal disimpan di " +
                                    "perangkat. Periksa ruang " +
                                    "penyimpanan lalu coba lagi."
                            }
                        }

                        /** Capture once the music page has actually
                         *  loaded: reading cookies the moment the
                         *  redirect starts can grab a partial set
                         *  (auth cookie present, the rest not yet),
                         *  and only then is SESSION_INDEX readable. */
                        private fun captureSession(view: WebView?, url: String?) {
                            val host = url?.let { android.net.Uri.parse(it).host }
                            if (captureStarted || host != "music.youtube.com") return
                            val cookies = usableCookies()
                            if (cookies == null) {
                                // Landed on the music page before the
                                // auth cookies were set (they can
                                // arrive via a later redirect/XHR
                                // without another onPageFinished):
                                // recheck later instead of leaving
                                // the user signed in on the page but
                                // never captured.
                                view?.let { scheduleFallback(it) }
                                return
                            }
                            captureStarted = true
                            val generation = captureGeneration
                            if (view == null) {
                                complete(cookies, 0)
                                return
                            }
                            // If the script never answers (page moved
                            // on), still finish with the cookies —
                            // unless the user navigated away from the
                            // music page meanwhile (generation moved).
                            view.postDelayed({
                                if (generation == captureGeneration) {
                                    complete(cookies, 0)
                                }
                            }, 3000)
                            // ytcfg may not be ready the moment the
                            // page finishes; an empty answer used to
                            // store authUser 0, which for a second/
                            // brand account acts on the first one.
                            // Retry until the 3s fallback completes.
                            fun readIndex(attempt: Int) {
                                if (generation != captureGeneration) return
                                view.evaluateJavascript(
                                    SESSION_INDEX_SCRIPT
                                ) { result ->
                                    // The script may answer after the
                                    // user left the music page (the
                                    // answer then comes from whatever
                                    // page replaced it); that capture
                                    // is abandoned, not completed.
                                    if (generation != captureGeneration) {
                                        return@evaluateJavascript
                                    }
                                    val index = result?.trim('"', ' ')
                                        ?.toIntOrNull()?.coerceIn(0, 99)
                                    when {
                                        index != null -> complete(
                                            // Cookies may have rotated
                                            // while the page loaded;
                                            // keep the freshest set.
                                            usableCookies() ?: cookies,
                                            index
                                        )
                                        attempt < 5 && !completed ->
                                            view.postDelayed(
                                                {
                                                    if (!completed &&
                                                        generation == captureGeneration
                                                    ) readIndex(attempt + 1)
                                                },
                                                500
                                            )
                                        else -> complete(
                                            usableCookies() ?: cookies, 0
                                        )
                                    }
                                }
                            }
                            readIndex(0)
                        }

                        // Non-http(s) main-frame navigations (intent://
                        // app links in the Google flow) otherwise land
                        // on ERR_UNKNOWN_URL_SCHEME: a blank page plus
                        // a misleading "check your connection" error,
                        // losing the sign-in progress. Stay put instead.
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            if (request?.isForMainFrame != true) return false
                            val uri = request.url ?: return true
                            val upgraded = httpsUpgraded(uri)
                            if (upgraded !== uri) {
                                view?.loadUrl(upgraded.toString())
                                return true
                            }
                            val scheme = uri.scheme
                            return scheme != "https" && scheme != "http"
                        }

                        override fun onPageStarted(
                            view: WebView?, url: String?, favicon: android.graphics.Bitmap?
                        ) {
                            super.onPageStarted(view, url, favicon)
                            loadError = null
                            // Leaving the music page before capture
                            // completed (account switch) abandons
                            // that capture: invalidate its pending
                            // callbacks and let the next landing on
                            // music.youtube.com capture afresh.
                            val host = url?.let { android.net.Uri.parse(it).host }
                            if (!completed && host != "music.youtube.com" &&
                                (captureStarted || fallbackScheduled)
                            ) {
                                captureGeneration++
                                captureStarted = false
                                fallbackScheduled = false
                                fallbackAttempts = 0
                            }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            captureSession(view, url)
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?
                        ) {
                            super.onReceivedError(view, request, error)
                            if (request?.isForMainFrame == true && !completed) {
                                loadError = "Halaman masuk gagal dimuat" +
                                    (error?.description?.let { ": $it" } ?: "") +
                                    ". Periksa koneksi lalu coba lagi."
                            }
                        }

                        // HTTP failures (403/429 bot or rate-limit
                        // refusals from Google) reach neither
                        // onReceivedError nor the SSL handler: the
                        // page body is usually blank, so without
                        // this the sign-in just looks dead. The
                        // banner sits above whatever body did load.
                        override fun onReceivedHttpError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            errorResponse: WebResourceResponse?
                        ) {
                            super.onReceivedHttpError(view, request, errorResponse)
                            val code = errorResponse?.statusCode ?: return
                            if (request?.isForMainFrame == true &&
                                !completed && code >= 400
                            ) {
                                loadError = "Halaman masuk ditolak Google " +
                                    "(HTTP $code). Tunggu sebentar lalu coba lagi."
                            }
                        }

                        // SSL failures never reach onReceivedError: the
                        // default cancels the load and leaves a blank
                        // page with no explanation (captive portal,
                        // broken MITM proxy, wrong device clock). Never
                        // proceed past a bad certificate on the page
                        // where the password is typed; say so instead.
                        override fun onReceivedSslError(
                            view: WebView?,
                            handler: SslErrorHandler?,
                            error: SslError?
                        ) {
                            handler?.cancel()
                            if (!completed) {
                                loadError = "Koneksi aman ke Google gagal " +
                                    "(sertifikat tidak valid). Periksa " +
                                    "jaringan dan jam perangkat lalu coba lagi."
                            }
                        }

                        // The redirect chain can land on music.youtube.com
                        // and stall without a clean onPageFinished for
                        // that URL. Give the page a chance to finish
                        // (full cookie set + SESSION_INDEX), then fall
                        // back to capturing whatever session exists.
                        private fun scheduleFallback(view: WebView) {
                            if (captureStarted || fallbackScheduled ||
                                fallbackAttempts >= 15
                            ) return
                            fallbackAttempts++
                            fallbackScheduled = true
                            view.postDelayed({
                                // Reset first: if the cookies are
                                // still not usable, captureSession
                                // schedules the next recheck; leaving
                                // the flag set blocked every later
                                // fallback for this page.
                                fallbackScheduled = false
                                // Go through captureSession so the
                                // SESSION_INDEX script still runs;
                                // completing directly stored
                                // authUser 0 for any account. Judge
                                // by the page showing now, not the
                                // URL from 8s ago: the user may have
                                // gone back to switch accounts, and
                                // capturing then would save the
                                // account they are leaving.
                                val currentHost = view.url?.let {
                                    android.net.Uri.parse(it).host
                                }
                                if (!captureStarted &&
                                    currentHost == "music.youtube.com"
                                ) {
                                    captureSession(view, view.url)
                                }
                            }, 8000)
                        }

                        override fun doUpdateVisitedHistory(
                            view: WebView?, url: String?, isReload: Boolean
                        ) {
                            super.doUpdateVisitedHistory(view, url, isReload)
                            val host = url?.let { android.net.Uri.parse(it).host }
                            if (host != "music.youtube.com" || view == null) return
                            scheduleFallback(view)
                        }
                    }
                    if (resumeLogin) {
                        // Recreated mid-login (rotation/process
                        // death): resume from the jar as it is.
                        // Wiping it here restarted sign-in from the
                        // email step on every rotation. Logout and
                        // expiry clear the jar themselves, so a
                        // resumed jar never holds a dead session
                        // from a previous account.
                        loadUrl(LOGIN_URL)
                    } else {
                        startedEntry = entry
                        // Start from a clean cookie jar: logout
                        // removes cookies asynchronously, so opening
                        // login right after logout could otherwise
                        // silently sign the old account back in and
                        // capture its session. Web storage goes too:
                        // an abandoned login's local storage otherwise
                        // survives into the next person's sign-in
                        // (logout/expiry already clear both).
                        android.webkit.WebStorage.getInstance().deleteAllData()
                        CookieManager.getInstance().removeAllCookies {
                            post {
                                if (webViewRef[0] === this@apply) {
                                    loadUrl(LOGIN_URL)
                                }
                            }
                        }
                    }
                }
            }
        )
    }
}
