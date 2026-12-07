package com.intj.layover.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intj.layover.calling.OnlineIdVisibilityPolicy
import com.intj.layover.calling.OnlineIdentityRules
import com.intj.layover.model.NearbyPeer
import com.intj.layover.model.PeerDpDownloadState
import com.intj.layover.model.formatPeerNameWithBadge
import com.intj.layover.navigation.LayoverBackground
import com.intj.layover.ui.components.PeerFullResAvatarViewerDialog
import com.intj.layover.ui.components.decodeSampledImageBitmap
import com.intj.layover.ui.theme.LayoverTheme
import com.intj.layover.wifi.PeerDpCacheStore
import java.io.File

@Composable
fun PeerProfileScreen(
    peer: NearbyPeer?,
    peerIdFallback: String = "",
    age: Int? = null,
    fallbackAvatarBytes: ByteArray? = null,
    isBlocked: Boolean = false,
    isBlockedByPeer: Boolean = false,
    avatarDigest: String? = null,
    dpDownloadState: PeerDpDownloadState? = null,
    cachedFullResDpPath: String? = null,
    onRequestFullResDp: (avatarDigest: String) -> Unit = {},
    onEnsurePeerOnlineAvatar: (onlineKey: String) -> Unit = {},
    onNavigateBack: () -> Unit
) {
    val colors = LayoverTheme.colors

    val effectivePeerId = peer?.id?.takeIf { it.isNotBlank() } ?: peerIdFallback
    val peerOnlineKey = peer?.onlineKey?.trim()?.takeIf { it.isNotEmpty() }
    LaunchedEffect(peerOnlineKey) {
        if (peerOnlineKey != null) {
            onEnsurePeerOnlineAvatar(peerOnlineKey)
        }
    }
    val resolvedName = peer?.displayName?.takeIf { it.isNotBlank() }
        ?: if (effectivePeerId.isNotEmpty()) "Peer (${effectivePeerId.takeLast(4)})" else "Nearby Peer"

    val avatarBytes = peer?.avatar?.avatarBase64OrBytes?.takeIf { it.isNotEmpty() }
        ?: fallbackAvatarBytes?.takeIf { it.isNotEmpty() }

    val effectiveAvatarDigest = remember(avatarDigest, avatarBytes) {
        avatarDigest?.takeIf { it.isNotBlank() } ?: PeerDpCacheStore.computeAvatarDigest(avatarBytes)
    }

    val avatarBitmap = remember(avatarBytes) {
        avatarBytes?.let { bytes ->
            runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
        }
    }

    val resolvedFullResPath = remember(
        dpDownloadState?.localFilePath,
        peer?.avatar?.croppedFullResPath,
        cachedFullResDpPath
    ) {
        listOfNotNull(
            dpDownloadState?.localFilePath,
            peer?.avatar?.croppedFullResPath,
            cachedFullResDpPath
        ).firstOrNull { path -> path.isNotBlank() && File(path).exists() }
    }

    val fullResBitmap = remember(resolvedFullResPath) {
        resolvedFullResPath?.let { path -> decodeSampledImageBitmap(path) }
    }

    val displayAvatarBitmap = fullResBitmap ?: avatarBitmap

    val resolvedAge = (age ?: peer?.age)?.takeIf { it in 1..255 }
    val resolvedGender = peer?.gender
    val formattedName = formatPeerNameWithBadge(resolvedName, resolvedAge, resolvedGender)
    val ageDisplayText = resolvedAge?.toString() ?: "Not shared"
    var showFullScreenAvatar by remember(effectivePeerId) { mutableStateOf(false) }

    LayoverBackground {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onNavigateBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = colors.lightText
                    )
                }
                Text(
                    text = "Peer Profile",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.lightText
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
                shape = RoundedCornerShape(24.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(158.dp)
                            .shadow(
                                elevation = 16.dp,
                                shape = CircleShape,
                                ambientColor = colors.cyanPrimary,
                                spotColor = colors.cyanPrimary
                            )
                            .clip(CircleShape)
                            .background(colors.incomingBubble)
                            .border(3.dp, colors.cyanPrimary, CircleShape)
                            .clickable(enabled = displayAvatarBitmap != null) {
                                showFullScreenAvatar = true
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        if (displayAvatarBitmap != null) {
                            Image(
                                bitmap = displayAvatarBitmap,
                                contentDescription = "$resolvedName Profile Avatar",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clip(CircleShape)
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.Person,
                                contentDescription = "Default Peer Avatar",
                                tint = colors.cyanAccent,
                                modifier = Modifier.size(86.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    Text(
                        text = "Display Name",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.cyanAccent
                    )

                    Spacer(modifier = Modifier.height(4.dp))

                    Text(
                        text = formattedName,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.lightText,
                        textAlign = TextAlign.Center
                    )

                    Spacer(modifier = Modifier.height(24.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(colors.darkBackground)
                                .border(1.dp, colors.incomingBubble, RoundedCornerShape(14.dp))
                                .padding(horizontal = 14.dp, vertical = 12.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = "Gender",
                                    fontSize = 12.sp,
                                    color = colors.mutedText,
                                    fontWeight = FontWeight.Medium
                                )
                                Icon(
                                    imageVector = Icons.Default.Lock,
                                    contentDescription = "Read-only field",
                                    tint = colors.mutedText,
                                    modifier = Modifier.size(13.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = resolvedGender?.label ?: "Not shared",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (resolvedGender != null) colors.lightText else colors.mutedText
                            )
                        }

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(colors.darkBackground)
                                .border(1.dp, colors.incomingBubble, RoundedCornerShape(14.dp))
                                .padding(horizontal = 14.dp, vertical = 12.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = "Age",
                                    fontSize = 12.sp,
                                    color = colors.mutedText,
                                    fontWeight = FontWeight.Medium
                                )
                                Icon(
                                    imageVector = Icons.Default.Lock,
                                    contentDescription = "Read-only field",
                                    tint = colors.mutedText,
                                    modifier = Modifier.size(13.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = ageDisplayText,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (resolvedAge != null) colors.lightText else colors.mutedText
                            )
                        }
                    }

                    if (OnlineIdVisibilityPolicy.shouldShowPeerOnlineId(OnlineIdVisibilityPolicy.ScreenSurface.PEER_PROFILE)) {
                        val localContext = LocalContext.current
                        val peerOnlineIdText = OnlineIdVisibilityPolicy.formatPeerOnlineId(peer?.onlineKey)
                        val hasValidOnlineId = peer?.onlineKey?.let { OnlineIdentityRules.isValidOnlineKey(it.trim().lowercase()) } == true

                        Spacer(modifier = Modifier.height(14.dp))

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(colors.darkBackground)
                                .border(1.dp, colors.incomingBubble, RoundedCornerShape(14.dp))
                                .padding(horizontal = 14.dp, vertical = 12.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = "Online ID",
                                    fontSize = 12.sp,
                                    color = colors.mutedText,
                                    fontWeight = FontWeight.Medium
                                )
                                if (hasValidOnlineId) {
                                    IconButton(
                                        onClick = {
                                            val cm = localContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            cm?.setPrimaryClip(ClipData.newPlainText("Online ID", peerOnlineIdText))
                                            Toast.makeText(localContext, "Online ID copied", Toast.LENGTH_SHORT).show()
                                        },
                                        modifier = Modifier.size(24.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.ContentCopy,
                                            contentDescription = "Copy peer online ID",
                                            tint = colors.cyanPrimary,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                } else {
                                    Icon(
                                        imageVector = Icons.Default.Lock,
                                        contentDescription = "Read-only field",
                                        tint = colors.mutedText,
                                        modifier = Modifier.size(13.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = peerOnlineIdText,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFamily = if (hasValidOnlineId) FontFamily.Monospace else FontFamily.Default,
                                color = if (hasValidOnlineId) colors.cyanPrimary else colors.mutedText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }

    if (showFullScreenAvatar && displayAvatarBitmap != null) {
        PeerFullResAvatarViewerDialog(
            peerId = effectivePeerId,
            title = formattedName,
            thumbnailBitmap = avatarBitmap,
            fullResBitmap = fullResBitmap,
            avatarDigest = effectiveAvatarDigest,
            dpDownloadState = dpDownloadState,
            isBlocked = isBlocked,
            isBlockedByPeer = isBlockedByPeer,
            onRequestFullResDp = onRequestFullResDp,
            onDismiss = { showFullScreenAvatar = false }
        )
    }
}
