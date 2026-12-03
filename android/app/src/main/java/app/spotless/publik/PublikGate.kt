// SPDX-License-Identifier: GPL-3.0-or-later
// publik edition (publik/README.md): draws the gate's screens before the app (Publik.kt decides which
// screen, when, and the words), and Sign in with publik inside the app: publik's page in a full-screen
// web view that keeps nothing of publik. No browser opens.
package app.spotless.publik

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.spotless.design.Palette
import app.spotless.design.Typo
import kotlinx.coroutines.CompletableDeferred

/** Nothing of the app renders before the gate passes. */
@Composable
fun PublikGate(content: @Composable () -> Unit) {
    val context = LocalContext.current
    var passed by remember { mutableStateOf(false) }
    var shown by remember { mutableStateOf<Pair<Publik.Screen, CompletableDeferred<String>>?>(null) }
    var view by remember { mutableStateOf<Pair<String, CompletableDeferred<String>>?>(null) }
    LaunchedEffect(Unit) {
        Publik.init(context)
        Publik.ensureSignedIn(object : Publik.GateUI {
            override suspend fun show(screen: Publik.Screen): String =
                CompletableDeferred<String>().also { shown = screen to it }.await()
            override suspend fun signIn(embedUrl: String): String =
                CompletableDeferred<String>().also { view = embedUrl to it }.await().also { view = null }
        })
        passed = true
    }
    if (passed) { content(); return }
    val family = remember { Typo.family(context) }
    Box(Modifier.fillMaxSize().background(Palette.app).safeDrawingPadding(), contentAlignment = Alignment.Center) {
        val s = shown
        if (s == null) {
            BasicText("…", style = TextStyle(color = Palette.subdued, fontSize = 18.sp))
        } else {
            val (screen, press) = s
            Column(Modifier.fillMaxWidth().padding(horizontal = 28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                BasicText(screen.title, Modifier.testTag("publik-gate-title"),
                    style = TextStyle(color = Palette.text, fontSize = 26.sp, fontWeight = FontWeight.Bold, fontFamily = family, textAlign = TextAlign.Center))
                Spacer(Modifier.height(12.dp))
                BasicText(screen.body, style = TextStyle(color = Palette.subdued, fontSize = 16.sp, lineHeight = 22.sp, fontFamily = family, textAlign = TextAlign.Center))
                screen.note?.let {
                    Spacer(Modifier.height(10.dp))
                    BasicText(it, style = TextStyle(color = Palette.dim, fontSize = 14.sp, fontFamily = family, textAlign = TextAlign.Center))
                }
                Spacer(Modifier.height(28.dp))
                screen.buttons.forEachIndexed { i, (action, label) ->
                    if (i > 0) Spacer(Modifier.height(10.dp))
                    Box(Modifier.fillMaxWidth().height(52.dp).clip(RoundedCornerShape(26.dp))
                        .background(if (i == 0) Palette.accent else Palette.tinted)
                        .clickable { shown = null; press.complete(action) }.testTag("publik-gate-$action"),
                        contentAlignment = Alignment.Center) {
                        BasicText(label, style = TextStyle(color = if (i == 0) Color.Black else Palette.text, fontSize = 16.sp,
                            fontWeight = FontWeight.Bold, fontFamily = family))
                    }
                }
            }
        }
        view?.let { (url, end) -> PublikSignIn(url) { if (!end.isCompleted) end.complete(it) } }
    }
}

/** publik's sign-in page, full screen. onEnd("done"): the page loaded /embed/done. onEnd("closed"): Close, or the back button. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun PublikSignIn(url: String, onEnd: (String) -> Unit) {
    BackHandler { forgetPublikCookies(); onEnd("closed") }
    Column(Modifier.fillMaxSize().background(Color.White).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.End) {
            Box(Modifier.clickable { forgetPublikCookies(); onEnd("closed") }.padding(12.dp).testTag("publik-sign-in-close")) {
                BasicText("Close", style = TextStyle(color = Color.Black, fontSize = 16.sp, fontWeight = FontWeight.SemiBold))
            }
        }
        AndroidView(modifier = Modifier.fillMaxSize(), factory = { ctx ->
            WebView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.cacheMode = WebSettings.LOAD_NO_CACHE
                settings.setSupportMultipleWindows(false) // a link that asks for a new window loads here, never in another app
                @Suppress("DEPRECATION") settings.saveFormData = false
                webViewClient = object : WebViewClient() {
                    // https only, in this view; a refused URL goes nowhere and no other app opens.
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                        !request.url.toString().startsWith("https://")
                    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                        if (Publik.isEmbedDoneUrl(url)) { forgetPublikCookies(); onEnd("done") }
                    }
                    override fun onPageFinished(view: WebView, url: String) {
                        if (Publik.isEmbedDoneUrl(url)) { forgetPublikCookies(); onEnd("done") }
                    }
                }
                loadUrl(url)
            }
        }, onRelease = { it.stopLoading(); it.destroy() })
    }
}

/** A session that keeps nothing of publik: its cookies go when the view closes. The app's other cookies stay. */
private fun forgetPublikCookies() {
    val cm = CookieManager.getInstance()
    for (host in listOf("https://publikhq.com", "https://www.publikhq.com")) {
        cm.getCookie(host)?.split(';')?.map { it.substringBefore('=').trim() }?.filter { it.isNotEmpty() }?.forEach { name ->
            cm.setCookie(host, "$name=; Max-Age=0; Path=/")
            cm.setCookie(host, "$name=; Max-Age=0; Path=/; Domain=publikhq.com")
        }
    }
    cm.flush()
}
