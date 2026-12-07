package com.intj.layover.ui.screens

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
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intj.layover.calling.VoiceCallUiState
import com.intj.layover.navigation.LayoverBackground
import com.intj.layover.navigation.LocalCustomBackgroundBitmap
import com.intj.layover.ui.components.rememberCallPeerAvatarBitmap
import com.intj.layover.ui.theme.LayoverTheme

private val IncomingAnswerGreen = Color(0xFF22C55E)
private val IncomingDeclineRed = Color(0xFFEF4444)

/**
 * Dedicated full-screen incoming call page with explicit **Answer** and **Decline** actions
 * for both incoming audio-only and one-way front-camera video calls.
 *
 * Strictly hides any internal `online_key` and displays only the caller's human-readable name.
 */
@Composable
fun IncomingCallScreen(
    callState: VoiceCallUiState,
    onAnswerCall: () -> Unit,
    onDeclineCall: () -> Unit
) {
    // Keep the dedicated incoming call page active until the user taps Answer or Decline.
    BackHandler(enabled = true) {}

    val colors = LayoverTheme.colors
    val callerDisplayName = callState.remotePeerName?.takeIf { it.isNotBlank() } ?: "Layover Peer"
    val initials = remember(callerDisplayName) { initialsForName(callerDisplayName, fallback = "L") }
    val callerAvatarBitmap = rememberCallPeerAvatarBitmap(
        croppedAvatarPath = callState.remotePeerCroppedAvatarPath,
        avatarBytes = callState.remotePeerAvatarBytes
    )
    val isVideoCall = callState.callMediaType.isVideo
    val hasCustomBackground = LocalCustomBackgroundBitmap.current != null

    val incomingCallContent: @Composable () -> Unit = {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 28.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
            // Top verified E2EE & call type badges
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Surface(
                    color = Color(0x2422C55E),
                    shape = RoundedCornerShape(999.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = null,
                            tint = IncomingAnswerGreen,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (isVideoCall) {
                                "Verified E2EE • Incoming Video Call"
                            } else {
                                "Verified E2EE • Incoming Voice Call"
                            },
                            color = IncomingAnswerGreen,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                if (isVideoCall) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Surface(
                        color = Color(0x2200D4FF),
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
                                text = "Two-Way Video • Front camera & audio on Answer",
                                color = colors.cyanPrimary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            }

            // Center caller avatar & human-readable identity
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    modifier = Modifier
                        .size(144.dp)
                        .clip(CircleShape)
                        .background(Color(0x2400D4FF))
                        .border(2.dp, colors.cyanPrimary, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(128.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF14283D)),
                        contentAlignment = Alignment.Center
                    ) {
                        if (callerAvatarBitmap != null) {
                            Image(
                                bitmap = callerAvatarBitmap,
                                contentDescription = "$callerDisplayName profile picture",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clip(CircleShape)
                            )
                        } else {
                            Text(
                                text = initials,
                                color = colors.cyanPrimary,
                                fontSize = 40.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(26.dp))

                Text(
                    text = callerDisplayName,
                    color = Color.White,
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(10.dp))

                Text(
                    text = if (isVideoCall) {
                        "is requesting a video call..."
                    } else {
                        "is calling you..."
                    },
                    color = Color(0xFFB4C6D8),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center
                )
            }

            // Explicit Answer & Decline action buttons
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = onDeclineCall,
                    modifier = Modifier
                        .weight(1f)
                        .height(58.dp),
                    shape = RoundedCornerShape(999.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = IncomingDeclineRed,
                        contentColor = Color.White
                    )
                ) {
                    Icon(
                        imageVector = Icons.Default.CallEnd,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Decline",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Button(
                    onClick = onAnswerCall,
                    modifier = Modifier
                        .weight(1f)
                        .height(58.dp),
                    shape = RoundedCornerShape(999.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = IncomingAnswerGreen,
                        contentColor = Color.White
                    )
                ) {
                    Icon(
                        imageVector = if (isVideoCall) Icons.Default.Videocam else Icons.Default.Call,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Answer",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
        }
    }

    if (hasCustomBackground) {
        LayoverBackground(
            modifier = Modifier.fillMaxSize(),
            scrimAlpha = 0.42f,
            content = incomingCallContent
        )
    } else {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color(0xFF06111C),
                            Color(0xFF0D2238),
                            Color(0xFF06111C)
                        )
                    )
                )
        ) {
            incomingCallContent()
        }
    }
}
