package com.intj.layover.ui.screens

import android.Manifest
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.Toast
import androidx.core.graphics.drawable.toDrawable
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.MissedVideoCall
import androidx.compose.material.icons.automirrored.filled.PhoneMissed
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.intj.layover.R
import com.intj.layover.ble.BlePermissionHelper
import com.intj.layover.calling.MissedCallPolicy
import com.intj.layover.model.ChatMessage
import com.intj.layover.model.ChatMessageType
import com.intj.layover.model.MessageDeliveryStatus
import com.intj.layover.model.NearbyPeer
import com.intj.layover.model.PeerPresence
import com.intj.layover.model.PhotoAttachment
import com.intj.layover.model.PhotoTransferState
import com.intj.layover.navigation.LayoverBackground
import com.intj.layover.ui.components.ZoomablePhotoViewerDialog
import com.intj.layover.ui.components.decodeSampledImageBitmap
import com.intj.layover.ui.theme.LayoverTheme
import com.intj.layover.wifi.PhotoPreviewGenerator
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

private const val TAG = "LayoverChatTrace"
private const val ONE_DAY_MILLIS = 24L * 60L * 60L * 1000L

internal val SENT_BUBBLE_BG = Color(0xFFD9FDD3)
internal val RECEIVED_BUBBLE_BG = Color(0xFFFFFFFF)
internal val BUBBLE_BORDER_SUBTLE = Color(0x1F000000)
internal val BUBBLE_TEXT_PRIMARY = Color(0xFF111B21)
internal val BUBBLE_TIMESTAMP_GRAY = Color(0xFF667781)
internal val BUBBLE_REPLY_BG = Color(0x14000000)
internal val TICK_GRAY = Color(0xFF667781)
internal val SEEN_TICK_BLUE = Color(0xFF53BDEB)

internal fun outgoingDeliveryTickTint(status: MessageDeliveryStatus): Color = when (status) {
    MessageDeliveryStatus.SENDING -> TICK_GRAY
    MessageDeliveryStatus.SENT -> TICK_GRAY
    MessageDeliveryStatus.DELIVERED -> TICK_GRAY
    MessageDeliveryStatus.SEEN -> SEEN_TICK_BLUE
}

/**
 * Formats a peer's last-seen timestamp in 24-hour local time:
 * - Same calendar day: `"last seen today at HH:mm"`
 * - Yesterday: `"last seen yesterday at HH:mm"`
 * - Older: `"last seen dd MMM at HH:mm"`
 * - Missing or non-positive (`null` or `<= 0L`): `"offline"`
 */
fun formatLastSeen(
    lastSeenMillis: Long?,
    nowMillis: Long = System.currentTimeMillis(),
    zoneId: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault()
): String {
    if (lastSeenMillis == null || lastSeenMillis <= 0L) return "offline"
    val safeNowMillis = if (nowMillis > 0L) nowMillis else System.currentTimeMillis()
    val seenDateTime = Instant.ofEpochMilli(lastSeenMillis).atZone(zoneId)
    val nowDateTime = Instant.ofEpochMilli(safeNowMillis).atZone(zoneId)
    val seenDate = seenDateTime.toLocalDate()
    val nowDate = nowDateTime.toLocalDate()
    val timeStr = DateTimeFormatter.ofPattern("HH:mm", locale).format(seenDateTime)
    return when (seenDate) {
        nowDate -> "last seen today at $timeStr"
        nowDate.minusDays(1) -> "last seen yesterday at $timeStr"
        else -> {
            val dateStr = DateTimeFormatter.ofPattern("dd MMM", locale).format(seenDateTime)
            "last seen $dateStr at $timeStr"
        }
    }
}

/**
 * Formats a chat bubble arrival/delivery timestamp in the device's local timezone and default locale:
 * - Same local calendar day and within 24 hours: `h:mm a` (e.g., `1:35 PM`)
 * - Previous calendar day or older than 24 hours: `d MMM, h:mm a` (e.g., `27 Nov, 1:35 PM`)
 * - Invalid/unset (`<= 0L`) timestamps fall back to [nowMillis] instead of `"Just now"`.
 */
fun formatMessageBubbleTimestamp(
    timestampMillis: Long,
    nowMillis: Long = System.currentTimeMillis(),
    zoneId: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault()
): String {
    val safeNowMillis = if (nowMillis > 0L) nowMillis else System.currentTimeMillis()
    val effectiveMillis = if (timestampMillis > 0L) timestampMillis else safeNowMillis
    val msgDateTime = Instant.ofEpochMilli(effectiveMillis).atZone(zoneId)
    val nowDateTime = Instant.ofEpochMilli(safeNowMillis).atZone(zoneId)
    val isSameLocalDay = msgDateTime.toLocalDate() == nowDateTime.toLocalDate()
    val isTodayAndWithin24Hours = isSameLocalDay && abs(safeNowMillis - effectiveMillis) < ONE_DAY_MILLIS
    val pattern = if (isTodayAndWithin24Hours) "h:mm a" else "d MMM, h:mm a"
    return DateTimeFormatter.ofPattern(pattern, locale).format(msgDateTime)
}

private fun chatTrace(step: String, detail: String = "") {
    if (detail.isEmpty()) {
        Log.d(TAG, "[$step]")
    } else {
        Log.d(TAG, "[$step] $detail")
    }
}

private class FullScreenPhotoTarget(
    val messageId: String,
    val imageKey: String,
    val localFilePath: String?,
    val fallbackBytes: ByteArray?
)

@Composable
fun ChatScreen(
    peer: NearbyPeer?,
    messages: List<ChatMessage>,
    presence: PeerPresence? = null,
    isBlocked: Boolean = false,
    isBlockedByPeer: Boolean = false,
    isMuted: Boolean = false,
    photoErrorMessage: String? = null,
    onDismissPhotoError: () -> Unit = {},
    onSendMessage: (text: String, replyToText: String?) -> Unit,
    fallbackAvatarBytes: ByteArray? = null,
    onToggleBlockPeer: (String) -> Unit,
    onToggleMutePeer: (String) -> Unit,
    onOpenPeerProfile: (String) -> Unit = {},
    onSendPhotoUri: (Uri) -> Unit = {},
    onDownloadPhoto: (transferId: String) -> Unit = {},
    onCancelPhotoTransfer: (transferId: String) -> Unit = {},
    onDeleteMessageForMe: (ChatMessage) -> Unit = {},
    onDeleteMessageForEveryone: (ChatMessage) -> Unit = {},
    voiceCallStatusBanner: String? = null,
    isVoiceCallOfflineBanner: Boolean = false,
    onDismissVoiceCallBanner: () -> Unit = {},
    onStartVoiceCall: () -> Unit = {},
    onStartVideoCall: () -> Unit = {},
    onNavigateBack: () -> Unit
) {
    chatTrace("ChatScreen:ENTRY", "peerId=${peer?.id ?: "null"}, messagesCount=${messages.size}, isBlocked=$isBlocked, isBlockedByPeer=$isBlockedByPeer, isMuted=$isMuted")
    val colors = LayoverTheme.colors
    val context = LocalContext.current
    chatTrace("ChatScreen:THEME", "isDark=${colors.isDark}")
    var inputText by remember { mutableStateOf("") }
    var replyingToMessage by remember { mutableStateOf<ChatMessage?>(null) }
    var selectedMessageForDelete by remember { mutableStateOf<ChatMessage?>(null) }
    var showChatMenu by remember { mutableStateOf(false) }
    var showAttachmentSheet by remember { mutableStateOf(false) }
    var pendingDownloadTransferId by remember { mutableStateOf<String?>(null) }
    var pendingOpenPhotoPicker by remember { mutableStateOf(false) }
    var pendingVoiceCallAfterAudioPerm by remember { mutableStateOf(false) }
    var pendingVideoCallAfterPerms by remember { mutableStateOf(false) }
    var fullScreenPhoto by remember { mutableStateOf<FullScreenPhotoTarget?>(null) }
    val density = LocalDensity.current
    val isInspectionMode = LocalInspectionMode.current
    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val inputInteractionSource = remember { MutableInteractionSource() }
    val voiceCallAudioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        val shouldStartCall = pendingVoiceCallAfterAudioPerm
        pendingVoiceCallAfterAudioPerm = false
        if (granted && shouldStartCall) {
            onStartVoiceCall()
        } else if (!granted && shouldStartCall) {
            Toast.makeText(
                context,
                "Microphone permission is required for voice calls.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }
    val videoCallPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { permsMap ->
        val shouldStartVideoCall = pendingVideoCallAfterPerms
        pendingVideoCallAfterPerms = false
        val allGranted = BlePermissionHelper.hasVideoCallPermissions(context) ||
            (permsMap[Manifest.permission.RECORD_AUDIO] == true &&
                permsMap[Manifest.permission.CAMERA] == true)
        if (allGranted && shouldStartVideoCall) {
            onStartVideoCall()
        } else if (!allGranted && shouldStartVideoCall) {
            Toast.makeText(
                context,
                "Camera and microphone permissions are required for video calls.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }
    val handleDirectVoiceCallClick: () -> Unit = {
        if (!isBlocked && !isBlockedByPeer) {
            if (isInspectionMode || BlePermissionHelper.hasRecordAudioPermission(context)) {
                onStartVoiceCall()
            } else {
                pendingVoiceCallAfterAudioPerm = true
                voiceCallAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }
    val handleDirectVideoCallClick: () -> Unit = {
        if (!isBlocked && !isBlockedByPeer) {
            if (isInspectionMode || BlePermissionHelper.hasVideoCallPermissions(context)) {
                onStartVideoCall()
            } else {
                pendingVideoCallAfterPerms = true
                videoCallPermissionLauncher.launch(BlePermissionHelper.getVideoCallPermissions())
            }
        }
    }
    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        showAttachmentSheet = false
        if (uri != null) {
            onSendPhotoUri(uri)
        }
    }
    val wifiPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val shouldOpenPicker = pendingOpenPhotoPicker
        pendingOpenPhotoPicker = false
        if (shouldOpenPicker) {
            photoPickerLauncher.launch(arrayOf("image/*"))
        }
        val pendingId = pendingDownloadTransferId
        pendingDownloadTransferId = null
        if (pendingId != null) {
            onDownloadPhoto(pendingId)
        }
    }

    val handleAddPhotosClick: () -> Unit = {
        if (isInspectionMode || BlePermissionHelper.hasWifiHotspotPermissions(context)) {
            photoPickerLauncher.launch(arrayOf("image/*"))
        } else {
            pendingOpenPhotoPicker = true
            wifiPermissionLauncher.launch(BlePermissionHelper.getWifiHotspotPermissions())
        }
    }

    val handleDownloadPhotoClick: (String) -> Unit = { transferId ->
        if (isInspectionMode || BlePermissionHelper.hasWifiHotspotPermissions(context)) {
            onDownloadPhoto(transferId)
        } else {
            pendingDownloadTransferId = transferId
            wifiPermissionLauncher.launch(BlePermissionHelper.getWifiHotspotPermissions())
        }
    }

    BackHandler(enabled = showAttachmentSheet) {
        showAttachmentSheet = false
    }

    LaunchedEffect(inputInteractionSource) {
        inputInteractionSource.interactions.collect { interaction ->
            if (interaction is PressInteraction.Release) {
                showAttachmentSheet = false
            }
        }
    }
    chatTrace("ChatScreen:STATE_INIT", "inputLen=${inputText.length}, replyingTo=${replyingToMessage?.id}, showChatMenu=$showChatMenu")

    val listState = rememberLazyListState()
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    chatTrace("ChatScreen:REMEMBER_REFS", "focusRequesterCreated=true, keyboardControllerNull=${keyboardController == null}, firstVisibleIdx=${listState.firstVisibleItemIndex}")

    val isChatLocked = isBlocked || isBlockedByPeer
    chatTrace("ChatScreen:LOCK_EVAL", "isChatLocked=$isChatLocked")

    val peerId = peer?.id ?: ""
    val resolvedName = peer?.displayName?.takeIf { it.isNotBlank() }
        ?: if (peerId.isNotEmpty()) "Peer (${peerId.takeLast(4)})" else "Nearby Peer"
    val resolvedInitials = remember(peer?.displayName, peer?.avatar?.initials, resolvedName) {
        if (peer?.displayName?.isNotBlank() == true) {
            initialsForName(peer.displayName)
        } else {
            peer?.avatar?.initials?.takeIf { it.isNotBlank() }
                ?: initialsForName(resolvedName)
        }
    }
    chatTrace("ChatScreen:PEER_RESOLVED", "peerId=$peerId, resolvedName=$resolvedName, initials=$resolvedInitials")

    val peerAvatarBytes = peer?.avatar?.avatarBase64OrBytes?.takeIf { it.isNotEmpty() }
        ?: fallbackAvatarBytes?.takeIf { it.isNotEmpty() }
    val peerAvatarBitmap = remember(peerAvatarBytes) {
        peerAvatarBytes?.let { bytes ->
            runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
        }
    }
    chatTrace("ChatScreen:AVATAR_DECODE", "avatarBytesLen=${peerAvatarBytes?.size ?: 0}, bitmapDecoded=${peerAvatarBitmap != null}")

    LaunchedEffect(isChatLocked) {
        chatTrace("LaunchedEffect(isChatLocked):START", "isChatLocked=$isChatLocked")
        if (isChatLocked) {
            chatTrace("LaunchedEffect(isChatLocked):LOCKED_HIDE_KEYBOARD", "hiding keyboard")
            val hideResult = runCatching { keyboardController?.hide() }
            chatTrace("LaunchedEffect(isChatLocked):KEYBOARD_HIDE_DONE", "success=${hideResult.isSuccess}")
        }
        chatTrace("LaunchedEffect(isChatLocked):END", "isChatLocked=$isChatLocked")
    }

    val latestMessageId = messages.lastOrNull()?.id
    LaunchedEffect(messages) {
        val currentIds = messages.mapTo(HashSet()) { it.id }
        if (replyingToMessage != null && replyingToMessage!!.id !in currentIds) {
            replyingToMessage = null
        }
        if (selectedMessageForDelete != null && selectedMessageForDelete!!.id !in currentIds) {
            selectedMessageForDelete = null
        }
        if (fullScreenPhoto != null && fullScreenPhoto!!.messageId !in currentIds) {
            fullScreenPhoto = null
        }
    }
    LaunchedEffect(messages.size, latestMessageId) {
        chatTrace("LaunchedEffect(messages):START", "messagesSize=${messages.size}, latestMessageId=$latestMessageId")
        if (messages.isNotEmpty()) {
            val targetIdx = (messages.size - 1).coerceAtLeast(0)
            chatTrace("LaunchedEffect(messages):SCROLL_TO_BOTTOM", "snapping listState to index=$targetIdx")
            listState.scrollToItem(index = targetIdx)
            chatTrace("LaunchedEffect(messages):SCROLL_DONE", "firstVisibleItemIndex=${listState.firstVisibleItemIndex}")
        }
    }

    val greyDisabledFill = Color(0xFF232933)
    val greyDisabledBorder = Color(0xFF3A4250)
    val greyDisabledText = Color(0xFF8A94A6)

    val statusText = when {
        isBlockedByPeer -> "You've been blocked"
        isBlocked -> "Blocked"
        presence?.isOnline == true -> "online"
        else -> formatLastSeen(presence?.lastSeenMillis)
    }

    val inputPlaceholderText = when {
        isBlockedByPeer -> "You've been blocked"
        isBlocked -> "Peer is blocked"
        else -> "Type encrypted message..."
    }
    chatTrace("ChatScreen:LABELS", "statusText=$statusText, placeholder=$inputPlaceholderText")

    chatTrace("ChatScreen:RENDER_ROOT_BOX", "entering root LayoverBackground")
    LayoverBackground(
        modifier = Modifier.fillMaxSize()
    ) {
        chatTrace("ChatScreen:RENDER_ROOT_COLUMN", "pinning header to top and applying nav+ime insets to bottom bar")
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            Box(modifier = Modifier.statusBarsPadding().padding(top = 4.dp)) {
            // Header Card with display picture and display name (clickable to view read-only peer profile)
            val headerCardShape = RoundedCornerShape(16.dp)
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(headerCardShape)
                    .clickable {
                        chatTrace("TopBar:PEER_PROFILE_CLICK", "peerId=$peerId")
                        onOpenPeerProfile(peerId)
                    }
                    .border(1.dp, colors.cyanPrimary, headerCardShape),
                color = colors.cardSurface,
                shape = headerCardShape
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                IconButton(onClick = {
                    chatTrace("TopBar:BACK_CLICK", "peerId=$peerId")
                    onNavigateBack()
                }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = colors.lightText
                    )
                }

                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(if (isChatLocked) greyDisabledFill else colors.incomingBubble)
                        .border(
                            1.5.dp,
                            if (isChatLocked) greyDisabledBorder else colors.cyanPrimary,
                            CircleShape
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (peerAvatarBitmap != null) {
                        Image(
                            bitmap = peerAvatarBitmap.asImageBitmap(),
                            contentDescription = "$resolvedName profile picture",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(CircleShape)
                                .alpha(if (isChatLocked) 0.5f else 1f)
                        )
                    } else {
                        Text(
                            text = resolvedInitials,
                            fontWeight = FontWeight.Bold,
                            color = if (isChatLocked) greyDisabledText else colors.cyanPrimary,
                            fontSize = 15.sp
                        )
                    }
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = resolvedName,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (isChatLocked) greyDisabledText else colors.lightText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (isChatLocked) {
                            Icon(
                                imageVector = Icons.Default.Lock,
                                contentDescription = null,
                                tint = greyDisabledText,
                                modifier = Modifier.size(11.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                        }
                        Text(
                            text = statusText,
                            modifier = Modifier.basicMarquee(iterations = Int.MAX_VALUE),
                            color = when {
                                isChatLocked -> greyDisabledText
                                presence?.isOnline == true -> colors.cyanAccent
                                else -> colors.mutedText
                            },
                            fontSize = 11.sp,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                // Direct one-way video & voice call actions on ChatScreen top peer-name card only (never inside overflow menu)
                IconButton(
                    onClick = {
                        chatTrace("TopBar:VIDEO_CALL_CLICK", "peerId=$peerId, locked=$isChatLocked")
                        handleDirectVideoCallClick()
                    },
                    enabled = !isChatLocked
                ) {
                    Icon(
                        imageVector = Icons.Default.Videocam,
                        contentDescription = "Video Call",
                        tint = if (isChatLocked) greyDisabledText else colors.cyanPrimary
                    )
                }

                IconButton(
                    onClick = {
                        chatTrace("TopBar:VOICE_CALL_CLICK", "peerId=$peerId, locked=$isChatLocked")
                        handleDirectVoiceCallClick()
                    },
                    enabled = !isChatLocked
                ) {
                    Icon(
                        imageVector = Icons.Default.Call,
                        contentDescription = "Voice Call",
                        tint = if (isChatLocked) greyDisabledText else colors.cyanPrimary
                    )
                }

                Box {
                    IconButton(onClick = {
                        chatTrace("TopBar:MENU_CLICK", "opening dropdown")
                        showChatMenu = true
                    }) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = "Options",
                            tint = colors.mutedText
                        )
                    }

                    DropdownMenu(
                        expanded = showChatMenu,
                        onDismissRequest = { showChatMenu = false },
                        modifier = Modifier.background(colors.cardSurface)
                    ) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = if (isMuted) "Unmute Peer" else "Mute Peer",
                                    color = colors.lightText
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = if (isMuted) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff,
                                    contentDescription = null,
                                    tint = colors.cyanPrimary
                                )
                            },
                            onClick = {
                                chatTrace("TopBar:MUTE_TOGGLE", "peerId=$peerId, currentMuted=$isMuted")
                                showChatMenu = false
                                onToggleMutePeer(peerId)
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(if (isBlocked) "Unblock Peer" else "Block Peer", color = Color(0xFFFF5252)) },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.Block,
                                    contentDescription = null,
                                    tint = Color(0xFFFF5252)
                                )
                            },
                            onClick = {
                                chatTrace("TopBar:BLOCK_TOGGLE", "peerId=$peerId, currentBlocked=$isBlocked")
                                showChatMenu = false
                                onToggleBlockPeer(peerId)
                            }
                        )
                    }
                }
                }
            }
            }

            if (!voiceCallStatusBanner.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (isVoiceCallOfflineBanner) Color(0x28EF4444) else Color(0x2200D4FF))
                        .border(
                            1.dp,
                            if (isVoiceCallOfflineBanner) Color(0x88EF4444) else Color(0x6600D4FF),
                            RoundedCornerShape(12.dp)
                        )
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = voiceCallStatusBanner,
                        color = if (isVoiceCallOfflineBanner) Color(0xFFFF9B9B) else colors.lightText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = onDismissVoiceCallBanner,
                        modifier = Modifier.size(24.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Dismiss call status",
                            tint = colors.mutedText,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Messages List (greyed out when chat is locked)
            chatTrace("ChatScreen:LAZY_COLUMN", "count=${messages.size}, reverseLayout=false, locked=$isChatLocked")
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .alpha(if (isChatLocked) 0.45f else 1f),
                verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.Bottom),
                contentPadding = PaddingValues(vertical = 8.dp),
                reverseLayout = false
            ) {
                items(messages, key = { it.id }) { msg ->
                    chatTrace("ChatScreen:LAZY_ITEM", "msgId=${msg.id}, isOutgoing=${msg.isOutgoing}")
                    ChatMessageBubble(
                        message = msg,
                        onReply = {
                            chatTrace("ChatScreen:MSG_REPLY_CLICK", "msgId=${msg.id}, locked=$isChatLocked")
                            if (!isChatLocked && !msg.isMissedCall && msg.text.isNotBlank()) {
                                replyingToMessage = msg
                            }
                        },
                        onLongPress = {
                            chatTrace("ChatScreen:MSG_LONG_PRESS", "msgId=${msg.id}, isOutgoing=${msg.isOutgoing}")
                            selectedMessageForDelete = msg
                        },
                        onDownloadPhoto = handleDownloadPhotoClick,
                        onCancelPhotoTransfer = onCancelPhotoTransfer,
                        onOpenFullPhoto = { filePath, fallbackBytes ->
                            val transferKey = msg.photoAttachment?.transferId ?: msg.id
                            fullScreenPhoto = FullScreenPhotoTarget(
                                messageId = msg.id,
                                imageKey = "${msg.id}_${transferKey}_${filePath.orEmpty()}",
                                localFilePath = filePath,
                                fallbackBytes = fallbackBytes
                            )
                        }
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
            ) {
            if (isBlockedByPeer) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp)
                        .border(1.dp, Color(0xFFFF5252).copy(alpha = 0.55f), RoundedCornerShape(14.dp)),
                    color = Color(0xFF2B1C22),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Block,
                            contentDescription = "Blocked notice",
                            tint = Color(0xFFFF6E6E),
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "You've been blocked",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            // Inline photo validation error banner (e.g., "Photo exceeds 3 MB limit")
            if (!photoErrorMessage.isNullOrBlank()) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    color = Color(0xFF3B1D24),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, Color(0xFFFF5252).copy(alpha = 0.65f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.ErrorOutline,
                            contentDescription = null,
                            tint = Color(0xFFFF6E6E),
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = photoErrorMessage,
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = onDismissPhotoError,
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Dismiss photo error",
                                tint = Color.White.copy(alpha = 0.8f),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            // Reply Preview Banner
            if (replyingToMessage != null && !isChatLocked) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    color = colors.cardSurface,
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Replying to:",
                                color = colors.cyanPrimary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = replyingToMessage!!.text,
                                color = colors.lightText,
                                fontSize = 13.sp,
                                maxLines = 1
                            )
                        }
                        IconButton(onClick = { replyingToMessage = null }) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Cancel Reply",
                                tint = colors.mutedText
                            )
                        }
                    }
                }
            }

            // Input Bar (perceptually matched lighter slate grey in white theme so it matches the black theme's visual appearance)
            val canSend = !isChatLocked && inputText.isNotBlank()
            chatTrace("ChatScreen:INPUT_BAR_EVAL", "canSend=$canSend, isChatLocked=$isChatLocked, inputLen=${inputText.length}")
            val idleInputSurface = if (colors.isDark) Color(0xFF4A5260) else Color(0xFF6B7585)
            val idleInputBorder = if (colors.isDark) Color(0xFF6B768A) else Color(0xFF8A96A8)
            val idleSendSurface = if (colors.isDark) Color(0xFF28303D) else Color(0xFF465060)
            LayoverTheme(darkTheme = true) {
                val inputBarColors = LayoverTheme.colors
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = if (isChatLocked) "" else inputText,
                        onValueChange = { newVal ->
                            chatTrace("InputField:VALUE_CHANGE", "locked=$isChatLocked, newLen=${newVal.length}")
                            if (!isChatLocked) {
                                showAttachmentSheet = false
                                inputText = newVal
                            }
                        },
                        placeholder = {
                            Text(
                                text = inputPlaceholderText,
                                color = if (isChatLocked) greyDisabledText else Color.White.copy(alpha = 0.72f),
                                fontSize = 15.sp
                            )
                        },
                        trailingIcon = {
                            IconButton(
                                onClick = {
                                    if (!isChatLocked) {
                                        showAttachmentSheet = !showAttachmentSheet
                                    }
                                },
                                enabled = !isChatLocked,
                                modifier = Modifier.padding(end = 4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.AttachFile,
                                    contentDescription = "Attach photo",
                                    tint = if (isChatLocked) greyDisabledText else inputBarColors.cyanPrimary
                                )
                            }
                        },
                        interactionSource = inputInteractionSource,
                        enabled = !isChatLocked,
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(focusRequester),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = idleInputSurface,
                            unfocusedContainerColor = idleInputSurface,
                            disabledContainerColor = greyDisabledFill,
                            focusedBorderColor = inputBarColors.cyanPrimary,
                            unfocusedBorderColor = idleInputBorder,
                            disabledBorderColor = greyDisabledBorder,
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            cursorColor = Color.White,
                            disabledTextColor = greyDisabledText,
                            disabledPlaceholderColor = greyDisabledText
                        ),
                        shape = RoundedCornerShape(24.dp),
                        maxLines = 4
                    )

                    Spacer(modifier = Modifier.width(10.dp))

                    Surface(
                        modifier = Modifier
                            .size(50.dp)
                            .clip(CircleShape)
                            .clickable(enabled = canSend) {
                                chatTrace("SendButton:CLICK", "canSend=$canSend, trimmedLen=${inputText.trim().length}, replyId=${replyingToMessage?.id}")
                                if (canSend) {
                                    val trimmed = inputText.trim()
                                    val replyText = replyingToMessage?.text
                                    chatTrace("SendButton:DISPATCH", "sending len=${trimmed.length}, hasReply=${replyText != null}")
                                    onSendMessage(trimmed, replyText)
                                    inputText = ""
                                    replyingToMessage = null
                                    showAttachmentSheet = false
                                    chatTrace("SendButton:RESET_STATE", "cleared inputText and replyingToMessage")
                                }
                            },
                        color = when {
                            isChatLocked -> greyDisabledFill
                            canSend -> inputBarColors.cyanPrimary
                            else -> idleSendSurface
                        }
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Send,
                                contentDescription = "Send",
                                tint = when {
                                    isChatLocked -> greyDisabledText
                                    canSend -> inputBarColors.darkBackground
                                    else -> inputBarColors.mutedText
                                },
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                }
            }

            // Inline bottom overflow panel when the software keyboard is not currently visible
            if (showAttachmentSheet && !isChatLocked && (imeBottomPx == 0 || isInspectionMode)) {
                ClippyPhotoOverflowCard(
                    onAddPhotosClick = handleAddPhotosClick,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp, bottom = 4.dp)
                        .height(220.dp)
                )
            }
            }
        }

        // Semi-transparent keyboard overlay when the software keyboard is visible
        if (showAttachmentSheet && !isChatLocked && imeBottomPx > 0 && !isInspectionMode) {
            KeyboardPhotoOverflowWindow(
                imeHeightPx = imeBottomPx,
                onDismissRequest = { showAttachmentSheet = false },
                onAddPhotosClick = handleAddPhotosClick
            )
        }

        // Full-screen interactive zoomable photo viewer for sent & saved/downloaded photos
        fullScreenPhoto?.let { target ->
            val fullBitmap = remember(target.imageKey) {
                target.localFilePath?.takeIf { it.isNotBlank() }?.let { path ->
                    decodeSampledImageBitmap(path)
                } ?: target.fallbackBytes?.takeIf { it.isNotEmpty() }?.let { bytes ->
                    runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
                }
            }
            if (fullBitmap != null) {
                ZoomablePhotoViewerDialog(
                    bitmap = fullBitmap,
                    contentDescription = "Full-screen photo",
                    imageKey = target.imageKey,
                    onDismiss = { fullScreenPhoto = null }
                )
            } else {
                fullScreenPhoto = null
            }
        }

        // WhatsApp-style message deletion dialog (Delete for me / Delete for everyone)
        selectedMessageForDelete?.let { targetMsg ->
            DeleteMessageOptionsDialog(
                message = targetMsg,
                peerDisplayName = resolvedName,
                canDeleteForEveryone = targetMsg.isOutgoing && !isChatLocked,
                onDismiss = { selectedMessageForDelete = null },
                onDeleteForMe = {
                    selectedMessageForDelete = null
                    onDeleteMessageForMe(targetMsg)
                },
                onDeleteForEveryone = {
                    selectedMessageForDelete = null
                    onDeleteMessageForEveryone(targetMsg)
                }
            )
        }
    }
}

@Composable
private fun DeleteMessageOptionsDialog(
    message: ChatMessage,
    peerDisplayName: String,
    canDeleteForEveryone: Boolean,
    onDismiss: () -> Unit,
    onDeleteForMe: () -> Unit,
    onDeleteForEveryone: () -> Unit
) {
    val colors = LayoverTheme.colors
    val previewLabel = when {
        message.text.isNotBlank() -> message.text.trim()
        message.photoAttachment != null -> "Photo message"
        else -> "Message"
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.cardSurface,
        shape = RoundedCornerShape(20.dp),
        title = {
            Text(
                text = "Delete message?",
                color = colors.lightText,
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = previewLabel,
                    color = colors.mutedText,
                    fontSize = 13.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                if (canDeleteForEveryone) {
                    Surface(
                        color = Color(0xFF3B1D24),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .border(1.dp, Color(0xFFFF5252).copy(alpha = 0.65f), RoundedCornerShape(12.dp))
                            .clickable { onDeleteForEveryone() }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.DeleteForever,
                                contentDescription = "Delete for everyone",
                                tint = Color(0xFFFF6E6E),
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                Text(
                                    text = "Delete for everyone",
                                    color = Color.White,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "Removes for you and $peerDisplayName",
                                    color = Color.White.copy(alpha = 0.72f),
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                }

                Surface(
                    color = colors.darkBackground,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .border(1.dp, colors.cyanPrimary.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                        .clickable { onDeleteForMe() }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.DeleteOutline,
                            contentDescription = "Delete for me",
                            tint = colors.cyanPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "Delete for me",
                                color = colors.lightText,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "Removes from this device only",
                                color = colors.mutedText,
                                fontSize = 11.sp
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = "Cancel",
                    color = colors.cyanPrimary,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    )
}

@Composable
private fun KeyboardPhotoOverflowWindow(
    imeHeightPx: Int,
    onDismissRequest: () -> Unit,
    onAddPhotosClick: () -> Unit
) {
    val density = LocalDensity.current
    val imeHeightDp = with(density) { imeHeightPx.toDp() }

    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect {
            dialogWindow?.apply {
                clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
                addFlags(
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                )
                setBackgroundDrawable(android.graphics.Color.TRANSPARENT.toDrawable())
                setGravity(Gravity.BOTTOM)
                setWindowAnimations(0)
                setLayout(WindowManager.LayoutParams.MATCH_PARENT, imeHeightPx)
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(imeHeightDp)
                .padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            ClippyPhotoOverflowCard(
                onAddPhotosClick = onAddPhotosClick,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

@Composable
private fun ClippyPhotoOverflowCard(
    onAddPhotosClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LayoverTheme.colors
    val cardShape = RoundedCornerShape(16.dp)
    val overlayAlpha = if (colors.isDark) 0.76f else 0.80f
    Box(
        modifier = modifier
            .clip(cardShape)
            .background(colors.cardSurface.copy(alpha = overlayAlpha))
            .border(1.dp, colors.cyanPrimary.copy(alpha = 0.65f), cardShape)
            .clickable { onAddPhotosClick() },
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.padding(16.dp)
        ) {
            Image(
                painter = painterResource(id = R.drawable.img_add_photos_sunrise),
                contentDescription = "Add Photos",
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(96.dp)
                    .clip(RoundedCornerShape(12.dp))
            )
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = "Click to add Photos",
                color = colors.lightText,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Preview(showBackground = true, widthDp = 380, heightDp = 760)
@Composable
private fun ChatScreenClippyPreview() {
    LayoverTheme(darkTheme = true) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(LayoverTheme.colors.darkBackground)
                .padding(12.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.Bottom
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = "",
                        onValueChange = {},
                        placeholder = { Text("Type encrypted message...", color = Color.White.copy(alpha = 0.72f)) },
                        trailingIcon = {
                            IconButton(onClick = {}, modifier = Modifier.padding(end = 4.dp)) {
                                Icon(
                                    imageVector = Icons.Default.AttachFile,
                                    contentDescription = "Attach photo",
                                    tint = LayoverTheme.colors.cyanPrimary
                                )
                            }
                        },
                        modifier = Modifier.weight(1f),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = Color(0xFF4A5260),
                            unfocusedContainerColor = Color(0xFF4A5260),
                            unfocusedBorderColor = Color(0xFF6B768A)
                        ),
                        shape = RoundedCornerShape(24.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Surface(
                        modifier = Modifier
                            .size(50.dp)
                            .clip(CircleShape),
                        color = Color(0xFF28303D)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Send,
                                contentDescription = "Send",
                                tint = LayoverTheme.colors.mutedText,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                }
                ClippyPhotoOverflowCard(
                    onAddPhotosClick = {},
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                        .height(220.dp)
                )
            }
        }
    }
}

@Preview(showBackground = true, widthDp = 380, heightDp = 760)
@Composable
private fun ChatScreenLightInputBarPreview() {
    LayoverTheme(darkTheme = false) {
        ChatScreen(
            peer = NearbyPeer(id = "peer_1", displayName = "Balaji", handle = "balaji"),
            messages = emptyList(),
            onSendMessage = { _, _ -> },
            onToggleBlockPeer = {},
            onToggleMutePeer = {},
            onNavigateBack = {}
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatMessageBubble(
    message: ChatMessage,
    onReply: () -> Unit,
    onLongPress: () -> Unit = {},
    onDownloadPhoto: (transferId: String) -> Unit = {},
    onCancelPhotoTransfer: (transferId: String) -> Unit = {},
    onOpenFullPhoto: (localFilePath: String?, fallbackBytes: ByteArray?) -> Unit = { _, _ -> }
) {
    chatTrace("ChatMessageBubble:ENTRY", "msgId=${message.id}, isOutgoing=${message.isOutgoing}, hasReply=${message.replyToText != null}, textLen=${message.text.length}")
    val colors = LayoverTheme.colors
    if (message.isMissedCall) {
        val isVideoMissed = message.messageType == ChatMessageType.MISSED_VIDEO_CALL
        val missedLabel = message.text.ifBlank {
            if (isVideoMissed) MissedCallPolicy.MISSED_VIDEO_CALL_LABEL else MissedCallPolicy.MISSED_VOICE_CALL_LABEL
        }
        val missedAccent = Color(0xFFF87171)
        val missedBubbleShape = RoundedCornerShape(
            topStart = 16.dp,
            topEnd = 16.dp,
            bottomStart = 4.dp,
            bottomEnd = 16.dp
        )
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.Start
        ) {
            Surface(
                color = if (colors.isDark) Color(0xFF2D1920) else Color(0xFFFFF1F2),
                shape = missedBubbleShape,
                modifier = Modifier
                    .widthIn(min = 140.dp, max = 280.dp)
                    .clip(missedBubbleShape)
                    .border(1.dp, missedAccent.copy(alpha = 0.65f), missedBubbleShape)
                    .combinedClickable(
                        onClick = {},
                        onLongClick = { onLongPress() }
                    )
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(missedAccent.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (isVideoMissed) {
                                    Icons.AutoMirrored.Filled.MissedVideoCall
                                } else {
                                    Icons.AutoMirrored.Filled.PhoneMissed
                                },
                                contentDescription = missedLabel,
                                tint = missedAccent,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = missedLabel,
                            color = missedAccent,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = formatMessageBubbleTimestamp(message.timestampMillis),
                        color = colors.mutedText,
                        fontSize = 10.sp,
                        modifier = Modifier.align(Alignment.End)
                    )
                }
            }
        }
        return
    }
    val isOutgoing = message.isOutgoing

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isOutgoing) Alignment.End else Alignment.Start
    ) {
        val bubbleShape = RoundedCornerShape(
            topStart = 16.dp,
            topEnd = 16.dp,
            bottomStart = if (isOutgoing) 16.dp else 4.dp,
            bottomEnd = if (isOutgoing) 4.dp else 16.dp
        )
        Surface(
            color = if (isOutgoing) SENT_BUBBLE_BG else RECEIVED_BUBBLE_BG,
            shape = bubbleShape,
            shadowElevation = 1.dp,
            border = BorderStroke(0.5.dp, BUBBLE_BORDER_SUBTLE),
            modifier = Modifier
                .widthIn(min = 72.dp, max = 280.dp)
        ) {
            Column(
                modifier = Modifier
                    .combinedClickable(
                        onClick = { onReply() },
                        onLongClick = { onLongPress() }
                    )
                    .padding(10.dp)
            ) {
                if (message.replyToText != null) {
                    Surface(
                        color = BUBBLE_REPLY_BG,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 6.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Reply,
                                contentDescription = null,
                                tint = BUBBLE_TIMESTAMP_GRAY,
                                modifier = Modifier.size(12.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = message.replyToText,
                                color = BUBBLE_TEXT_PRIMARY,
                                fontSize = 12.sp,
                                maxLines = 1
                            )
                        }
                    }
                }

                message.photoAttachment?.let { photo ->
                    PhotoBubbleContent(
                        photo = photo,
                        isOutgoing = isOutgoing,
                        onDownloadClick = { onDownloadPhoto(photo.transferId) },
                        onCancelClick = { onCancelPhotoTransfer(photo.transferId) },
                        onOpenFullPhoto = onOpenFullPhoto,
                        onLongPress = onLongPress
                    )
                    if (message.text.isNotBlank()) {
                        Spacer(modifier = Modifier.height(6.dp))
                    }
                }

                if (message.text.isNotBlank()) {
                    Text(
                        text = message.text,
                        color = BUBBLE_TEXT_PRIMARY,
                        fontSize = 15.sp
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))

                Row(
                    modifier = Modifier.align(Alignment.End),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val formattedTime = formatMessageBubbleTimestamp(message.timestampMillis)
                    Text(
                        text = formattedTime,
                        color = BUBBLE_TIMESTAMP_GRAY,
                        fontSize = 10.sp
                    )
                    if (isOutgoing) {
                        Spacer(modifier = Modifier.width(4.dp))
                        val tickTint = outgoingDeliveryTickTint(message.deliveryStatus)
                        when (message.deliveryStatus) {
                            MessageDeliveryStatus.SENDING -> {
                                Icon(
                                    imageVector = Icons.Default.Schedule,
                                    contentDescription = "Sending",
                                    tint = tickTint,
                                    modifier = Modifier.size(12.dp)
                                )
                            }
                            MessageDeliveryStatus.SENT -> {
                                Icon(
                                    imageVector = Icons.Default.Done,
                                    contentDescription = "Sent",
                                    tint = tickTint,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                            MessageDeliveryStatus.DELIVERED -> {
                                Icon(
                                    imageVector = Icons.Default.DoneAll,
                                    contentDescription = "Delivered",
                                    tint = tickTint,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                            MessageDeliveryStatus.SEEN -> {
                                Icon(
                                    imageVector = Icons.Default.DoneAll,
                                    contentDescription = "Seen",
                                    tint = tickTint,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PhotoBubbleContent(
    photo: PhotoAttachment,
    isOutgoing: Boolean,
    onDownloadClick: () -> Unit,
    onCancelClick: () -> Unit,
    onOpenFullPhoto: (localFilePath: String?, fallbackBytes: ByteArray?) -> Unit,
    onLongPress: () -> Unit = {}
) {
    val colors = LayoverTheme.colors
    val fullPath = photo.localFilePath?.takeIf { it.isNotBlank() && File(it).exists() }
    val hasPreviewBytes = photo.previewBytes?.isNotEmpty() == true
    val isCrispReady = photo.state == PhotoTransferState.COMPLETED && fullPath != null
    val canOpenZoomViewer = (isOutgoing || photo.state == PhotoTransferState.COMPLETED) &&
        (fullPath != null || hasPreviewBytes)

    val fullBitmap = remember(fullPath, isCrispReady, isOutgoing) {
        if ((isCrispReady || isOutgoing) && fullPath != null) {
            decodeSampledImageBitmap(fullPath, maxDim = 960)
        } else {
            null
        }
    }
    val previewBitmap = remember(photo.previewBytes) {
        photo.previewBytes?.takeIf { it.isNotEmpty() }?.let { bytes ->
            runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
        }
    }

    val containerShape = RoundedCornerShape(12.dp)
    Box(
        modifier = Modifier
            .width(220.dp)
            .height(200.dp)
            .clip(containerShape)
            .background(Color(0xFF151B24))
            .combinedClickable(
                onClick = {
                    if (canOpenZoomViewer) {
                        onOpenFullPhoto(fullPath, photo.previewBytes)
                    }
                },
                onLongClick = { onLongPress() }
            ),
        contentAlignment = Alignment.Center
    ) {
        when {
            fullBitmap != null -> {
                Image(
                    bitmap = fullBitmap,
                    contentDescription = "Photo attachment",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
            previewBitmap != null -> {
                Image(
                    bitmap = previewBitmap,
                    contentDescription = "Photo preview",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .then(if (canOpenZoomViewer) Modifier else Modifier.blur(16.dp))
                )
            }
        }

        if (!isCrispReady) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.42f))
            )

            when (photo.state) {
                PhotoTransferState.AVAILABLE -> {
                    Surface(
                        color = colors.cardSurface.copy(alpha = 0.92f),
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier
                            .border(1.dp, colors.cyanPrimary, RoundedCornerShape(24.dp))
                            .clickable { onDownloadClick() }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.Download,
                                contentDescription = "Download photo",
                                tint = colors.cyanPrimary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Column {
                                Text(
                                    text = "Download",
                                    color = colors.lightText,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = PhotoPreviewGenerator.formatByteSize(photo.fileSizeBytes),
                                    color = colors.mutedText,
                                    fontSize = 10.sp
                                )
                            }
                        }
                    }
                }

                PhotoTransferState.QUEUED -> {
                    Surface(
                        color = colors.cardSurface.copy(alpha = 0.90f),
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier
                            .padding(horizontal = 10.dp)
                            .border(1.dp, colors.cyanPrimary.copy(alpha = 0.65f), RoundedCornerShape(18.dp))
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = photo.statusDetail ?: "Waiting for current download...",
                                color = colors.lightText,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            IconButton(
                                onClick = onCancelClick,
                                modifier = Modifier.size(26.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Cancel queued download",
                                    tint = colors.mutedText,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }
                }

                PhotoTransferState.CONNECTING_WIFI,
                PhotoTransferState.DOWNLOADING -> {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            if (photo.state == PhotoTransferState.DOWNLOADING && photo.progress > 0f) {
                                CircularProgressIndicator(
                                    progress = { photo.progress.coerceIn(0f, 1f) },
                                    color = colors.cyanPrimary,
                                    trackColor = Color.White.copy(alpha = 0.25f),
                                    modifier = Modifier.size(46.dp),
                                    strokeWidth = 3.dp
                                )
                            } else {
                                CircularProgressIndicator(
                                    color = colors.cyanPrimary,
                                    trackColor = Color.White.copy(alpha = 0.25f),
                                    modifier = Modifier.size(46.dp),
                                    strokeWidth = 3.dp
                                )
                            }
                            IconButton(
                                onClick = onCancelClick,
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Cancel photo download",
                                    tint = Color.White,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        val label = photo.statusDetail ?: if (photo.state == PhotoTransferState.DOWNLOADING) {
                            "Downloading ${(photo.progress * 100).toInt()}%"
                        } else {
                            "Connecting Wi-Fi..."
                        }
                        Text(
                            text = label,
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                PhotoTransferState.FAILED -> {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier.padding(horizontal = 10.dp)
                    ) {
                        Surface(
                            color = Color(0xFF3B1D24).copy(alpha = 0.92f),
                            shape = RoundedCornerShape(24.dp),
                            modifier = Modifier
                                .border(1.dp, Color(0xFFFF6E6E), RoundedCornerShape(24.dp))
                                .clickable { onDownloadClick() }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = if (isOutgoing) "Retry send" else "Retry download",
                                    tint = Color(0xFFFF8A80),
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = if (isOutgoing) "Send failed · Retry" else "Retry download",
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                        val detail = photo.statusDetail?.takeIf {
                            it.isNotBlank() && it != "Send failed" && it != "Download failed"
                        }
                        if (detail != null) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = detail,
                                color = Color.White.copy(alpha = 0.88f),
                                fontSize = 10.sp,
                                maxLines = 2
                            )
                        }
                    }
                }

                PhotoTransferState.COMPLETED -> Unit
            }
        }
    }
}