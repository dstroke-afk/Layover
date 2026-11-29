package com.intj.layover.ui.components

import android.graphics.BitmapFactory
import android.graphics.Outline
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.intj.layover.calling.OneWayVideoCallPolicy
import com.intj.layover.calling.VideoSurfaceBindingCoordinator
import com.intj.layover.calling.VoiceCallPhase
import com.intj.layover.calling.VoiceCallUiState
import com.intj.layover.diagnostics.LayoverFileLogger
import com.intj.layover.ui.screens.initialsForName
import com.intj.layover.ui.theme.LayoverTheme
import com.intj.layover.wifi.PeerDpCacheStore
import kotlinx.coroutines.delay
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import java.io.File
import java.util.Locale

private val CallGreen = Color(0xFF22C55E)
private val CallRed = Color(0xFFEF4444)

private fun formatCallDuration(elapsedMillis: Long): String {
    val totalSeconds = (elapsedMillis / 1000L).coerceAtLeast(0L)
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.ROOT, "%02d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
    }
}

/**
 * Decodes the remote peer's profile picture for call UIs, preferring a verified cropped full-res
 * disk cache file (`dp_v2_*`) and falling back to compact BLE avatar bytes.
 */
@Composable
fun rememberCallPeerAvatarBitmap(
    croppedAvatarPath: String?,
    avatarBytes: ByteArray?
): ImageBitmap? {
    val validCroppedPath = remember(croppedAvatarPath) {
        croppedAvatarPath?.takeIf {
            PeerDpCacheStore.isCroppedPeerDpPath(it) && File(it).exists()
        }
    }
    val croppedBitmap = remember(validCroppedPath) {
        validCroppedPath?.let { path -> decodeSampledImageBitmap(path, maxDim = 512) }
    }
    val bytesBitmap = remember(avatarBytes, croppedBitmap) {
        if (croppedBitmap != null) {
            null
        } else {
            avatarBytes?.takeIf { it.isNotEmpty() }?.let { bytes ->
                runCatching {
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                }.getOrNull()
            }
        }
    }
    return croppedBitmap ?: bytesBitmap
}

/**
 * Active call UI for outgoing, connecting, and connected audio-only & one-way front-camera video
 * calls. Incoming calls are handled by the dedicated [com.intj.layover.ui.screens.IncomingCallScreen].
 *
 * Rendered directly inside the Activity's root overlay layer (with the underlying NavGraph drawing
 * suppressed while active) so [SurfaceViewRenderer] punches cleanly through the window on Android 13+
 * and re-initializes + re-attaches cleanly across foreground/background transitions on Android 16.
 *
 * Displays ONLY the human-readable peer display name, verification status, video stream (when
 * applicable), and unified controls (Mute, Speaker, Hang Up). Never renders any `online_key`.
 */
@Composable
fun VoiceCallOverlay(
    callState: VoiceCallUiState,
    localVideoTrack: VideoTrack? = null,
    remoteVideoTrack: VideoTrack? = null,
    eglBaseContextProvider: (() -> EglBase.Context)? = null,
    onHangUp: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit
) {
    if (callState.callPhase == VoiceCallPhase.IDLE ||
        callState.callPhase == VoiceCallPhase.INCOMING_RINGING
    ) {
        return
    }

    // Consume back press while an active call overlay is displayed so navigation underneath is not popped.
    BackHandler(enabled = true) { /* Keep active call visible */ }

    val colors = LayoverTheme.colors
    var elapsedMillis by remember(callState.callConnectedAtMillis) {
        mutableLongStateOf(
            callState.callConnectedAtMillis?.let { (System.currentTimeMillis() - it).coerceAtLeast(0L) } ?: 0L
        )
    }

    LaunchedEffect(callState.callPhase, callState.callConnectedAtMillis) {
        val startedAt = callState.callConnectedAtMillis
        if (callState.callPhase == VoiceCallPhase.CONNECTED && startedAt != null) {
            while (true) {
                elapsedMillis = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
                delay(1_000L)
            }
        } else {
            elapsedMillis = 0L
        }
    }

    val remoteTitle = callState.remotePeerName?.takeIf { it.isNotBlank() } ?: "Layover Peer"
    val initials = remember(remoteTitle) { initialsForName(remoteTitle, fallback = "L") }
    val remotePeerAvatarBitmap = rememberCallPeerAvatarBitmap(
        croppedAvatarPath = callState.remotePeerCroppedAvatarPath,
        avatarBytes = callState.remotePeerAvatarBytes
    )
    val isVideoCall = callState.callMediaType.isVideo
    val role = callState.callRole
    // Strictly separate remote vs. local tracks:
    // - Main full-screen SurfaceViewRenderer ALWAYS renders remoteVideoTrack ONLY (never local camera).
    // - Dedicated corner PiP SurfaceViewRenderer renders localVideoTrack ONLY (mirrored self-preview).
    val mainRemoteVideoTrack = OneWayVideoCallPolicy.resolveMainRemoteTrack(
        mediaType = callState.callMediaType,
        role = role,
        callPhase = callState.callPhase,
        remoteTrack = remoteVideoTrack
    )
    val localPipVideoTrack = OneWayVideoCallPolicy.resolveLocalPreviewTrack(
        mediaType = callState.callMediaType,
        role = role,
        callPhase = callState.callPhase,
        localTrack = localVideoTrack
    )

    val statusText = when (callState.callPhase) {
        VoiceCallPhase.OUTGOING_RINGING -> if (isVideoCall) "Video ringing..." else "Ringing..."
        VoiceCallPhase.CONNECTING -> callState.statusBanner ?: "Connecting..."
        VoiceCallPhase.CONNECTED -> formatCallDuration(elapsedMillis)
        else -> ""
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                // Consume pointer events so touches do not fall through to the NavGraph behind the call UI.
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent()
                    }
                }
            }
    ) {
        // Main full-screen SurfaceViewRenderer strictly bound to the REMOTE VideoTrack only.
        if (isVideoCall && eglBaseContextProvider != null) {
            key("remote", callState.foregroundRebindGeneration) {
                WebRtcVideoSurface(
                    videoTrack = mainRemoteVideoTrack,
                    eglBaseContextProvider = eglBaseContextProvider,
                    isMirrored = false,
                    zOrderMediaOverlay = false,
                    cornerRadiusDp = 0f,
                    surfaceLabel = "remote-main",
                    rebindGeneration = callState.foregroundRebindGeneration,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        // Paint the opaque dark call backdrop ONLY when the remote video track is not active yet;
        // once remote video is active, use translucent top/bottom scrims so the remote feed is unobstructed.
        if (!isVideoCall || mainRemoteVideoTrack == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color(0xFF07131F),
                                Color(0xFF0E2236),
                                Color(0xFF07131F)
                            )
                        )
                    )
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to Color(0xBB050D17),
                            0.28f to Color.Transparent,
                            0.68f to Color.Transparent,
                            1.0f to Color(0xCC050D17)
                        )
                    )
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Top encryption, video mode & ICE badges
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                val e2eeLabel = when {
                    callState.isKeyVerified && callState.isFrameEncryptionActive ->
                        "Verified E2EE • Frame AES-GCM"
                    callState.isKeyVerified ->
                        "Verified E2EE Key Exchange"
                    else ->
                        "Verifying E2EE Keys..."
                }
                Surface(
                    color = Color(0xCC0C2418),
                    shape = RoundedCornerShape(999.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = null,
                            tint = CallGreen,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = e2eeLabel,
                            color = CallGreen,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                if (isVideoCall) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Surface(
                        color = Color(0xBB0B2233),
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.Videocam,
                                contentDescription = null,
                                tint = colors.cyanPrimary,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Two-Way Video • $remoteTitle",
                                color = colors.cyanPrimary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }

                callState.safetyCode?.let { code ->
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Security code: $code",
                        color = Color(0xFFD6E4F0),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium
                    )
                }

                callState.iceRouteLabel?.let { iceLabel ->
                    Spacer(modifier = Modifier.height(6.dp))
                    Surface(
                        color = Color(0x990A2438),
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Text(
                            text = iceLabel,
                            color = colors.cyanPrimary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                        )
                    }
                }

                if (isVideoCall && mainRemoteVideoTrack != null) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = remoteTitle,
                        color = Color.White,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = statusText,
                        color = if (callState.callPhase == VoiceCallPhase.CONNECTED) CallGreen else Color(0xFFD6E4F0),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = if (callState.callPhase == VoiceCallPhase.CONNECTED) {
                            FontFamily.Monospace
                        } else {
                            FontFamily.Default
                        }
                    )
                }
            }

            // Flexible middle region between top badges and the single-row bottom action bar.
            // Hosting the floating local camera PiP inside this weighted Box guarantees it always
            // stays above the Mute / Speaker / Hang Up controls with clear separation.
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                // Center avatar block when in audio-only call or while waiting for remote video track
                if (!isVideoCall || mainRemoteVideoTrack == null) {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .size(132.dp)
                                .clip(CircleShape)
                                .background(Color(0x2200D4FF))
                                .border(
                                    2.dp,
                                    if (callState.callPhase == VoiceCallPhase.CONNECTED) CallGreen else colors.cyanPrimary,
                                    CircleShape
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(116.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFF14283D)),
                                contentAlignment = Alignment.Center
                            ) {
                                if (remotePeerAvatarBitmap != null) {
                                    Image(
                                        bitmap = remotePeerAvatarBitmap,
                                        contentDescription = "$remoteTitle profile picture",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .clip(CircleShape)
                                    )
                                } else {
                                    Text(
                                        text = initials,
                                        color = colors.cyanPrimary,
                                        fontSize = 36.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(24.dp))

                        Text(
                            text = remoteTitle,
                            color = Color.White,
                            fontSize = 26.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        )

                        Spacer(modifier = Modifier.height(12.dp))

                        Text(
                            text = if (isVideoCall && callState.callPhase == VoiceCallPhase.CONNECTED) {
                                "Waiting for $remoteTitle's camera..."
                            } else {
                                statusText
                            },
                            color = if (callState.callPhase == VoiceCallPhase.CONNECTED) CallGreen else Color(0xFFB4C6D8),
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = if (callState.callPhase == VoiceCallPhase.CONNECTED && !isVideoCall) {
                                FontFamily.Monospace
                            } else {
                                FontFamily.Default
                            }
                        )
                    }
                }

                // Dedicated corner self-preview PiP strictly bound to localVideoTrack (mirrored, overlay surface),
                // anchored cleanly above the bottom control bar with 16.dp bottom clearance.
                if (isVideoCall && localPipVideoTrack != null && eglBaseContextProvider != null) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(bottom = 16.dp)
                            .size(width = 96.dp, height = 136.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .border(1.5.dp, colors.cyanPrimary.copy(alpha = 0.85f), RoundedCornerShape(14.dp))
                    ) {
                        key("local-pip", callState.foregroundRebindGeneration) {
                            WebRtcVideoSurface(
                                videoTrack = localPipVideoTrack,
                                eglBaseContextProvider = eglBaseContextProvider,
                                isMirrored = true,
                                zOrderMediaOverlay = true,
                                cornerRadiusDp = 14f,
                                surfaceLabel = "local-pip",
                                rebindGeneration = callState.foregroundRebindGeneration,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                }
            }

            // Unified bottom call controls: single horizontal action row (Mute, Speaker, Hang Up)
            Surface(
                color = Color(0x9906111C),
                shape = RoundedCornerShape(28.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CallRoundActionButton(
                        icon = if (callState.isMuted) Icons.Default.MicOff else Icons.Default.Mic,
                        label = if (callState.isMuted) "Unmute" else "Mute",
                        containerColor = if (callState.isMuted) colors.cyanPrimary else Color(0xCC1D334A),
                        contentColor = if (callState.isMuted) Color(0xFF07131F) else Color.White,
                        buttonSizeDp = 60,
                        onClick = onToggleMute
                    )
                    CallRoundActionButton(
                        icon = Icons.AutoMirrored.Filled.VolumeUp,
                        label = if (callState.isSpeakerOn) "Speaker On" else "Speaker",
                        containerColor = if (callState.isSpeakerOn) colors.cyanPrimary else Color(0xCC1D334A),
                        contentColor = if (callState.isSpeakerOn) Color(0xFF07131F) else Color.White,
                        buttonSizeDp = 60,
                        onClick = onToggleSpeaker
                    )
                    CallRoundActionButton(
                        icon = Icons.Default.CallEnd,
                        label = "Hang Up",
                        containerColor = CallRed,
                        contentColor = Color.White,
                        buttonSizeDp = 60,
                        onClick = onHangUp
                    )
                }
            }
        }
    }
}

private class SurfaceRendererHostHandle(
    val view: SurfaceViewRenderer,
    val holderCallback: SurfaceHolder.Callback,
    val layoutListener: View.OnLayoutChangeListener,
    val attachListener: View.OnAttachStateChangeListener
)

@Composable
private fun WebRtcVideoSurface(
    videoTrack: VideoTrack?,
    eglBaseContextProvider: () -> EglBase.Context,
    isMirrored: Boolean,
    zOrderMediaOverlay: Boolean,
    cornerRadiusDp: Float,
    surfaceLabel: String,
    rebindGeneration: Int,
    modifier: Modifier = Modifier
) {
    val coordinator = remember {
        VideoSurfaceBindingCoordinator<VideoTrack, SurfaceViewRenderer>(
            onInitRenderer = { renderer, eglCtx ->
                val eglContext = eglCtx as EglBase.Context
                val rendererEvents = object : RendererCommon.RendererEvents {
                    override fun onFirstFrameRendered() {
                        LayoverFileLogger.log(
                            "VoiceCallOverlay[$surfaceLabel]: SurfaceViewRenderer rendered first video frame (mirrored=$isMirrored, gen=$rebindGeneration)"
                        )
                    }

                    override fun onFrameResolutionChanged(videoWidth: Int, videoHeight: Int, rotation: Int) {
                        LayoverFileLogger.log(
                            "VoiceCallOverlay[$surfaceLabel]: frame resolution ${videoWidth}x$videoHeight rot=$rotation"
                        )
                    }
                }
                runCatching {
                    renderer.init(eglContext, rendererEvents)
                    LayoverFileLogger.log("VoiceCallOverlay[$surfaceLabel]: SurfaceViewRenderer.init completed (gen=$rebindGeneration)")
                    true
                }.onFailure { err ->
                    LayoverFileLogger.log("VoiceCallOverlay[$surfaceLabel]: SurfaceViewRenderer.init failed: ${err.message}")
                }.getOrDefault(false)
            },
            onReleaseRenderer = { renderer ->
                runCatching { renderer.clearImage() }
                runCatching { renderer.release() }
                LayoverFileLogger.log("VoiceCallOverlay[$surfaceLabel]: SurfaceViewRenderer released cleanly (gen=$rebindGeneration)")
            },
            onEnableTrack = { track ->
                runCatching { track.setEnabled(true) }
            },
            onAddSink = { track, renderer ->
                runCatching {
                    track.addSink(renderer)
                    LayoverFileLogger.log(
                        "VoiceCallOverlay[$surfaceLabel]: attached VideoTrack(${track.id()}) sink to laid-out SurfaceViewRenderer (mirrored=$isMirrored, gen=$rebindGeneration)"
                    )
                }.onFailure { err ->
                    LayoverFileLogger.log("VoiceCallOverlay[$surfaceLabel]: failed to attach VideoTrack sink: ${err.message}")
                }
            },
            onRemoveSink = { track, renderer ->
                runCatching { track.removeSink(renderer) }
            }
        )
    }

    val hostHandleRef = remember { arrayOfNulls<SurfaceRendererHostHandle>(1) }

    // Synchronize the desired VideoTrack into the coordinator whenever it arrives or changes.
    DisposableEffect(videoTrack) {
        coordinator.setVideoTrack(videoTrack)
        onDispose { }
    }

    // Release listeners, detach any active sink, and release SurfaceViewRenderer once on dispose.
    DisposableEffect(Unit) {
        onDispose {
            hostHandleRef[0]?.let { handle ->
                runCatching { handle.view.holder?.removeCallback(handle.holderCallback) }
                runCatching { handle.view.removeOnLayoutChangeListener(handle.layoutListener) }
                runCatching { handle.view.removeOnAttachStateChangeListener(handle.attachListener) }
            }
            hostHandleRef[0] = null
            coordinator.release()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            val cornerRadiusPx = if (cornerRadiusDp > 0f) {
                cornerRadiusDp * context.resources.displayMetrics.density
            } else {
                0f
            }
            val renderer = SurfaceViewRenderer(context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setZOrderMediaOverlay(zOrderMediaOverlay)
                setZOrderOnTop(false)
                if (cornerRadiusPx > 0f) {
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                        }
                    }
                    clipToOutline = true
                }
                // Let EGL scale directly to the full SurfaceView viewport without dynamic
                // SurfaceHolder.setFixedSize reallocations that can blank video on Android 13.
                setEnableHardwareScaler(false)
                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                setMirror(isMirrored)
            }

            fun evaluateViewReadiness() {
                val ready = renderer.isAttachedToWindow &&
                    renderer.visibility == View.VISIBLE &&
                    renderer.width > 0 &&
                    renderer.height > 0 &&
                    (renderer.holder?.surface?.isValid == true)
                coordinator.setViewReady(ready)
            }

            val holderCallback = object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    LayoverFileLogger.log("VoiceCallOverlay: SurfaceHolder.surfaceCreated (gen=$rebindGeneration)")
                    evaluateViewReadiness()
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    evaluateViewReadiness()
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    LayoverFileLogger.log("VoiceCallOverlay: SurfaceHolder.surfaceDestroyed (gen=$rebindGeneration)")
                    coordinator.setViewReady(false)
                }
            }

            val layoutListener = View.OnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
                if (right - left > 0 && bottom - top > 0) {
                    evaluateViewReadiness()
                }
            }

            val attachListener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    evaluateViewReadiness()
                }

                override fun onViewDetachedFromWindow(v: View) {
                    coordinator.setViewReady(false)
                }
            }

            renderer.holder?.addCallback(holderCallback)
            renderer.addOnLayoutChangeListener(layoutListener)
            renderer.addOnAttachStateChangeListener(attachListener)
            hostHandleRef[0] = SurfaceRendererHostHandle(
                view = renderer,
                holderCallback = holderCallback,
                layoutListener = layoutListener,
                attachListener = attachListener
            )

            // Initialize strictly before any sink attachment is permitted by the coordinator.
            coordinator.bindRenderer(renderer, eglBaseContextProvider())
            coordinator.setVideoTrack(videoTrack)
            renderer.post { evaluateViewReadiness() }
            renderer
        },
        update = { view ->
            view.setMirror(isMirrored)
            val ready = view.isAttachedToWindow &&
                view.visibility == View.VISIBLE &&
                view.width > 0 &&
                view.height > 0 &&
                (view.holder?.surface?.isValid == true)
            coordinator.setViewReady(ready)
        }
    )
}

@Composable
private fun CallRoundActionButton(
    icon: ImageVector,
    label: String,
    containerColor: Color,
    contentColor: Color,
    buttonSizeDp: Int = 64,
    onClick: () -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            modifier = Modifier.size(buttonSizeDp.dp),
            shape = CircleShape,
            color = containerColor,
            shadowElevation = 6.dp
        ) {
            IconButton(
                onClick = onClick,
                modifier = Modifier.fillMaxSize()
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = contentColor,
                    modifier = Modifier.size(28.dp)
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = label,
            color = Color(0xFFD6E4F0),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium
        )
    }
}
