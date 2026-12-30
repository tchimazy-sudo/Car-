package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.lan.LanMultiplayerManager
import com.example.ui.theme.MyApplicationTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val GAME_ASSET_URL = "file:///android_asset/index.html"

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge()
        enterImmersiveMode()

        setContent {
            MyApplicationTheme {
                ArenaHostScreen()
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enterImmersiveMode()
        }
    }

    private fun enterImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
}

private class GameBridge(
    private val onEngineError: (String) -> Unit,
    private val onSaveZip: (filename: String, base64Data: String) -> Unit,
    private val onMpHost: (playerName: String) -> Unit,
    private val onMpDiscover: () -> Unit,
    private val onMpStopDiscover: () -> Unit,
    private val onMpJoin: (ip: String, port: Int) -> Unit,
    private val onMpSend: (payload: String, targetPeerId: String) -> Unit,
    private val onMpLeave: () -> Unit,
) {
    @JavascriptInterface
    fun onLoadError(message: String) {
        onEngineError(message)
    }

    @JavascriptInterface
    fun saveZipBase64(filename: String, base64Data: String) {
        onSaveZip(filename, base64Data)
    }

    @JavascriptInterface
    fun mpHost(playerName: String) {
        onMpHost(playerName)
    }

    @JavascriptInterface
    fun mpDiscover() {
        onMpDiscover()
    }

    @JavascriptInterface
    fun mpStopDiscover() {
        onMpStopDiscover()
    }

    @JavascriptInterface
    fun mpJoin(ip: String, port: Int) {
        onMpJoin(ip, port)
    }

    @JavascriptInterface
    fun mpSend(payload: String, targetPeerId: String) {
        onMpSend(payload, targetPeerId)
    }

    @JavascriptInterface
    fun mpLeave() {
        onMpLeave()
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun ArenaHostScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var loadError by remember { mutableStateOf<String?>(null) }
    var reloadToken by remember { mutableIntStateOf(0) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var pendingZipBytes by remember { mutableStateOf<ByteArray?>(null) }
    var pendingNearbyAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    val lanManager = remember {
        LanMultiplayerManager(
            context = context.applicationContext,
            emitToWebView = { jsonEvent ->
                val wv = webViewRef ?: return@LanMultiplayerManager
                val quoted = JSONObject.quote(jsonEvent)
                wv.evaluateJavascript("window.onLanEvent && window.onLanEvent(JSON.parse($quoted));", null)
            },
        )
    }

    val nearbyPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ ->
        // Proceed either way; NSD falls back to manual IP entry gracefully if denied
        val action = pendingNearbyAction
        pendingNearbyAction = null
        action?.invoke()
    }

    fun runWithNearbyPermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.NEARBY_WIFI_DEVICES,
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                action()
            } else {
                pendingNearbyAction = action
                nearbyPermissionLauncher.launch(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
        } else {
            action()
        }
    }

    val saveZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri: Uri? ->
        val bytes = pendingZipBytes
        pendingZipBytes = null
        val wv = webViewRef
        if (uri == null || bytes == null) {
            wv?.post {
                wv.evaluateJavascript("window.onGodotZipSaved && window.onGodotZipSaved('Save cancelled.');", null)
            }
            return@rememberLauncherForActivityResult
        }
        CoroutineScope(Dispatchers.IO).launch {
            val savedOk = runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                    out.flush()
                } ?: error("Cannot open output stream")
            }.isSuccess
            withContext(Dispatchers.Main) {
                val msg = if (savedOk) "Saved GarageDeathArena_Godot.zip!" else "Failed to save zip file."
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                wv?.evaluateJavascript("window.onGodotZipSaved && window.onGodotZipSaved('$msg');", null)
            }
        }
    }

    DisposableEffect(lifecycleOwner, webViewRef) {
        val observer = LifecycleEventObserver { _, event ->
            val wv = webViewRef ?: return@LifecycleEventObserver
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    wv.onResume()
                    wv.resumeTimers()
                    wv.requestFocus()
                }
                Lifecycle.Event.ON_PAUSE -> {
                    wv.onPause()
                    wv.pauseTimers()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            lanManager.destroy()
            webViewRef?.apply {
                stopLoading()
                removeJavascriptInterface("AndroidBridge")
                destroy()
            }
            webViewRef = null
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .testTag("game_webview"),
            factory = { context ->
                WebView(context).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    setBackgroundColor(Color.parseColor("#181410"))
                    setLayerType(View.LAYER_TYPE_HARDWARE, null)
                    isFocusable = true
                    isFocusableInTouchMode = true
                    overScrollMode = View.OVER_SCROLL_NEVER
                    isVerticalScrollBarEnabled = false
                    isHorizontalScrollBarEnabled = false

                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        cacheMode = WebSettings.LOAD_DEFAULT
                        useWideViewPort = true
                        loadWithOverviewMode = true
                        allowFileAccess = false
                        allowContentAccess = false
                        builtInZoomControls = false
                        displayZoomControls = false
                        setSupportZoom(false)
                    }

                    addJavascriptInterface(
                        GameBridge(
                            onEngineError = { msg -> post { loadError = msg } },
                            onSaveZip = { rawName, base64Data ->
                                val safeName = rawName
                                    .replace(Regex("[^A-Za-z0-9._-]"), "_")
                                    .ifBlank { "GarageDeathArena_Godot.zip" }
                                post {
                                    runCatching { Base64.decode(base64Data, Base64.DEFAULT) }
                                        .onSuccess { bytes ->
                                            pendingZipBytes = bytes
                                            saveZipLauncher.launch(safeName)
                                        }
                                        .onFailure {
                                            evaluateJavascript(
                                                "window.onGodotZipSaved && window.onGodotZipSaved('Export decode failed.');",
                                                null,
                                            )
                                        }
                                }
                            },
                            onMpHost = { name ->
                                val cleanName = name.trim().take(16).ifBlank { "HOST" }
                                post { runWithNearbyPermission { lanManager.startHost(cleanName) } }
                            },
                            onMpDiscover = {
                                post { runWithNearbyPermission { lanManager.startDiscovery() } }
                            },
                            onMpStopDiscover = {
                                post { lanManager.stopDiscovery() }
                            },
                            onMpJoin = { ip, port ->
                                val safePort = if (port in 1024..65535) port else LanMultiplayerManager.GAME_PORT
                                post { lanManager.joinHost(ip, safePort) }
                            },
                            onMpSend = { payload, targetPeerId ->
                                lanManager.send(payload, targetPeerId)
                            },
                            onMpLeave = {
                                post { lanManager.stopAll() }
                            },
                        ),
                        "AndroidBridge",
                    )

                    webChromeClient = WebChromeClient()
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): Boolean {
                            val url = request?.url?.toString() ?: return false
                            return !url.startsWith("file:///android_asset/")
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?,
                        ) {
                            if (request?.isForMainFrame == true) {
                                loadError = error?.description?.toString() ?: "Load failed"
                            }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            view?.requestFocus()
                        }
                    }

                    webViewRef = this
                    loadUrl(GAME_ASSET_URL)
                    requestFocus()
                }
            },
            update = { webView ->
                if (webView.tag != reloadToken) {
                    webView.tag = reloadToken
                    if (reloadToken > 0) {
                        webView.loadUrl(GAME_ASSET_URL)
                        webView.requestFocus()
                    }
                }
            },
        )

        if (loadError != null) {
            ErrorOverlay(
                onRetry = {
                    loadError = null
                    reloadToken += 1
                },
            )
        }
    }
}

@Composable
private fun ErrorOverlay(onRetry: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background.copy(alpha = 0.96f))
            .safeDrawingPadding()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.widthIn(max = 420.dp),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Warning,
                    contentDescription = stringResource(R.string.error_load_title),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(44.dp),
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.error_load_title),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.error_load_message),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(20.dp))
                Button(
                    onClick = onRetry,
                    modifier = Modifier.testTag("retry_button"),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.size(8.dp))
                    Text(
                        text = stringResource(R.string.action_retry),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}
