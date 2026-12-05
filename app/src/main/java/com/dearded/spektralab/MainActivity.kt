package com.dearded.spektralab

import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme

class MainActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(AppLocale.wrapBase(newBase))
    }

    companion object {
        /** From the processing notification: open the 正在处理 list. */
        const val ACTION_SHOW_QUEUE = "com.dearded.spektralab.SHOW_QUEUE"
    }

    private val viewModel: EditorViewModel by viewModels()
    private var incoming: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        // ui-motion_splash.md 6: the system splash, then LaunchIntro from the same strip.
        // No keep-on-screen condition: the intro, not the splash, waits for the engine.
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC
        // The camera sounds load while the first frame lays out (Feedback.kt).
        Thread({ Feedback.warm(this) }, "feedback").apply { isDaemon = true; start() }
        val intro = savedInstanceState == null && launchIntroWanted(this, intent)
        splash.setOnExitAnimationListener { p ->
            if (intro) {
                val r = android.graphics.Rect()
                if (p.iconView.getGlobalVisibleRect(r)) LaunchIcon.rect = r
                // The AVD's wipe runs 450 ms from iconAnimationStartMillis (0 below API 31: still icon).
                val start = p.iconAnimationStartMillis
                LaunchIcon.wipe = if (start <= 0L) 1f
                    else ((System.currentTimeMillis() - start) / 450f).coerceIn(0f, 1f)
            }
            p.view.animate().alpha(0f).setDuration(120).withEndAction { p.remove() }.start()
        }
        // The UI is always dark: without this, a phone in light mode draws dark
        // status-bar icons on the dark top bar, where they vanish.
        enableEdgeToEdge(
            statusBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        // UI2.md 5: HyperOS paints a scrim behind a 3-button nav bar unless told not to;
        // the floating toolbar needs the bar clear behind it.
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        DisplayColor.attach(this)
        if (savedInstanceState == null) { handleIntent(intent); Updater.onLaunch(this) }
        setContent {
            // Always dark: judging a print against a white UI skews it.
            AppLocaleHost { SpektraTheme {
                ProvideDarkroomAssistant(viewModel) { AppScreens(viewModel) }
                ImportHost(viewModel)
                // Over everything, until the engine is ready (600 ms to 1.6 s) or a tap skips it.
                var showIntro by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(intro) }
                if (showIntro) {
                    val ui by viewModel.ui.collectAsState()
                    LaunchIntro(ready = ui.ready, onDone = { showIntro = false })
                }
            } }
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        DisplayColor.attach(this)
    }

    // MIUI/HyperOS kills background apps hard; giving the GPU pool back when
    // asked keeps this process off the low-memory killer's list.
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        viewModel.trimMemory(level)
        Thumbnails.trimMemory(level)
        FilmThumbs.trimMemory(level)
    }

    // 拖动时请求高刷 (FrameRateBoost.kt): read only, the event goes on to super unchanged.
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        FrameRateBoost.observe(this, ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun onStop() {
        viewModel.flushPendingEdits()
        FrameRateBoost.onStop(this)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        incoming?.cancel()
        if (intent?.action == ACTION_SHOW_QUEUE) { viewModel.showQueue(true); return }
        val uris: List<Uri> = when (intent?.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE ->
                (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                 else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)).orEmpty()
            Intent.ACTION_VIEW -> listOfNotNull(intent.data)
            else -> emptyList()
        }
        if (uris.isEmpty()) return
        // A photo opens in the editor; anything else is a style or film to import (StyleImport.kt).
        incoming = lifecycleScope.launch {
            // A document provider can perform network IO even for its name or MIME type.
            val photo = withContext(Dispatchers.IO) {
                SourceLoader(applicationContext).isExternalPhoto(uris.first(), intent?.type)
            }
            if (photo) { viewModel.open(uris.first()); viewModel.externalOpens.tryEmit(Unit) }
            else ImportRequests.add(uris)
        }
    }
}

@Composable
internal fun ProvideDarkroomAssistant(editor: EditorViewModel, content: @Composable () -> Unit) {
    if (!BuildConfig.DEBUG || !assistantBuildAllowed) {
        content()
        return
    }
    var showService by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val runtime = editor.assistantRuntime
    val settings = remember(editor, scope) { AssistantRuntimeSettingsPort(scope, runtime, editor.assistantPreferences) }
    val session = remember(editor, scope) {
        AssistantSessionPort(scope, editor.assistantSession, runtime.state, editor.ui,
            editor::canOpenAssistant, editor::canAnalyzeAssistantPreview, editor::undo) { showService = true }
    }
    CompositionLocalProvider(LocalAssistant provides session, LocalAssistantSettings provides settings) {
        content()
        if (showService) AssistantSettingsSheet(settings) { showService = false }
    }
}
