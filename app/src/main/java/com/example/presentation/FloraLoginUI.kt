package com.example.presentation

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.ui.theme.DarkBackground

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
    onBack: () -> Unit,
    onDone: () -> Unit
) {
    // Plain holder, not snapshot state: assigning it in the AndroidView
    // factory must not trigger recomposition.
    val webViewRef = remember { arrayOfNulls<WebView>(1) }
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

        AndroidView(
            modifier = Modifier.fillMaxSize(),
            onRelease = { if (webViewRef[0] === it) webViewRef[0] = null; it.destroy() },
            factory = { context ->
                WebView(context).apply {
                    webViewRef[0] = this
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.userAgentString =
                        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    webViewClient = object : WebViewClient() {
                        private var finished = false

                        private fun captureSession(url: String?) {
                            val host = url?.let { android.net.Uri.parse(it).host }
                            if (finished || host != "music.youtube.com") return
                            val cookies = CookieManager.getInstance()
                                .getCookie("https://music.youtube.com")
                            // A substring match also passes an empty
                            // SAPISID value; require a usable session.
                            val session = cookies?.takeIf {
                                com.example.online.YouTubeMusicClient
                                    .hasUsableSession(it)
                            } ?: return
                            finished = true
                            viewModel.saveOnlineSession(session)
                            onDone()
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            captureSession(url)
                        }

                        // The redirect chain can land on music.youtube.com
                        // and move on (or stall) without a clean
                        // onPageFinished for that URL; history updates
                        // still see it, and the session cookie is set
                        // by then.
                        override fun doUpdateVisitedHistory(
                            view: WebView?, url: String?, isReload: Boolean
                        ) {
                            super.doUpdateVisitedHistory(view, url, isReload)
                            captureSession(url)
                        }
                    }
                    // Start from a clean cookie jar: logout removes
                    // cookies asynchronously, so opening login right
                    // after logout could otherwise silently sign the
                    // old account back in and capture its session.
                    val loginUrl =
                        "https://accounts.google.com/ServiceLogin?service=youtube" +
                            "&continue=https://music.youtube.com"
                    CookieManager.getInstance().removeAllCookies {
                        post { if (webViewRef[0] === this@apply) loadUrl(loginUrl) }
                    }
                }
            }
        )
    }
}
