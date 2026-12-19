package com.example.presentation

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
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
            onRelease = { it.destroy() },
            factory = { context ->
                WebView(context).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.userAgentString =
                        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    webViewClient = object : WebViewClient() {
                        private var finished = false
                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            val host = url?.let { android.net.Uri.parse(it).host }
                            if (!finished && host == "music.youtube.com") {
                                val cookies = CookieManager.getInstance()
                                    .getCookie("https://music.youtube.com")
                                if (!cookies.isNullOrBlank() &&
                                    (cookies.contains("SAPISID=") || cookies.contains("__Secure-3PAPISID="))
                                ) {
                                    finished = true
                                    viewModel.saveOnlineSession(cookies)
                                    onDone()
                                }
                            }
                        }
                    }
                    loadUrl(
                        "https://accounts.google.com/ServiceLogin?service=youtube" +
                            "&continue=https://music.youtube.com"
                    )
                }
            }
        )
    }
}
