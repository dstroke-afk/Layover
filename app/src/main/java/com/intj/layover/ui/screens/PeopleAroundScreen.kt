package com.intj.layover.ui.screens

import android.Manifest
import android.app.Activity
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.automirrored.filled.PhoneMissed
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.BluetoothDisabled
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.app.ActivityCompat
import com.intj.layover.ble.BlePermissionHelper
import com.intj.layover.ble.BleRecoveryAction
import com.intj.layover.ble.ConnectionRequestPolicy
import com.intj.layover.ble.NotificationRecoveryAction
import com.intj.layover.ble.OnboardingPermissionPolicy
import com.intj.layover.ble.PeerAliasRegistry
import com.intj.layover.calling.MissedCallPolicy
import com.intj.layover.calling.OnlineIdentityRules
import com.intj.layover.calling.PeerSearchAndReconnectPolicy
import com.intj.layover.calling.RemoteUserLookup
import com.intj.layover.diagnostics.LayoverFileLogger
import com.intj.layover.model.ConnectionStatus
import com.intj.layover.model.GenderOption
import com.intj.layover.model.LayoverUiState
import com.intj.layover.model.NearbyPeer
import com.intj.layover.model.PeerDpDownloadState
import com.intj.layover.model.formatPeerNameWithBadge
import com.intj.layover.navigation.LayoverBackground
import com.intj.layover.navigation.resolveChatMessagesForPeer
import com.intj.layover.notifications.UnreadMessageTracker
import com.intj.layover.ui.components.PeerFullResAvatarViewerDialog
import com.intj.layover.ui.components.decodeSampledImageBitmap
import com.intj.layover.ui.theme.LayoverTheme
import com.intj.layover.wifi.PeerDpCacheStore
import kotlinx.coroutines.delay
import java.io.File

internal fun initialsForName(name: String, fallback: String = "?"): String {
    val computed = name.trim()
        .split("\\s+".toRegex())
        .mapNotNull { it.firstOrNull()?.toString() }
        .take(2)
        .joinToString("")
        .uppercase()
    return computed.ifEmpty { fallback }
}

private fun isPlaceholderPeerName(name: String): Boolean {
    val trimmed = name.trim()
    return trimmed.isEmpty() || trimmed.startsWith("Layover Peer (", ignoreCase = true)
}

private fun expandedPeerIdentityAliases(peer: NearbyPeer): Set<String> {
    val result = linkedSetOf<String>()
    fun addId(raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        result.add(trimmed)
        result.addAll(PeerAliasRegistry.resolveAliases(trimmed))
    }
    addId(peer.id)
    addId(peer.handle)
    return result
}

private fun peersShareIdentity(
    a: NearbyPeer,
    aAliases: Set<String>,
    b: NearbyPeer,
    bAliases: Set<String>
): Boolean {
    if (aAliases.any { aId -> bAliases.any { bId -> aId.equals(bId, ignoreCase = true) } }) {
        return true
    }
    if (!a.onlineKey.isNullOrBlank() &&
        !b.onlineKey.isNullOrBlank() &&
        a.onlineKey.equals(b.onlineKey, ignoreCase = true)
    ) {
        return true
    }
    val aRealName = a.displayName.trim().takeUnless(::isPlaceholderPeerName)
    val bRealName = b.displayName.trim().takeUnless(::isPlaceholderPeerName)
    return aRealName != null && bRealName != null && aRealName.equals(bRealName, ignoreCase = true)
}

private fun mergeCanonicalPeers(existing: NearbyPeer, incoming: NearbyPeer): NearbyPeer {
    val statusPriority = mapOf(
        ConnectionStatus.ACCEPTED to 4,
        ConnectionStatus.REQUESTED to 3,
        ConnectionStatus.DECLINED to 2,
        ConnectionStatus.NONE to 1
    )
    val bestStatus = if ((statusPriority[incoming.status] ?: 0) > (statusPriority[existing.status] ?: 0)) {
        incoming.status
    } else {
        existing.status
    }

    val combinedAliases = expandedPeerIdentityAliases(existing) + expandedPeerIdentityAliases(incoming)
    val preferredDevId = listOf(existing.id, incoming.id, existing.handle, incoming.handle)
        .firstOrNull { it.startsWith("dev_", ignoreCase = true) }
        ?: combinedAliases.firstOrNull { it.startsWith("dev_", ignoreCase = true) }

    val bestId = preferredDevId
        ?: existing.id.ifBlank { incoming.id }
    val bestHandle = preferredDevId
        ?: existing.handle.ifBlank { incoming.handle }.ifBlank { bestId }

    val existingName = existing.displayName.trim()
    val incomingName = incoming.displayName.trim()
    val existingReal = !isPlaceholderPeerName(existingName)
    val incomingReal = !isPlaceholderPeerName(incomingName)
    val bestName = when {
        incomingReal && existingReal -> {
            when {
                existingName.length > incomingName.length &&
                    existingName.startsWith(incomingName, ignoreCase = true) -> existingName
                incomingName.length > existingName.length &&
                    incomingName.startsWith(existingName, ignoreCase = true) -> incomingName
                else -> incomingName
            }
        }
        incomingReal -> incomingName
        existingReal -> existingName
        incomingName.isNotEmpty() -> incomingName
        else -> existingName
    }

    val bestGender = incoming.gender ?: existing.gender
    val bestAge = incoming.age?.takeIf { it > 0 } ?: existing.age?.takeIf { it > 0 }
    val bestAvatarBytes = incoming.avatar.avatarBase64OrBytes?.takeIf { it.isNotEmpty() }
        ?: existing.avatar.avatarBase64OrBytes?.takeIf { it.isNotEmpty() }
    val bestDigest = PeerDpCacheStore.computeAvatarDigest(bestAvatarBytes)
    val bestCroppedPath = listOfNotNull(
        incoming.avatar.croppedFullResPath?.takeIf {
            bestDigest == null || incoming.avatar.croppedFullResDigest == bestDigest
        },
        existing.avatar.croppedFullResPath?.takeIf {
            bestDigest == null || existing.avatar.croppedFullResDigest == bestDigest
        }
    ).firstOrNull { PeerDpCacheStore.isCroppedPeerDpPath(it) }

    val bestDeclineCount = if (bestStatus == ConnectionStatus.ACCEPTED) {
        0
    } else {
        maxOf(existing.declineCount, incoming.declineCount)
    }
    val effectiveStatus = if (bestStatus != ConnectionStatus.ACCEPTED &&
        bestDeclineCount >= ConnectionRequestPolicy.MAX_DECLINES_BEFORE_LOCKOUT
    ) {
        ConnectionStatus.DECLINED
    } else {
        bestStatus
    }

    return existing.copy(
        id = bestId,
        handle = bestHandle,
        displayName = bestName,
        gender = bestGender,
        age = bestAge,
        status = effectiveStatus,
        declineCount = bestDeclineCount,
        onlineKey = incoming.onlineKey ?: existing.onlineKey,
        onlinePublicKey = incoming.onlinePublicKey ?: existing.onlinePublicKey,
        avatar = existing.avatar.copy(
            peerId = bestId,
            initials = initialsForName(bestName, fallback = existing.avatar.initials.ifEmpty { "?" }),
            avatarBase64OrBytes = bestAvatarBytes,
            croppedFullResPath = bestCroppedPath,
            croppedFullResDigest = if (bestCroppedPath != null) bestDigest else null
        )
    )
}

/**
 * Resolves the verified cropped full-resolution DP file path for a **People Around** peer row,
 * matching strictly on the peer's current [avatarDigest] and versioned cropped DP files (`dp_v2_*`).
 * Returns `null` when no verified cropped full-res DP is cached yet so the row falls back to the
 * lightweight BLE thumbnail.
 */
internal fun resolvePeopleAroundCroppedDpPath(
    avatarDigest: String?,
    peerAvatar: com.intj.layover.model.PeerAvatar,
    dpDownloadState: PeerDpDownloadState?,
    diskLookup: (String) -> String? = { null },
    fileExists: (String) -> Boolean = { path -> File(path).exists() }
): String? {
    val digest = avatarDigest?.takeIf { it.isNotBlank() } ?: return null
    val candidates = listOfNotNull(
        dpDownloadState
            ?.takeIf { it.avatarDigest == digest && it.state == com.intj.layover.model.PhotoTransferState.COMPLETED }
            ?.localFilePath,
        peerAvatar.croppedFullResPath
            ?.takeIf { peerAvatar.croppedFullResDigest == digest },
        diskLookup(digest)
    )
    return candidates.firstOrNull { path ->
        path.isNotBlank() && PeerDpCacheStore.isCroppedPeerDpPath(path) && fileExists(path)
    }
}

fun canonicalDeduplicatePeers(peers: List<NearbyPeer>): List<NearbyPeer> {
    val canonicalList = mutableListOf<NearbyPeer>()
    val aliasCache = mutableListOf<MutableSet<String>>()

    for (p in peers) {
        val pAliases = expandedPeerIdentityAliases(p)
        val matchingIndices = canonicalList.indices.filter { idx ->
            peersShareIdentity(canonicalList[idx], aliasCache[idx], p, pAliases)
        }

        if (matchingIndices.isEmpty()) {
            canonicalList.add(p)
            aliasCache.add(pAliases.toMutableSet())
        } else {
            val primaryIdx = matchingIndices.first()
            var merged = mergeCanonicalPeers(canonicalList[primaryIdx], p)
            val mergedAliases = linkedSetOf<String>().apply {
                addAll(aliasCache[primaryIdx])
                addAll(pAliases)
            }

            // If p bridges multiple previously separate entries, merge them all into primaryIdx
            for (extraIdx in matchingIndices.drop(1).asReversed()) {
                merged = mergeCanonicalPeers(merged, canonicalList[extraIdx])
                mergedAliases.addAll(aliasCache[extraIdx])
                canonicalList.removeAt(extraIdx)
                aliasCache.removeAt(extraIdx)
            }

            mergedAliases.addAll(expandedPeerIdentityAliases(merged))
            canonicalList[primaryIdx] = merged
            aliasCache[primaryIdx] = mergedAliases
        }
    }

    return canonicalList
}

private sealed interface RemoteOnlineIdLookupState {
    data object Idle : RemoteOnlineIdLookupState
    data object Loading : RemoteOnlineIdLookupState
    data class Found(val user: RemoteUserLookup) : RemoteOnlineIdLookupState
    data object NotFound : RemoteOnlineIdLookupState
    data object FallbackOffline : RemoteOnlineIdLookupState
}

@Composable
fun PeopleAroundScreen(
    uiState: LayoverUiState,
    initialSearchActive: Boolean = false,
    blePermissionDeniedOrDismissed: Boolean = false,
    hasBlePermissionsState: Boolean? = null,
    hasNotificationsEnabledState: Boolean? = null,
    isBlePermissionPromptOpen: Boolean = false,
    isNotificationPermissionPromptOpen: Boolean = false,
    initialBleFlowDone: Boolean? = null,
    initialNotificationFlowDone: Boolean? = null,
    hasSetUsername: Boolean? = null,
    onRequestBlePermissions: (() -> Unit)? = null,
    onRequestNotificationsPermission: (() -> Unit)? = null,
    onConnectPeer: (String) -> Unit,
    onOpenChat: (String) -> Unit,
    onReconnectByOnlineId: (String) -> Unit = {},
    onLookupUserByOnlineId: (suspend (String) -> Result<RemoteUserLookup?>)? = null,
    onConnectRemoteUserByOnlineId: (RemoteUserLookup) -> Unit = {},
    onToggleBlockPeer: (String) -> Unit,
    onToggleMutePeer: (String) -> Unit,
    onRequestPeerFullResDp: (peerId: String, avatarDigest: String) -> Unit = { peerId, digest ->
        if (peerId.isNotBlank() && digest.isNotBlank()) {
            uiState.transport.downloadPeerProfilePicture(peerId, digest)
        }
    },
    onEnsurePeerOnlineAvatar: (onlineKey: String) -> Unit = {},
    onNavigateToProfile: () -> Unit,
    onNavigateToSettings: () -> Unit = {},
    onNavigateToLogout: () -> Unit = {},
    onNavigateBack: () -> Unit,
    onOpenAppSettings: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val dpCacheStore = remember(context) { PeerDpCacheStore(context) }
    val colors = LayoverTheme.colors
    var searchActive by remember { mutableStateOf(initialSearchActive) }
    var searchQuery by remember { mutableStateOf("") }
    var showMenu by remember { mutableStateOf(false) }
    var showAboutDialog by remember { mutableStateOf(false) }
    var showDiagnosticsDialog by remember { mutableStateOf(false) }

    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var hasBlePermissions by remember {
        mutableStateOf(hasBlePermissionsState ?: BlePermissionHelper.hasAllNearbyRecoveryPermissions(context))
    }
    var hasNotificationsEnabled by remember {
        mutableStateOf(hasNotificationsEnabledState ?: BlePermissionHelper.hasNotificationPermission(context))
    }
    LaunchedEffect(hasBlePermissionsState) {
        if (hasBlePermissionsState != null) {
            hasBlePermissions = hasBlePermissionsState
        }
    }
    LaunchedEffect(hasNotificationsEnabledState) {
        if (hasNotificationsEnabledState != null) {
            hasNotificationsEnabled = hasNotificationsEnabledState
        }
    }
    androidx.compose.runtime.DisposableEffect(lifecycleOwner, uiState.nearbyPeers.size, uiState.diagnostics.discoveredPeersCount) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME || event == androidx.lifecycle.Lifecycle.Event.ON_START) {
                hasBlePermissions = BlePermissionHelper.hasAllNearbyRecoveryPermissions(context)
                hasNotificationsEnabled = BlePermissionHelper.hasNotificationPermission(context)
            }
        }
        hasBlePermissions = BlePermissionHelper.hasAllNearbyRecoveryPermissions(context)
        hasNotificationsEnabled = BlePermissionHelper.hasNotificationPermission(context)
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val fallbackBlePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val grantedNow = BlePermissionHelper.hasAllNearbyRecoveryPermissions(context)
        hasBlePermissions = grantedNow
        val prefsHandle = context.getSharedPreferences("layover_user_profile", android.content.Context.MODE_PRIVATE)
        prefsHandle.edit()
            .putBoolean("initial_permission_flow_done", true)
            .putBoolean("ble_permission_prompt_open", false)
            .putBoolean("ble_permission_denied_or_dismissed", !grantedNow)
            .apply()
    }

    val fallbackNotificationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        hasNotificationsEnabled = BlePermissionHelper.hasNotificationPermission(context)
    }

    if (showAboutDialog) {
        AboutDialog(onDismiss = { showAboutDialog = false })
    }

    if (showDiagnosticsDialog) {
        DiagnosticsDialog(uiState = uiState, onDismiss = { showDiagnosticsDialog = false })
    }

    val canonicalPeers = remember(uiState.nearbyPeers) {
        canonicalDeduplicatePeers(uiState.nearbyPeers)
    }
    val filteredPeers = remember(canonicalPeers, searchQuery, uiState.blockedPeerIds) {
        PeerSearchAndReconnectPolicy.filterPeers(canonicalPeers, searchQuery)
    }
    val onlineIdReconnectCandidate = remember(
        searchActive,
        searchQuery,
        uiState.userProfile.onlineKey,
        canonicalPeers
    ) {
        if (!searchActive) {
            null
        } else {
            PeerSearchAndReconnectPolicy.resolveOnlineIdReconnectCandidate(
                rawQuery = searchQuery,
                selfOnlineKey = uiState.userProfile.onlineKey,
                existingPeers = canonicalPeers
            )
        }
    }

    var remoteLookupState by remember { mutableStateOf<RemoteOnlineIdLookupState>(RemoteOnlineIdLookupState.Idle) }
    val trimmedSearchQuery = searchQuery.trim()
    val hasAcceptedLocalOnlineIdMatch = remember(canonicalPeers, trimmedSearchQuery) {
        trimmedSearchQuery.isNotEmpty() && canonicalPeers.any { peer ->
            peer.onlineKey.equals(trimmedSearchQuery, ignoreCase = true) &&
                peer.status == ConnectionStatus.ACCEPTED
        }
    }
    val isSelfOnlineIdQuery = remember(uiState.userProfile.onlineKey, trimmedSearchQuery) {
        val selfKey = uiState.userProfile.onlineKey?.trim().orEmpty()
        selfKey.isNotEmpty() && trimmedSearchQuery.equals(selfKey, ignoreCase = true)
    }

    LaunchedEffect(
        searchActive,
        trimmedSearchQuery,
        hasAcceptedLocalOnlineIdMatch,
        isSelfOnlineIdQuery,
        onLookupUserByOnlineId
    ) {
        if (!searchActive ||
            onLookupUserByOnlineId == null ||
            trimmedSearchQuery.isEmpty() ||
            isSelfOnlineIdQuery ||
            hasAcceptedLocalOnlineIdMatch ||
            !OnlineIdentityRules.isValidOnlineKey(trimmedSearchQuery)
        ) {
            remoteLookupState = RemoteOnlineIdLookupState.Idle
            return@LaunchedEffect
        }
        remoteLookupState = RemoteOnlineIdLookupState.Loading
        delay(400L)
        val result = onLookupUserByOnlineId(trimmedSearchQuery)
        result.onSuccess { remoteUser ->
            remoteLookupState = if (remoteUser != null) {
                RemoteOnlineIdLookupState.Found(remoteUser)
            } else {
                RemoteOnlineIdLookupState.NotFound
            }
        }.onFailure {
            remoteLookupState = RemoteOnlineIdLookupState.FallbackOffline
        }
    }

    val openSettingsAction: () -> Unit = onOpenAppSettings ?: {
        val missingPerms = BlePermissionHelper.getMissingNearbyRecoveryPermissions(context).joinToString()
        LayoverFileLogger.log("BlePermissionRecoveryCard: opening App Settings for permanently denied Nearby/BLE perms: $missingPerms")
        Log.d("LayoverBLE", "BlePermissionRecoveryCard: opening App Settings for permanently denied Nearby/BLE perms: $missingPerms")
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    val bleRecoveryAction: () -> Unit = onRequestBlePermissions ?: {
        val prefsHandle = context.getSharedPreferences("layover_user_profile", android.content.Context.MODE_PRIVATE)
        val missingNearbyPerms = BlePermissionHelper.getMissingNearbyRecoveryPermissions(context)
        val hasAllNearby = missingNearbyPerms.isEmpty()
        val missingIncludesNeverRequestedWifi = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            missingNearbyPerms.contains(Manifest.permission.NEARBY_WIFI_DEVICES) &&
            !prefsHandle.getBoolean("wifi_hotspot_permission_requested_v1", false)
        val alreadyRequested = !missingIncludesNeverRequestedWifi && (
            prefsHandle.getBoolean("initial_permission_flow_done", false) ||
                prefsHandle.getBoolean("ble_permission_denied_or_dismissed", false)
            )
        val activity = generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>()
            .firstOrNull()
        val shouldShowAnyRationale = activity != null && missingNearbyPerms.any { perm ->
            ActivityCompat.shouldShowRequestPermissionRationale(activity, perm)
        }
        when (
            OnboardingPermissionPolicy.resolveBleRecoveryTapAction(
                hasAllBlePermissions = hasAllNearby,
                alreadyRequestedRuntimePermissions = alreadyRequested,
                shouldShowAnyRationale = shouldShowAnyRationale
            )
        ) {
            BleRecoveryAction.NONE -> {
                hasBlePermissions = true
            }
            BleRecoveryAction.REQUEST_RUNTIME_PERMISSIONS -> {
                val permsToRequest = if (missingNearbyPerms.isNotEmpty()) {
                    missingNearbyPerms
                } else {
                    BlePermissionHelper.getNearbyRecoveryPermissions()
                }
                LayoverFileLogger.log(
                    "BlePermissionRecoveryCard: requesting missing Nearby/BLE runtime permissions: ${permsToRequest.joinToString()}"
                )
                Log.d(
                    "LayoverBLE",
                    "BlePermissionRecoveryCard: requesting missing Nearby/BLE runtime permissions: ${permsToRequest.joinToString()}"
                )
                prefsHandle.edit()
                    .putBoolean("ble_permission_prompt_open", true)
                    .putBoolean("wifi_hotspot_permission_requested_v1", true)
                    .apply()
                fallbackBlePermissionLauncher.launch(permsToRequest)
            }
            BleRecoveryAction.OPEN_APP_SETTINGS -> {
                openSettingsAction()
            }
        }
    }

    val openNotificationSettingsFallback: () -> Unit = {
        val notifIntent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val detailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(notifIntent) }
            .onFailure { context.startActivity(detailsIntent) }
    }

    val notificationsRecoveryAction: () -> Unit = onRequestNotificationsPermission ?: {
        val prefsHandle = context.getSharedPreferences("layover_user_profile", android.content.Context.MODE_PRIVATE)
        val postGranted = BlePermissionHelper.hasPostNotificationsRuntimePermission(context)
        val enabledNow = BlePermissionHelper.areNotificationsEnabled(context)
        val alreadyRequested = prefsHandle.getBoolean("notification_permission_requested", false)
        val notifPerm = BlePermissionHelper.getNotificationPermissionOrNull()
        val activity = generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>()
            .firstOrNull()
        val shouldShowRationale = notifPerm != null && activity != null &&
            ActivityCompat.shouldShowRequestPermissionRationale(activity, notifPerm)
        when (
            OnboardingPermissionPolicy.resolveNotificationRecoveryTapAction(
                sdkInt = Build.VERSION.SDK_INT,
                hasPostNotificationsPermission = postGranted,
                areNotificationsEnabled = enabledNow,
                alreadyRequestedRuntimePermission = alreadyRequested,
                shouldShowRationale = shouldShowRationale
            )
        ) {
            NotificationRecoveryAction.NONE -> {
                hasNotificationsEnabled = true
            }
            NotificationRecoveryAction.REQUEST_RUNTIME_PERMISSION -> {
                if (notifPerm != null) {
                    prefsHandle.edit().putBoolean("notification_permission_requested", true).apply()
                    fallbackNotificationLauncher.launch(notifPerm)
                } else {
                    openNotificationSettingsFallback()
                }
            }
            NotificationRecoveryAction.OPEN_NOTIFICATION_SETTINGS -> {
                openNotificationSettingsFallback()
            }
        }
    }

    val prefsHandle = remember(context) {
        context.getSharedPreferences("layover_user_profile", android.content.Context.MODE_PRIVATE)
    }
    val resolvedBleFlowDone = initialBleFlowDone ?: prefsHandle.getBoolean("initial_permission_flow_done", false)
    val resolvedNotificationFlowDone = initialNotificationFlowDone ?: (
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            prefsHandle.getBoolean("initial_notification_permission_flow_done", false) ||
            prefsHandle.getBoolean("notification_permission_requested", false)
        )
    val resolvedHasSetUsername = hasSetUsername ?: (
        uiState.userProfile.displayName.isNotBlank() || prefsHandle.getBoolean("username_set", false)
        )
    val pinnedCards = OnboardingPermissionPolicy.resolvePinnedPermissionCards(
        hasBlePermissions = hasBlePermissions,
        hasNotificationsEnabled = hasNotificationsEnabled,
        isBlePromptOpen = isBlePermissionPromptOpen || prefsHandle.getBoolean("ble_permission_prompt_open", false),
        isNotificationPromptOpen = isNotificationPermissionPromptOpen ||
            prefsHandle.getBoolean("notification_permission_prompt_open", false),
        initialBleFlowDone = resolvedBleFlowDone,
        initialNotificationFlowDone = resolvedNotificationFlowDone,
        bleDeniedOrDismissed = blePermissionDeniedOrDismissed ||
            prefsHandle.getBoolean("ble_permission_denied_or_dismissed", false),
        notificationsDeniedOrDismissed = prefsHandle.getBoolean("notification_permission_denied_or_dismissed", false),
        hasSetUsername = resolvedHasSetUsername
    )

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
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "Layover",
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        fontStyle = FontStyle.Italic,
                        fontFamily = FontFamily.Serif,
                        color = colors.lightText
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { searchActive = !searchActive }) {
                        Icon(
                            imageVector = if (searchActive) Icons.Default.Close else Icons.Default.Search,
                            contentDescription = "Toggle Search",
                            tint = if (searchActive) colors.cyanPrimary else colors.lightText
                        )
                    }

                    Box {
                        IconButton(onClick = { showMenu = true }) {
                            Icon(
                                imageVector = Icons.Default.Menu,
                                contentDescription = "Menu",
                                tint = colors.lightText
                            )
                        }

                        DropdownMenu(
                            expanded = showMenu,
                            onDismissRequest = { showMenu = false },
                            modifier = Modifier.background(colors.cardSurface)
                        ) {
                            DropdownMenuItem(
                                text = { Text("My Profile", color = colors.lightText) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.AccountCircle,
                                        contentDescription = null,
                                        tint = colors.cyanPrimary
                                    )
                                },
                                onClick = {
                                    showMenu = false
                                    onNavigateToProfile()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Settings", color = colors.lightText) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.Settings,
                                        contentDescription = null,
                                        tint = colors.cyanPrimary
                                    )
                                },
                                onClick = {
                                    showMenu = false
                                    onNavigateToSettings()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Diagnostics", color = colors.lightText) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.BugReport,
                                        contentDescription = null,
                                        tint = colors.cyanPrimary
                                    )
                                },
                                onClick = {
                                    showMenu = false
                                    showDiagnosticsDialog = true
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("About", color = colors.lightText) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.Info,
                                        contentDescription = null,
                                        tint = colors.cyanAccent
                                    )
                                },
                                onClick = {
                                    showMenu = false
                                    showAboutDialog = true
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Log Out", color = Color(0xFFFF6B6B)) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.Logout,
                                        contentDescription = null,
                                        tint = Color(0xFFFF6B6B)
                                    )
                                },
                                onClick = {
                                    showMenu = false
                                    onNavigateToLogout()
                                }
                            )
                        }
                    }
                }
            }

            if (searchActive) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = {
                        Text(
                            text = PeerSearchAndReconnectPolicy.SEARCH_BAR_PLACEHOLDER,
                            color = colors.mutedText,
                            fontSize = 13.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = colors.cardSurface,
                        unfocusedContainerColor = colors.cardSurface,
                        focusedBorderColor = colors.cyanPrimary,
                        unfocusedBorderColor = colors.incomingBubble,
                        focusedTextColor = colors.lightText,
                        unfocusedTextColor = colors.lightText
                    ),
                    shape = RoundedCornerShape(16.dp),
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Clear",
                                    tint = colors.mutedText
                                )
                            }
                        }
                    }
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = "People Around (${filteredPeers.size})",
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                color = colors.lightText,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 16.dp)
            ) {
                if (pinnedCards.showBleCard) {
                    item(key = "ble_permission_recovery_card") {
                        LayoverFileLogger.logThrottled(
                            "people_around_ble_card",
                            "PeopleAroundScreen: rendering pinned BLE permission recovery card."
                        )
                        BlePermissionRecoveryCard(onClick = bleRecoveryAction)
                    }
                }

                if (pinnedCards.showNotificationsCard) {
                    item(key = "notifications_permission_recovery_card") {
                        LayoverFileLogger.logThrottled(
                            "people_around_notifications_card",
                            "PeopleAroundScreen: rendering pinned Notifications permission recovery card."
                        )
                        NotificationsPermissionRecoveryCard(onClick = notificationsRecoveryAction)
                    }
                }

                when (val lookup = remoteLookupState) {
                    is RemoteOnlineIdLookupState.Loading -> {
                        item(key = "remote_online_id_loading") {
                            Surface(
                                color = colors.cardSurface,
                                shape = RoundedCornerShape(16.dp),
                                border = BorderStroke(1.dp, colors.incomingBubble),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(16.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = colors.cyanPrimary
                                    )
                                    Text(
                                        text = "Searching Online ID...",
                                        color = colors.mutedText,
                                        fontSize = 13.sp
                                    )
                                }
                            }
                        }
                    }

                    is RemoteOnlineIdLookupState.Found -> {
                        item(key = "remote_online_id_found_${lookup.user.onlineId}") {
                            RemoteOnlineIdSearchResultCard(
                                user = lookup.user,
                                onChat = {
                                    searchQuery = ""
                                    onConnectRemoteUserByOnlineId(lookup.user)
                                }
                            )
                        }
                    }

                    is RemoteOnlineIdLookupState.NotFound -> {
                        if (filteredPeers.isEmpty()) {
                            item(key = "remote_online_id_not_found") {
                                Surface(
                                    color = colors.cardSurface.copy(alpha = 0.85f),
                                    shape = RoundedCornerShape(16.dp),
                                    border = BorderStroke(1.dp, colors.incomingBubble),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = "No user found for that Online ID",
                                        color = colors.mutedText,
                                        fontSize = 13.sp,
                                        modifier = Modifier.padding(16.dp)
                                    )
                                }
                            }
                        }
                    }

                    RemoteOnlineIdLookupState.FallbackOffline,
                    RemoteOnlineIdLookupState.Idle -> {
                        val isExplicitOfflineOnlineId = OnlineIdentityRules.isLegacyOnlineKey(trimmedSearchQuery.lowercase()) ||
                            trimmedSearchQuery.matches(Regex("^[0-9A-Fa-f]{12}$"))
                        if ((onLookupUserByOnlineId == null || lookup is RemoteOnlineIdLookupState.FallbackOffline) &&
                            onlineIdReconnectCandidate != null &&
                            filteredPeers.isEmpty() &&
                            isExplicitOfflineOnlineId
                        ) {
                            item(key = "online_id_reconnect_card") {
                                OnlineIdReconnectCard(
                                    suggestedDisplayName = onlineIdReconnectCandidate.suggestedDisplayName,
                                    onReconnect = {
                                        val targetKey = onlineIdReconnectCandidate.normalizedOnlineKey
                                        searchQuery = ""
                                        onReconnectByOnlineId(targetKey)
                                    }
                                )
                            }
                        }
                    }
                }

                items(filteredPeers, key = { it.id }) { peer ->
                    val stablePeerIds = listOfNotNull(
                        peer.id.takeIf { it.isNotBlank() },
                        peer.handle.takeIf { it.isNotBlank() }
                    )
                    val peerStableAliases = remember(peer.id, peer.handle) {
                        (PeerAliasRegistry.resolveStableIdentifiers(stablePeerIds) + stablePeerIds)
                            .filter { it.isNotBlank() }
                            .toSet()
                    }
                    val peerCandidates = listOfNotNull(
                        peer.id.takeIf { it.isNotBlank() },
                        peer.handle.takeIf { it.isNotBlank() },
                        peer.displayName.takeIf { it.isNotBlank() }
                    )
                    val expandedPeerIds = UnreadMessageTracker.expandIdentifiers(peerCandidates)
                    val peerMessages = remember(uiState.chatMessages, expandedPeerIds, peerStableAliases) {
                        resolveChatMessagesForPeer(
                            chatMessages = uiState.chatMessages,
                            candidateAliases = expandedPeerIds + peerStableAliases
                        )
                    }
                    val hasLatestMissedCall = remember(peerMessages) {
                        MissedCallPolicy.isLatestEventMissedCall(peerMessages)
                    }
                    val isBlocked = PeerAliasRegistry.matchesBlocklist(
                        candidates = stablePeerIds,
                        blocklist = uiState.blockedPeerIds
                    )
                    val isBlockedByPeer = PeerAliasRegistry.matchesBlocklist(
                        candidates = stablePeerIds,
                        blocklist = uiState.blockedByPeerIds
                    )
                    val isMuted = expandedPeerIds.any { candidate ->
                        uiState.mutedPeerIds.any { muted ->
                            muted.equals(candidate, ignoreCase = true) ||
                                PeerAliasRegistry.resolveAliases(muted).any { it.equals(candidate, ignoreCase = true) }
                        }
                    }
                    val unreadCount = UnreadMessageTracker.resolveUnreadCount(
                        unreadCountsByPeerId = uiState.unreadCountsByPeerId,
                        peerCandidates = peerCandidates
                    )
                    val peerOnlineKey = peer.onlineKey?.trim()?.takeIf { it.isNotEmpty() }
                    LaunchedEffect(peerOnlineKey) {
                        if (peerOnlineKey != null) {
                            onEnsurePeerOnlineAvatar(peerOnlineKey)
                        }
                    }
                    val avatarDigest = remember(peer.avatar.avatarBase64OrBytes) {
                        PeerDpCacheStore.computeAvatarDigest(peer.avatar.avatarBase64OrBytes)
                    }
                    val dpDownloadState = remember(uiState.peerDpDownloadsByKey, peerStableAliases, avatarDigest) {
                        if (avatarDigest.isNullOrBlank()) {
                            null
                        } else {
                            peerStableAliases.firstNotNullOfOrNull { alias ->
                                uiState.peerDpDownloadsByKey["${alias.lowercase()}|$avatarDigest"]
                            }
                        }
                    }
                    val resolvedDeclineCount = remember(
                        peer.declineCount,
                        uiState.outgoingDeclineCountsByPeerKey,
                        expandedPeerIds,
                        peerStableAliases
                    ) {
                        val aliasCount = (expandedPeerIds + peerStableAliases)
                            .mapNotNull { alias ->
                                uiState.outgoingDeclineCountsByPeerKey[alias.trim().lowercase()]
                            }
                            .maxOrNull() ?: 0
                        maxOf(peer.declineCount, aliasCount)
                    }
                    PeerListItemCard(
                        peer = peer,
                        declineCount = resolvedDeclineCount,
                        isBlocked = isBlocked,
                        isBlockedByPeer = isBlockedByPeer,
                        isMuted = isMuted,
                        unreadCount = unreadCount,
                        hasLatestMissedCall = hasLatestMissedCall,
                        avatarDigest = avatarDigest,
                        dpDownloadState = dpDownloadState,
                        resolveCachedFullResDpPath = { digest ->
                            dpCacheStore.getCachedPeerDpFile(peerStableAliases, digest)?.absolutePath
                        },
                        onRequestFullResDp = { digest ->
                            onRequestPeerFullResDp(peer.id, digest)
                        },
                        onConnect = {
                            onConnectPeer(peer.id)
                        },
                        onChat = { onOpenChat(peer.id) },
                        onToggleBlock = { onToggleBlockPeer(peer.id) },
                        onToggleMute = { onToggleMutePeer(peer.id) }
                    )
                }
            }
        }
    }
}

@Composable
fun BlePermissionRecoveryCard(
    onClick: () -> Unit
) {
    val colors = LayoverTheme.colors
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                LayoverFileLogger.log("BlePermissionRecoveryCard clicked.")
                Log.d("LayoverBLE", "BlePermissionRecoveryCard clicked.")
                onClick()
            },
        colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.5.dp, colors.cyanPrimary.copy(alpha = 0.7f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(colors.incomingBubble)
                    .border(1.5.dp, colors.cyanPrimary, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.BluetoothDisabled,
                    contentDescription = null,
                    tint = colors.cyanPrimary,
                    modifier = Modifier.size(22.dp)
                )
            }

            Spacer(modifier = Modifier.width(14.dp))

            Text(
                text = OnboardingPermissionPolicy.BLE_PERMISSION_CARD_MESSAGE,
                color = colors.lightText,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
fun NotificationsPermissionRecoveryCard(
    onClick: () -> Unit
) {
    val colors = LayoverTheme.colors
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                LayoverFileLogger.log("NotificationsPermissionRecoveryCard clicked.")
                Log.d("LayoverBLE", "NotificationsPermissionRecoveryCard clicked.")
                onClick()
            },
        colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.5.dp, colors.cyanPrimary.copy(alpha = 0.7f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(colors.incomingBubble)
                    .border(1.5.dp, colors.cyanPrimary, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.NotificationsOff,
                    contentDescription = null,
                    tint = colors.cyanPrimary,
                    modifier = Modifier.size(22.dp)
                )
            }

            Spacer(modifier = Modifier.width(14.dp))

            Text(
                text = OnboardingPermissionPolicy.NOTIFICATIONS_PERMISSION_CARD_MESSAGE,
                color = colors.lightText,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun OnlineIdReconnectCard(
    suggestedDisplayName: String,
    onReconnect: () -> Unit
) {
    val colors = LayoverTheme.colors
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onReconnect() },
        colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.5.dp, colors.cyanPrimary.copy(alpha = 0.7f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(colors.incomingBubble)
                        .border(1.5.dp, colors.cyanPrimary, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.PersonAdd,
                        contentDescription = null,
                        tint = colors.cyanPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = suggestedDisplayName,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.lightText,
                        fontSize = 16.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "Reconnect with this peer",
                        color = colors.cyanAccent,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            Surface(
                modifier = Modifier.clickable { onReconnect() },
                color = colors.cyanPrimary,
                shape = RoundedCornerShape(20.dp)
            ) {
                Text(
                    text = "Reconnect",
                    color = colors.darkBackground,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                )
            }
        }
    }
}

@Composable
private fun RemoteOnlineIdSearchResultCard(
    user: RemoteUserLookup,
    onChat: () -> Unit
) {
    val colors = LayoverTheme.colors
    val parsedGender = remember(user.gender) {
        user.gender?.takeIf { it.isNotBlank() }?.let { GenderOption.fromLabelOrName(it) }
    }
    val formattedName = remember(user.username, user.age, parsedGender) {
        formatPeerNameWithBadge(
            displayName = user.username,
            age = user.age,
            gender = parsedGender
        )
    }
    val initials = remember(user.username) { initialsForName(user.username) }
    val statusColor = if (user.isOnline) Color(0xFF10B981) else colors.mutedText
    val statusText = if (user.isOnline) "Online" else "Offline"

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onChat() },
        colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.5.dp, colors.cyanPrimary.copy(alpha = 0.7f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(colors.incomingBubble)
                        .border(1.5.dp, colors.cyanPrimary, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = initials,
                        color = colors.cyanAccent,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = formattedName,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.lightText,
                        fontSize = 16.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(statusColor)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = statusText,
                            color = statusColor,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            Surface(
                modifier = Modifier.clickable { onChat() },
                color = Color(0xFF10B981),
                shape = RoundedCornerShape(20.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Chat,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "Chat",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                }
            }
        }
    }
}

@Composable
fun PeerListItemCard(
    peer: NearbyPeer,
    declineCount: Int = peer.declineCount,
    isBlocked: Boolean,
    isBlockedByPeer: Boolean = false,
    isMuted: Boolean,
    unreadCount: Int = 0,
    hasLatestMissedCall: Boolean = false,
    avatarDigest: String? = null,
    dpDownloadState: PeerDpDownloadState? = null,
    resolveCachedFullResDpPath: (avatarDigest: String) -> String? = { null },
    onRequestFullResDp: (avatarDigest: String) -> Unit = {},
    onConnect: () -> Unit,
    onChat: () -> Unit,
    onToggleBlock: () -> Unit,
    onToggleMute: () -> Unit
) {
    val colors = LayoverTheme.colors
    val requesterPillState = remember(peer.status, declineCount) {
        ConnectionRequestPolicy.resolveRequesterPillState(
            status = peer.status,
            declineCount = declineCount
        )
    }
    val isChatAllowed = requesterPillState.effectiveStatus == ConnectionStatus.ACCEPTED || isBlocked || isBlockedByPeer
    var showEnlargedAvatar by remember(peer.id) { mutableStateOf(false) }
    val formattedPeerName = remember(peer.displayName, peer.age, peer.gender) {
        formatPeerNameWithBadge(peer.displayName, peer.age, peer.gender)
    }
    val displayInitials = remember(peer.displayName, peer.avatar.initials) {
        if (peer.displayName.isNotBlank()) initialsForName(peer.displayName) else peer.avatar.initials
    }
    val rawBytes = peer.avatar.avatarBase64OrBytes
    val effectiveAvatarDigest = remember(avatarDigest, rawBytes) {
        avatarDigest?.takeIf { it.isNotBlank() } ?: PeerDpCacheStore.computeAvatarDigest(rawBytes)
    }
    val peerAvatarBitmap = remember(rawBytes) {
        if (rawBytes != null && rawBytes.isNotEmpty()) {
            val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
            LayoverFileLogger.logThrottled(
                "avatar_decode_${peer.id}_${rawBytes.size}",
                "PeerListItemCard decode: id=${peer.id}, name=${peer.displayName}, bytes=${rawBytes.size}, success=${decoded != null}, w=${decoded?.width ?: 0}, h=${decoded?.height ?: 0}"
            )
            decoded?.asImageBitmap()
        } else {
            null
        }
    }
    val resolvedCroppedFullResPath = remember(
        effectiveAvatarDigest,
        peer.avatar.croppedFullResPath,
        peer.avatar.croppedFullResDigest,
        dpDownloadState?.state,
        dpDownloadState?.localFilePath
    ) {
        resolvePeopleAroundCroppedDpPath(
            avatarDigest = effectiveAvatarDigest,
            peerAvatar = peer.avatar,
            dpDownloadState = dpDownloadState,
            diskLookup = resolveCachedFullResDpPath
        )
    }
    val rowCroppedBitmap = remember(resolvedCroppedFullResPath) {
        resolvedCroppedFullResPath?.let { path -> decodeSampledImageBitmap(path, maxDim = 256) }
    }
    val rowDisplayBitmap = rowCroppedBitmap ?: peerAvatarBitmap

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = isChatAllowed) {
                onChat()
            },
        colors = CardDefaults.cardColors(
            containerColor = if (isBlocked) colors.cardSurface.copy(alpha = 0.6f) else colors.cardSurface
        ),
        shape = RoundedCornerShape(16.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(colors.incomingBubble)
                        .border(
                            1.5.dp,
                            if (isBlocked) colors.mutedText else colors.cyanPrimary,
                            CircleShape
                        )
                        .then(
                            if (!isBlocked && rowDisplayBitmap != null) {
                                Modifier.clickable { showEnlargedAvatar = true }
                            } else {
                                Modifier
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (!isBlocked && rowDisplayBitmap != null) {
                        Image(
                            bitmap = rowDisplayBitmap,
                            contentDescription = "${peer.displayName} avatar",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(CircleShape)
                        )
                    } else {
                        Text(
                            text = displayInitials,
                            fontWeight = FontWeight.Bold,
                            color = if (isBlocked) colors.mutedText else colors.cyanPrimary,
                            fontSize = 17.sp
                        )
                    }
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = formattedPeerName,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isBlocked) colors.mutedText else colors.lightText,
                        fontSize = 16.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    when {
                        isBlocked -> {
                            Text(
                                text = "\uD83D\uDEAB Blocked",
                                color = colors.mutedText,
                                fontSize = 13.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        isBlockedByPeer -> {
                            Text(
                                text = "You've been blocked",
                                color = Color(0xFFF87171),
                                fontSize = 13.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        hasLatestMissedCall -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.PhoneMissed,
                                    contentDescription = MissedCallPolicy.PEOPLE_AROUND_MISSED_CALL_SUBTEXT,
                                    tint = Color(0xFFF87171),
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = MissedCallPolicy.PEOPLE_AROUND_MISSED_CALL_SUBTEXT,
                                    color = Color(0xFFF87171),
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (isMuted) {
                                    Text(
                                        text = "\u2022",
                                        color = colors.mutedText,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.VolumeOff,
                                        contentDescription = "Muted",
                                        tint = colors.mutedText,
                                        modifier = Modifier.size(13.dp)
                                    )
                                }
                            }
                        }
                        isMuted -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                if (unreadCount > 0) {
                                    val unreadLabel = if (unreadCount == 1) {
                                        "1 Unread Message"
                                    } else {
                                        "$unreadCount Unread Messages"
                                    }
                                    Text(
                                        text = unreadLabel,
                                        color = colors.mutedText,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    Text(
                                        text = "\u2022",
                                        color = colors.mutedText,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.VolumeOff,
                                    contentDescription = "Muted",
                                    tint = colors.mutedText,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = "Muted",
                                    color = colors.mutedText,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                        unreadCount > 0 -> {
                            val unreadLabel = if (unreadCount == 1) {
                                "1 Unread Message"
                            } else {
                                "$unreadCount Unread Messages"
                            }
                            Text(
                                text = unreadLabel,
                                color = colors.cyanAccent,
                                fontWeight = FontWeight.Medium,
                                fontSize = 13.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        requesterPillState.secondChanceSubtext != null -> {
                            Text(
                                text = requesterPillState.secondChanceSubtext,
                                color = colors.mutedText,
                                fontSize = 12.sp,
                                lineHeight = 15.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                if (isBlocked) {
                    Surface(
                        modifier = Modifier.clickable { onToggleBlock() },
                        color = colors.incomingBubble,
                        shape = RoundedCornerShape(20.dp)
                    ) {
                        Text(
                            text = "Unblock",
                            color = colors.lightText,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                } else if (isBlockedByPeer) {
                    Surface(
                        modifier = Modifier.clickable { onChat() },
                        color = Color(0xFFEF4444).copy(alpha = 0.14f),
                        shape = RoundedCornerShape(20.dp)
                    ) {
                        Text(
                            text = "Blocked",
                            color = Color(0xFFF87171),
                            fontWeight = FontWeight.Medium,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                } else {
                    when (requesterPillState.effectiveStatus) {
                        ConnectionStatus.NONE -> {
                            Surface(
                                modifier = Modifier.clickable { onConnect() },
                                color = Color(0xFF10B981),
                                shape = RoundedCornerShape(20.dp)
                            ) {
                                Text(
                                    text = "Request",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                                )
                            }
                        }

                        ConnectionStatus.REQUESTED -> {
                            Surface(
                                modifier = Modifier.clickable { onConnect() },
                                color = colors.incomingBubble,
                                shape = RoundedCornerShape(20.dp)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Check,
                                        contentDescription = null,
                                        tint = colors.mutedText,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = "Requested",
                                        color = colors.mutedText,
                                        fontWeight = FontWeight.Medium,
                                        fontSize = 13.sp
                                    )
                                }
                            }
                        }

                        ConnectionStatus.ACCEPTED -> {
                            Surface(
                                modifier = Modifier.clickable { onChat() },
                                color = Color(0xFF10B981),
                                shape = RoundedCornerShape(20.dp)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.Chat,
                                        contentDescription = null,
                                        tint = Color.White,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = "Connected",
                                        color = Color.White,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp
                                    )
                                }
                            }
                        }

                        ConnectionStatus.DECLINED -> {
                            Surface(
                                color = colors.incomingBubble,
                                shape = RoundedCornerShape(20.dp)
                            ) {
                                Text(
                                    text = "Declined",
                                    color = colors.mutedText,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showEnlargedAvatar && !isBlocked && rowDisplayBitmap != null) {
        val viewerFullResBitmap = remember(resolvedCroppedFullResPath) {
            resolvedCroppedFullResPath?.let { path -> decodeSampledImageBitmap(path, maxDim = 2048) }
        }
        PeerFullResAvatarViewerDialog(
            peerId = peer.id,
            title = formattedPeerName,
            thumbnailBitmap = peerAvatarBitmap,
            fullResBitmap = viewerFullResBitmap,
            avatarDigest = effectiveAvatarDigest,
            dpDownloadState = dpDownloadState,
            isBlocked = isBlocked,
            isBlockedByPeer = isBlockedByPeer,
            onRequestFullResDp = onRequestFullResDp,
            onDismiss = { showEnlargedAvatar = false }
        )
    }
}

@Composable
fun OneTimeUsernameDialog(
    onConfirmUsername: (username: String, gender: GenderOption, age: Int) -> Unit
) {
    val colors = LayoverTheme.colors
    var usernameInput by remember { mutableStateOf("") }
    var selectedGender by remember { mutableStateOf<GenderOption?>(null) }
    var ageInput by remember { mutableStateOf("") }

    val hasSpace = usernameInput.any { it.isWhitespace() }
    val tooLong = usernameInput.length > 7
    val isUsernameValid = usernameInput.isNotEmpty() && !hasSpace && !tooLong

    val trimmedAge = ageInput.trim()
    val parsedAge = trimmedAge.toIntOrNull()
    val isAgeValid = parsedAge != null && parsedAge in 13..120

    val isValid = isUsernameValid && selectedGender != null && isAgeValid

    val errorMessage = when {
        hasSpace -> "Spaces are not allowed in your username."
        tooLong -> "Username must be 7 characters or fewer."
        else -> null
    }

    val ageErrorMessage = when {
        trimmedAge.isEmpty() -> null
        parsedAge == null -> "Enter a valid age in years."
        parsedAge !in 13..120 -> "Age must be between 13 and 120."
        else -> null
    }

    androidx.compose.material3.AlertDialog(
        onDismissRequest = {},
        containerColor = colors.cardSurface,
        title = {
            Text(
                text = "Set Your Username",
                color = colors.lightText,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column {
                Surface(
                    color = colors.incomingBubble,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Your username can only be set once and cannot be changed later.",
                        color = colors.cyanAccent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(10.dp)
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                OutlinedTextField(
                    value = usernameInput,
                    onValueChange = { usernameInput = it },
                    singleLine = true,
                    placeholder = {
                        Text("Up to 7 chars, no spaces", color = colors.mutedText)
                    },
                    supportingText = {
                        Text(
                            text = errorMessage ?: "${usernameInput.length}/7 characters • No spaces",
                            color = if (errorMessage != null) Color(0xFFFF5252) else colors.mutedText,
                            fontSize = 12.sp
                        )
                    },
                    isError = errorMessage != null,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(12.dp))

                Text(
                    text = "Your Age",
                    color = colors.lightText,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )

                Spacer(modifier = Modifier.height(6.dp))

                OutlinedTextField(
                    value = ageInput,
                    onValueChange = { ageInput = it },
                    singleLine = true,
                    placeholder = {
                        Text("Enter age (e.g. 25)", color = colors.mutedText)
                    },
                    supportingText = {
                        Text(
                            text = ageErrorMessage ?: "Required (13–120 years)",
                            color = if (ageErrorMessage != null) Color(0xFFFF5252) else colors.mutedText,
                            fontSize = 12.sp
                        )
                    },
                    isError = ageErrorMessage != null,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(14.dp))

                Text(
                    text = "Select Gender",
                    color = colors.lightText,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    GenderOption.entries.forEach { option ->
                        val isSelected = selectedGender == option
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { selectedGender = option },
                            color = if (isSelected) colors.cyanPrimary.copy(alpha = 0.18f) else colors.incomingBubble,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(
                                width = 1.5.dp,
                                color = if (isSelected) colors.cyanPrimary else Color.Transparent
                            )
                        ) {
                            Box(
                                modifier = Modifier.padding(vertical = 10.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = option.label,
                                    color = if (isSelected) colors.cyanPrimary else colors.lightText,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    fontSize = 14.sp
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.Button(
                enabled = isValid,
                onClick = {
                    val chosenGender = selectedGender ?: GenderOption.MALE
                    val chosenAge = parsedAge ?: return@Button
                    onConfirmUsername(usernameInput.trim().take(7), chosenGender, chosenAge)
                }
            ) {
                Text("Save Profile")
            }
        }
    )
}
