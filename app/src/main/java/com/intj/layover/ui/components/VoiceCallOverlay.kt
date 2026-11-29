package com.intj.layover.ui.components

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.PhoneInTalk
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.intj.layover.calling.VoiceCallPhase
import com.intj.layover.calling.VoiceCallUiState
import com.intj.layover.ui.screens.initialsForName
import com.intj.layover.ui.theme.LayoverTheme
import kotlinx.coroutines.delay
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
 * Full-screen voice call UI displaying ONLY the human-readable peer display name and call controls.
 * Never renders any internal `online_key`.
 */
@Composable
fun VoiceCallOverlay(
    callState: VoiceCallUiState,
    onAcceptCall: () -> Unit,
    onRejectCall: () -> Unit,
    onHangUp: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit
) {
    if (callState.callPhase == VoiceCallPhase.IDLE) return

    val colors = LayoverTheme.colors
    var elapsedMillis by remember(callState.callConnectedAtMillis) { mutableLongStateOf(0L) }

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

    val statusText = when (callState.callPhase) {
        VoiceCallPhase.INCOMING_RINGING -> "Incoming E2EE voice call..."
        VoiceCallPhase.OUTGOING_RINGING -> "Ringing..."
        VoiceCallPhase.CONNECTING -> callState.statusBanner ?: "Connecting..."
        VoiceCallPhase.CONNECTED -> formatCallDuration(elapsedMillis)
        VoiceCallPhase.IDLE -> ""
    }

    Dialog(
        onDismissRequest = { /* Keep modal during active call */ },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = false,
            dismissOnClickOutside = false
        )
    ) {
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
                .statusBarsPadding()
                .padding(horizontal = 24.dp, vertical = 28.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                // Top encryption & verification badge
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
                        color = Color(0x2222C55E),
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

                    callState.safetyCode?.let { code ->
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Security code: $code",
                            color = Color(0xFFB4C6D8),
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    callState.iceRouteLabel?.let { iceLabel ->
                        Spacer(modifier = Modifier.height(8.dp))
                        Surface(
                            color = Color(0x2200D4FF),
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
                }

                // Center peer display name & call state
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        modifier = Modifier
                            .size(132.dp)
                            .clip(CircleShape)
                            .background(Color(0x2200D4FF))
                            .border(2.dp, colors.cyanPrimary, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(104.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF14283D)),
                            contentAlignment = Alignment.Center
                        ) {
                            if (callState.callPhase == VoiceCallPhase.CONNECTED) {
                                Icon(
                                    imageVector = Icons.Default.PhoneInTalk,
                                    contentDescription = null,
                                    tint = CallGreen,
                                    modifier = Modifier.size(44.dp)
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
                        text = statusText,
                        color = if (callState.callPhase == VoiceCallPhase.CONNECTED) CallGreen else Color(0xFFB4C6D8),
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = if (callState.callPhase == VoiceCallPhase.CONNECTED) {
                            FontFamily.Monospace
                        } else {
                            FontFamily.Default
                        }
                    )
                }

                // Bottom call controls
                if (callState.callPhase == VoiceCallPhase.INCOMING_RINGING) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 24.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CallRoundActionButton(
                            icon = Icons.Default.CallEnd,
                            label = "Decline",
                            containerColor = CallRed,
                            contentColor = Color.White,
                            onClick = onRejectCall
                        )
                        CallRoundActionButton(
                            icon = Icons.Default.Call,
                            label = "Accept",
                            containerColor = CallGreen,
                            contentColor = Color.White,
                            onClick = onAcceptCall
                        )
                    }
                } else {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 24.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CallRoundActionButton(
                                icon = if (callState.isMuted) Icons.Default.MicOff else Icons.Default.Mic,
                                label = if (callState.isMuted) "Unmute" else "Mute",
                                containerColor = if (callState.isMuted) colors.cyanPrimary else Color(0xFF1D334A),
                                contentColor = if (callState.isMuted) Color(0xFF07131F) else Color.White,
                                onClick = onToggleMute
                            )
                            CallRoundActionButton(
                                icon = Icons.AutoMirrored.Filled.VolumeUp,
                                label = if (callState.isSpeakerOn) "Speaker On" else "Speaker",
                                containerColor = if (callState.isSpeakerOn) colors.cyanPrimary else Color(0xFF1D334A),
                                contentColor = if (callState.isSpeakerOn) Color(0xFF07131F) else Color.White,
                                onClick = onToggleSpeaker
                            )
                        }

                        Spacer(modifier = Modifier.height(28.dp))

                        CallRoundActionButton(
                            icon = Icons.Default.CallEnd,
                            label = "Hang Up",
                            containerColor = CallRed,
                            contentColor = Color.White,
                            buttonSizeDp = 72,
                            onClick = onHangUp
                        )
                    }
                }
            }
        }
    }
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
