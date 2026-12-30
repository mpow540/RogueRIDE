package dev.digitalducktape.openride.ui.ride

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioManager
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.digitalducktape.openride.core.ride.RideSessionState
import dev.digitalducktape.openride.core.telemetry.ClassRideTelemetry
import dev.digitalducktape.openride.core.telemetry.NoOpTelemetry
import dev.digitalducktape.openride.ui.classes.YouTubeEmbed
import dev.digitalducktape.openride.ui.common.TimeFormat
import dev.digitalducktape.openride.core.data.VideoOverlaySettings
import dev.digitalducktape.openride.ui.designsystem.ForceDarkPalette
import dev.digitalducktape.openride.ui.designsystem.OrColors
import dev.digitalducktape.openride.ui.designsystem.OrSpacing
import dev.digitalducktape.openride.ui.designsystem.OrType
import dev.digitalducktape.openride.ui.designsystem.component.OrAccentButton
import dev.digitalducktape.openride.ui.designsystem.component.OrConfirmDialog
import dev.digitalducktape.openride.ui.designsystem.component.OrSecondaryButton
import dev.digitalducktape.openride.core.telemetry.MusicSurface
import dev.digitalducktape.openride.ui.music.MiniPlayer
import kotlinx.coroutines.launch

/**
 * The in-app class player (v2 spec, superseding the T10 YouTube-app handoff): a full-bleed
 * WebView streaming the class through YouTube's own embedded player, with live ride metrics
 * overlaid — timer and ride controls in the top left corner, [VideoMetricsOverlay] along the bottom.
 *
 * Fork change (rider, 2026-12-08): the ride controls go away five seconds after they're shown or
 * used and come back on a tap anywhere on the video; the elapsed time stays up on its own, with no
 * band. The metrics overlay stays up throughout. The tap reaches YouTube's player too, and the
 * controls slide out from the left in a small panel ([RideControls]), so YouTube's captions and
 * settings buttons in the top right corner stay in reach (rider's bike test, 2026-12-29).
 *
 * Ride state comes from the same [InRideViewModel] as the plain in-ride screen, and the
 * video tracks it: pausing the ride (Pause button or freewheel auto-pause) pauses the video
 * through the player API, resuming resumes it, and the video reaching its end finishes the
 * workout automatically.
 *
 * The rider can mute the class's own audio (#72) to ride to their music instead, which matters
 * most for scenic rides. It's a choice for this ride, not a setting: a class starts with its
 * sound on, so a coached class is never silent by surprise, unless the rider's music is already
 * playing as it opens, when it starts muted and the music carries on. While the class is muted
 * the music player shows beside the controls.
 *
 * The mute is the WebView's own (`WebViewCompat.setAudioMuted`) where it has one: the video
 * plays on untouched, and the WebView lets go of the sound, which Android gives to one app at a
 * time, so the music app can play without the class pausing. Unmuting takes the sound back, as
 * starting any class does. An older WebView falls back to the page's `openrideSetMuted`
 * ([YouTubeEmbed]), which has to restart the video where it was (a few seconds of black).
 */
@Composable
fun VideoRideScreen(
    viewModel: InRideViewModel,
    videoId: String,
    onRideEnded: (rideId: Long) -> Unit,
    modifier: Modifier = Modifier,
    classTelemetry: ClassRideTelemetry = remember { ClassRideTelemetry(NoOpTelemetry) },
    overlaySettings: VideoOverlaySettings = VideoOverlaySettings(),
    onOverlaySettingsChange: ((VideoOverlaySettings) -> Unit)? = null,
) {
    // Ride screens stay dark whatever theme the rider picked (metrics over video, zone colours).
    ForceDarkPalette()
    val uiState by viewModel.uiState.collectAsState(initial = InRideUiState())
    val scope = rememberCoroutineScope()
    // The ride controls slide away a few seconds after they're shown and come back on a tap
    // anywhere on the video; the elapsed time stays up on its own. They stay while the ride is
    // paused or the end-ride question is open.
    var controlsVisible by remember { mutableStateOf(true) }
    var controlsShownAt by remember { mutableStateOf(0L) }
    // Rides start on the slim bar, the rider's favourite; the full panel is a tap away.
    var metricsExpanded by rememberSaveable { mutableStateOf(false) }
    var showEndConfirmation by remember { mutableStateOf(false) }
    // A class started over the rider's own music starts muted: they chose the music first
    // (rider, 2026-11-12). Asked once, as the screen opens, before the class makes any sound.
    val context = LocalContext.current
    var classMuted by rememberSaveable { mutableStateOf(riderMusicPlaying(context)) }

    // Shared by the End Ride dialog and the video-completion auto-end. endRide() is a no-op
    // once the ride is over, and the summary follows from ShowSummaryWhenFinished either way,
    // as it does for a ride ended from the floating metrics card (#100).
    val currentElapsedSec by rememberUpdatedState(uiState.elapsedSec)
    LaunchedEffect(classMuted) { classTelemetry.muteState(classMuted) }
    // Any other way the class ends still closes it out, once (ClassRideTelemetry.end is idempotent):
    // the ride finishing or stopping without our buttons (sensor-driven or elsewhere), and the
    // screen being left (back, navigation). Disposal during a configuration change is
    // recreation, not leaving, so it is skipped; the new composition carries on with the same
    // ride and the same ClassRideTelemetry.
    val activity = context as? android.app.Activity
    var sawLive by remember { mutableStateOf(false) }
    LaunchedEffect(uiState.sessionState) {
        when (uiState.sessionState) {
            RideSessionState.Active, RideSessionState.Paused -> sawLive = true
            is RideSessionState.Finished -> classTelemetry.end(currentElapsedSec.toLong(), false)
            RideSessionState.Idle -> if (sawLive) classTelemetry.end(currentElapsedSec.toLong(), false)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            if (activity?.isChangingConfigurations != true) {
                classTelemetry.end(currentElapsedSec.toLong(), false)
            }
        }
    }
    val endRideAndShowSummary: (finished: Boolean) -> Unit = { finished ->
        // class_end fires once however the ride ends (End ride button, or the video finishing):
        // ClassRideTelemetry ignores the second call.
        classTelemetry.end(currentElapsedSec.toLong(), finished)
        scope.launch { viewModel.endRide() }
    }
    ShowSummaryWhenFinished(uiState.sessionState, onRideEnded)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            // A touch anywhere brings the ride controls back, but only watches: the touch still
            // reaches YouTube's own player underneath (captions, seek, settings) and the
            // overlay's buttons (rider's bike test, 2026-12-09).
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    controlsVisible = true
                    controlsShownAt = System.currentTimeMillis()
                }
            },
    ) {
        ClassPlayer(
            videoId = videoId,
            paused = uiState.isPaused,
            muted = classMuted,
            onVideoEnded = { endRideAndShowSummary(true) },
            onDuration = classTelemetry::videoDuration,
            onPlayerError = classTelemetry::playerError,
            modifier = Modifier.fillMaxSize(),
        )

        RideControls(
            uiState = uiState,
            classMuted = classMuted,
            controlsVisible = controlsVisible,
            onToggleMute = {
                classMuted = !classMuted
                controlsShownAt = System.currentTimeMillis()
            },
            onPauseResume = {
                if (uiState.isPaused) viewModel.resume() else viewModel.pause()
                controlsShownAt = System.currentTimeMillis()
            },
            onEndRide = { showEndConfirmation = true },
            modifier = Modifier.align(Alignment.TopStart),
        )

        VideoMetricsOverlay(
            uiState = uiState,
            expanded = metricsExpanded,
            onToggle = { metricsExpanded = !metricsExpanded },
            modifier = Modifier.align(Alignment.BottomCenter),
            settings = overlaySettings,
            onSettingsChange = onOverlaySettingsChange,
        )
    }

    // Hide the controls CONTROLS_HIDE_MS after they were last shown or used, unless the ride is
    // paused (Resume must stay in reach) or the end-ride question is up.
    LaunchedEffect(controlsVisible, controlsShownAt, uiState.isPaused, showEndConfirmation) {
        if (controlsVisible && !uiState.isPaused && !showEndConfirmation) {
            delay(CONTROLS_HIDE_MS)
            controlsVisible = false
        }
    }

    if (showEndConfirmation) {
        OrConfirmDialog(
            title = "End ride?",
            text = "This will stop and save your ride.",
            confirmText = "End ride",
            // The rider's colour, not red (rider's ask, 2026-10-21).
            destructive = false,
            onConfirm = {
                showEndConfirmation = false
                endRideAndShowSummary(false)
            },
            onDismiss = { showEndConfirmation = false },
        )
    }
}

/**
 * The WebView hosting YouTube's embedded player. Created once per [videoId]. [paused]
 * mirrors the *ride's* paused state into the player (see [YouTubeEmbed] for the page-side
 * functions), [muted] silences the class's own audio (#72), and [onVideoEnded] fires — already
 * on the UI thread — when playback completes.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun ClassPlayer(
    videoId: String,
    paused: Boolean,
    muted: Boolean,
    onVideoEnded: () -> Unit,
    onDuration: (Double) -> Unit,
    onPlayerError: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var webView by remember { mutableStateOf<WebView?>(null) }
    val currentOnVideoEnded by rememberUpdatedState(onVideoEnded)
    val currentOnDuration by rememberUpdatedState(onDuration)
    val currentOnPlayerError by rememberUpdatedState(onPlayerError)

    AndroidView(
        modifier = modifier,
        factory = { context ->
            WebView(context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                setBackgroundColor(android.graphics.Color.BLACK)
                settings.javaScriptEnabled = true
                // The class should start without the rider reaching for the screen mid-mount.
                settings.mediaPlaybackRequiresUserGesture = false
                webViewClient = WebViewClient()
                webChromeClient = WebChromeClient()
                addJavascriptInterface(
                    // JS-interface methods arrive on a WebView-internal thread; hop to the
                    // UI thread before touching Compose/navigation state.
                    VideoEndBridge(
                        onEnded = { post { currentOnVideoEnded() } },
                        onDuration = { seconds -> post { currentOnDuration(seconds) } },
                        onError = { code -> post { currentOnPlayerError(code) } },
                    ),
                    YouTubeEmbed.BRIDGE_NAME,
                )
                // H.264 for the class (#73), set before the page loads so it is in place when
                // the player first asks what the tablet can decode. A WebView too old for
                // document-start scripts plays as before.
                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    WebViewCompat.addDocumentStartJavaScript(
                        this,
                        YouTubeEmbed.H264_PREFERENCE_SCRIPT,
                        YouTubeEmbed.PLAYER_ORIGINS,
                    )
                }
                // Silent before the first frame when the class starts muted, so it never
                // takes the sound from the rider's music.
                val webViewMute = WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)
                if (webViewMute) WebViewCompat.setAudioMuted(this, muted)
                loadDataWithBaseURL(
                    YouTubeEmbed.BASE_URL,
                    YouTubeEmbed.html(videoId, startMuted = muted && !webViewMute),
                    "text/html",
                    "utf-8",
                    null,
                )
                webView = this
            }
        },
    )

    LaunchedEffect(webView, paused) {
        webView?.evaluateJavascript(if (paused) "openridePause()" else "openrideResume()", null)
    }

    LaunchedEffect(webView, muted) {
        val view = webView ?: return@LaunchedEffect
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) {
            WebViewCompat.setAudioMuted(view, muted)
        } else {
            view.evaluateJavascript(YouTubeEmbed.muteScript(muted), null)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webView?.apply {
                // Stop audio immediately on navigation away (End Ride → summary) rather
                // than whenever the view happens to be garbage collected.
                loadUrl("about:blank")
                destroy()
            }
        }
    }
}

/** Whether something is already playing music as the class opens: the rider's own app. */
private fun riderMusicPlaying(context: Context): Boolean =
    (context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.isMusicActive == true

/** Page → app callback surface injected as `window.OpenRideBridge` (see [YouTubeEmbed]). */
private class VideoEndBridge(
    private val onEnded: () -> Unit,
    private val onDuration: (Double) -> Unit,
    private val onError: (Int) -> Unit,
) {
    @JavascriptInterface
    fun onVideoEnded() = onEnded()

    /** The video's length in seconds, once the player knows it. */
    @JavascriptInterface
    fun onDuration(seconds: Double) = onDuration.invoke(seconds)

    /** YouTube's numeric IFrame error code; nothing else crosses over. */
    @JavascriptInterface
    fun onPlayerError(code: Int) = onError(code)
}

/**
 * The elapsed time in the top left corner and, while [controlsVisible], the ride's buttons in a
 * small dark panel that slides out from the left edge behind it. Nothing here reaches the top
 * right corner: YouTube's captions and settings buttons are there.
 */
@Composable
internal fun RideControls(
    uiState: InRideUiState,
    classMuted: Boolean,
    controlsVisible: Boolean,
    onToggleMute: () -> Unit,
    onPauseResume: () -> Unit,
    onEndRide: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val status = rideStatus(uiState)
    Column(modifier = modifier.fillMaxWidth()) {
        // Goal progress runs across the very top edge, the way the class player runs the
        // class timeline there.
        uiState.goalProgress?.let { GoalHairline(it) }
        Box {
            androidx.compose.animation.AnimatedVisibility(
                visible = controlsVisible,
                enter = slideInHorizontally { -it } + fadeIn(),
                exit = slideOutHorizontally { -it } + fadeOut(),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(OrSpacing.md)) {
                    ControlsPanel(
                        classMuted = classMuted,
                        isPaused = uiState.isPaused,
                        onToggleMute = onToggleMute,
                        onPauseResume = onPauseResume,
                        onEndRide = onEndRide,
                    )
                    // The rider's music in the class's place (#72). A status line takes the slot
                    // when there is one: there is room for either, not both.
                    if (classMuted && status == null) {
                        MiniPlayer(surface = MusicSurface.VIDEO_RIDE, modifier = Modifier.padding(top = OrSpacing.md))
                    }
                }
            }
            ElapsedAndStatus(uiState = uiState, status = status)
        }
    }
}

/** Mute, Pause and End ride, stacked under the space the elapsed time takes. */
@Composable
private fun ControlsPanel(
    classMuted: Boolean,
    isPaused: Boolean,
    onToggleMute: () -> Unit,
    onPauseResume: () -> Unit,
    onEndRide: () -> Unit,
) {
    Column(
        modifier = Modifier
            .width(ControlsPanelWidth)
            .background(ControlsPanelBacking, RoundedCornerShape(bottomEnd = 16.dp))
            // A tap that misses a button stops here instead of landing on the video.
            .pointerInput(Unit) {}
            .padding(start = OrSpacing.md, end = OrSpacing.md, top = ElapsedHeight, bottom = OrSpacing.md),
        verticalArrangement = Arrangement.spacedBy(OrSpacing.md),
    ) {
        OrSecondaryButton(
            text = YouTubeEmbed.muteLabel(classMuted),
            onClick = onToggleMute,
            modifier = Modifier.fillMaxWidth(),
        )
        OrSecondaryButton(
            text = if (isPaused) "Resume" else "Pause",
            onClick = onPauseResume,
            modifier = Modifier.fillMaxWidth(),
        )
        OrAccentButton(text = "End ride", onClick = onEndRide, modifier = Modifier.fillMaxWidth())
    }
}

/** Wide enough for "Unmute class" on one line. */
private val ControlsPanelWidth = 208.dp

/** The room the elapsed time takes at the top of the panel. */
private val ElapsedHeight = 80.dp
private val ControlsPanelBacking = Color(0xCC000000)

/** How long the ride controls stay up after being shown or used. */
private const val CONTROLS_HIDE_MS = 5_000L

/** Soft shadow under text laid straight on video, so it reads over bright sky. */
private val OnVideoShadow = Shadow(color = Color.Black.copy(alpha = 0.8f), offset = Offset(0f, 1f), blurRadius = 8f)

/** What the rider should know about the ride's state, if anything. */
private fun rideStatus(uiState: InRideUiState): String? = when {
    !uiState.sensorsAvailable -> "Sensors not detected"
    uiState.autoPaused -> "Auto-paused. Pedal to resume"
    uiState.isPaused -> "Ride paused"
    else -> null
}

/**
 * The elapsed time, and any status line, with no band behind them: always up, whether the ride
 * controls are showing or not. The status starts clear of the controls' panel.
 */
@Composable
private fun ElapsedAndStatus(uiState: InRideUiState, status: String?, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.padding(vertical = OrSpacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(OrSpacing.md),
    ) {
        Column(modifier = Modifier.width(ControlsPanelWidth).padding(start = OrSpacing.lg)) {
            Text(
                text = TimeFormat.elapsed(uiState.elapsedSec),
                style = OrType.MetricTimerCompact.copy(shadow = OnVideoShadow, fontSize = 26.sp, lineHeight = 30.sp),
                color = OrColors.OnBackground,
            )
            Text(text = "ELAPSED", style = OrType.Eyebrow.copy(shadow = OnVideoShadow), color = OrColors.OnBackground)
        }
        if (status != null) {
            Text(
                text = status,
                style = OrType.Subtitle.copy(shadow = OnVideoShadow),
                color = if (uiState.sensorsAvailable) OrColors.OnBackground else OrColors.Warning,
                maxLines = 1,
            )
        }
    }
}
