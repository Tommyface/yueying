package com.yueying.player.ui

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.yueying.player.data.source.ChallengeStore
import com.yueying.player.data.source.SourceAdapter

/**
 * 验证码/挑战手动验证流程页（M 批 #17）：全屏 WebView 打开源站，
 * 用户本人完成验证（滑块/点选/登录确认），点「完成验证」后把
 * WebView Cookie 回填该源 SourceContext 并持久化，调用方重试原请求。
 * 不自动解码、不注入脚本绕过——只是把浏览器验证结果带回 App。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun ChallengeVerifyDialog(
    adapter: SourceAdapter,
    onDone: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val base = adapter.manifest.baseUrls.firstOrNull() ?: ""
    val webViewRef = remember { arrayOfNulls<WebView>(1) }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Text("手动验证 · ${adapter.manifest.name}",
                        style = MaterialTheme.typography.titleMedium)
                    Text("在下方页面完成站点验证后点「完成验证」，" +
                        "验证 Cookie 将保存到本机并用于该源请求。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp))
                    Row(Modifier.padding(top = 10.dp)) {
                        Button(onClick = {
                            val cm = CookieManager.getInstance()
                            cm.flush()
                            val urls = listOfNotNull(
                                webViewRef[0]?.url, base).distinct()
                            val cookie = urls.mapNotNull { cm.getCookie(it) }
                                .flatMap { it.split(";") }
                                .map { it.trim() }.filter { it.contains("=") }
                                .distinctBy { it.substringBefore("=") }
                                .joinToString("; ")
                            if (cookie.isNotBlank()) {
                                ChallengeStore.save(context,
                                    adapter.manifest.id, cookie)
                                ChallengeStore.applyTo(context, adapter)
                                onDone(true)
                            } else {
                                onDone(false)
                            }
                        }) { Text("完成验证") }
                        OutlinedButton(onClick = onDismiss,
                            modifier = Modifier.padding(start = 8.dp)) {
                            Text("取消")
                        }
                    }
                }
                AndroidView(
                    factory = { ctx ->
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.userAgentString =
                                "Mozilla/5.0 (Linux; Android 14) " +
                                    "AppleWebKit/537.36 (KHTML, like Gecko) " +
                                    "Chrome/126.0 Mobile Safari/537.36"
                            CookieManager.getInstance()
                                .setAcceptThirdPartyCookies(this, true)
                            webViewClient = WebViewClient()
                            webViewRef[0] = this
                            if (base.isNotBlank()) loadUrl(base)
                        }
                    },
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
            }
        }
    }
}
