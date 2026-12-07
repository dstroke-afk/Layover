package com.intj.layover.navigation

import android.content.res.Configuration
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.statusBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.intj.layover.ble.PeerAliasRegistry
import com.intj.layover.calling.RemoteUserLookup
import com.intj.layover.calling.VoiceCallUiState
import com.intj.layover.diagnostics.LayoverFileLogger
import com.intj.layover.model.ChatMessage
import com.intj.layover.model.ConnectionStatus
import com.intj.layover.model.GenderOption
import com.intj.layover.model.LayoverUiState
import com.intj.layover.model.MessageDeliveryStatus
import com.intj.layover.ui.components.decodeSampledBitmapFromFile
import com.intj.layover.ui.screens.AuthScreen
import com.intj.layover.ui.screens.ChatScreen
import com.intj.layover.ui.screens.DEFAULT_LOADING_DISPLAY_MS
import com.intj.layover.ui.screens.IncomingCallScreen
import com.intj.layover.ui.screens.LayoverLoadingScreen
import com.intj.layover.ui.screens.LogoutScreen
import com.intj.layover.ui.screens.PeopleAroundScreen
import com.intj.layover.ui.screens.ProfileScreen
import com.intj.layover.ui.screens.ScanScreen
import com.intj.layover.ui.screens.SettingsScreen
import com.intj.layover.ui.screens.canonicalDeduplicatePeers
import com.intj.layover.ui.screens.formatMessageBubbleTimestamp
import com.intj.layover.ui.theme.LayoverTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed class LayoverRoute(val route: String) {
    data object Splash : LayoverRoute("splash")
    data object Auth : LayoverRoute("auth")
    data object Scan : LayoverRoute("scan")
    data object PeopleAround : LayoverRoute("people_around")
    data object Profile : LayoverRoute("profile")
    data object Settings : LayoverRoute("settings")
    data object Logout : LayoverRoute("logout")
    data class PeerProfile(val peerId: String) : LayoverRoute("peer_profile/$peerId") {
        companion object {
            const val ROUTE_PATTERN = "peer_profile/{peerId}"
            fun createRoute(peerId: String) = "peer_profile/$peerId"
        }
    }
    data class Chat(val peerId: String) : LayoverRoute("chat/$peerId") {
        companion object {
            const val ROUTE_PATTERN = "chat/{peerId}"
            fun createRoute(peerId: String) = "chat/$peerId"
        }
    }
    data object IncomingCall : LayoverRoute("incoming_call")
}

internal fun resolveChatMessagesForPeer(
    chatMessages: Map<String, List<ChatMessage>>,
    candidateAliases: Collection<String?>
): List<ChatMessage> {
    val cleanAliases = candidateAliases
        .mapNotNull { it?.trim()?.takeIf { s -> s.isNotEmpty() } }
        .toSet()
    if (cleanAliases.isEmpty() || chatMessages.isEmpty()) return emptyList()

    val mergedById = LinkedHashMap<String, ChatMessage>()
    for ((key, list) in chatMessages) {
        val matches = cleanAliases.any { alias -> key.equals(alias, ignoreCase = true) }
        if (matches) {
            for (msg in list) {
                val existing = mergedById[msg.id]
                if (existing == null) {
                    mergedById[msg.id] = msg
                } else {
                    val existingAtt = existing.photoAttachment
                    val newAtt = msg.photoAttachment
                    val newWins = newAtt != null && (
                        existingAtt == null ||
                            (newAtt.state == com.intj.layover.model.PhotoTransferState.COMPLETED &&
                                existingAtt.state != com.intj.layover.model.PhotoTransferState.COMPLETED) ||
                            (newAtt.localFilePath != null && existingAtt.localFilePath == null) ||
                            (newAtt.progress > existingAtt.progress &&
                                existingAtt.state != com.intj.layover.model.PhotoTransferState.COMPLETED)
                        )
                    val existingRank = com.intj.layover.ble.LayoverAppRuntime.deliveryStatusRank(existing.deliveryStatus)
                    val newRank = com.intj.layover.ble.LayoverAppRuntime.deliveryStatusRank(msg.deliveryStatus)
                    val bestStatus = if (newRank > existingRank) msg.deliveryStatus else existing.deliveryStatus
                    val bestDeliveredAt = existing.deliveredAtMillis ?: msg.deliveredAtMillis
                    val bestSeenAt = existing.seenAtMillis ?: msg.seenAtMillis
                    val base = if (newWins) msg else existing
                    mergedById[msg.id] = base.copy(
                        deliveryStatus = bestStatus,
                        deliveredAtMillis = bestDeliveredAt,
                        seenAtMillis = bestSeenAt
                    )
                }
            }
        }
    }
    return mergedById.values.toList()
}

val LocalCustomBackgroundBitmap = compositionLocalOf<ImageBitmap?> { null }

@Composable
fun LayoverBackground(
    modifier: Modifier = Modifier,
    scrimAlpha: Float = 0.14f,
    content: @Composable () -> Unit
) {
    val colors = LayoverTheme.colors
    val customBackground = LocalCustomBackgroundBitmap.current

    if (customBackground != null) {
        Box(modifier = modifier.fillMaxSize()) {
            Image(
                bitmap = customBackground,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            if (scrimAlpha > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = scrimAlpha))
                )
            }
            content()
        }
    } else {
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            colors.gradientStart,
                            colors.gradientMid,
                            colors.gradientEnd
                        )
                    )
                )
        ) {
            val context = LocalContext.current
            val drawableId = remember(context) {
                context.resources.getIdentifier("bg_layover", "drawable", context.packageName)
            }
            if (drawableId != 0) {
                Image(
                    painter = painterResource(id = drawableId),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .alpha(colors.overlayAlpha)
                )
            }
            content()
        }
    }
}

@Composable
fun LayoverNavGraph(
    uiState: LayoverUiState,
    onUpdateUiState: (LayoverUiState) -> Unit,
    modifier: Modifier = Modifier,
    navController: NavHostController = rememberNavController(),
    skipSplash: Boolean = false,
    isRuntimeReady: Boolean = true,
    voiceCallState: VoiceCallUiState = VoiceCallUiState(),
    onStartVoiceCallForPeer: (peerId: String, displayName: String, aliases: Collection<String>) -> Unit = { _, _, _ -> },
    onStartVideoCallForPeer: (peerId: String, displayName: String, aliases: Collection<String>) -> Unit = { _, _, _ -> },
    onAnswerIncomingCall: () -> Unit = {},
    onDeclineIncomingCall: () -> Unit = {},
    onDismissVoiceCallBanner: () -> Unit = {},
    onConnectPeerRequest: ((String) -> Unit)? = null,
    onReconnectByOnlineId: (String) -> String? = { null },
    onLookupUserByOnlineId: (suspend (String) -> Result<RemoteUserLookup?>)? = null,
    onConnectRemoteUserByOnlineId: (RemoteUserLookup) -> String? = { null },
    onCheckOnlineIdAvailability: suspend (String) -> Result<Boolean> = {
        Result.failure(IllegalStateException("Auth service unavailable"))
    },
    onRequestLoginOtp: suspend (identifier: String) -> Result<String> = {
        Result.failure(IllegalStateException("Auth service unavailable"))
    },
    onVerifyLoginOtp: suspend (identifier: String, otp: String) -> Result<Unit> = { _, _ ->
        Result.failure(IllegalStateException("Auth service unavailable"))
    },
    onRequestSignupOtp: suspend (onlineId: String, username: String, email: String, age: Int, gender: GenderOption) -> Result<Unit> = { _, _, _, _, _ ->
        Result.failure(IllegalStateException("Auth service unavailable"))
    },
    onVerifySignupOtp: suspend (onlineId: String, username: String, email: String, otp: String, age: Int, gender: GenderOption) -> Result<Unit> = { _, _, _, _, _, _ ->
        Result.failure(IllegalStateException("Auth service unavailable"))
    },
    onLogoutCurrentUser: suspend () -> Result<Unit> = {
        Result.failure(IllegalStateException("Logout service unavailable"))
    },
    peerOnlineKeyResolver: (Collection<String>) -> String? = { null },
    onEnsurePeerOnlineAvatar: (String) -> Unit = {},
    onOpenChatPeer: (String) -> Unit = {},
    onSendChatMessage: ((peerId: String, text: String, msgId: String, replyToText: String?) -> Unit)? = null,
    onPlayOutgoingChatChime: (String) -> Unit = {},
    onSaveCustomBackground: (ByteArray) -> Unit = {},
    onClearCustomBackground: () -> Unit = {},
    onBackUpNow: (suspend () -> Result<Long>)? = null,
    hasBlePermissionsState: Boolean? = null,
    hasNotificationsEnabledState: Boolean? = null,
    isBlePermissionPromptOpen: Boolean = false,
    isNotificationPermissionPromptOpen: Boolean = false,
    initialBleFlowDone: Boolean? = null,
    initialNotificationFlowDone: Boolean? = null,
    hasSetUsername: Boolean? = null,
    onRequestBlePermissions: (() -> Unit)? = null,
    onRequestNotificationsPermission: (() -> Unit)? = null
) {
    var customBackgroundBitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(uiState.customBackgroundPath, uiState.customBackgroundVersion) {
        val path = uiState.customBackgroundPath
        customBackgroundBitmap = if (path.isNullOrBlank()) {
            null
        } else {
            withContext(Dispatchers.IO) {
                decodeSampledBitmapFromFile(path)?.asImageBitmap()
            }
        }
    }
    val toggleBlockPeer = { rawPeerId: String ->
        val queryAliases = PeerAliasRegistry.resolveStableIdentifiers(rawPeerId).ifEmpty { setOf(rawPeerId.trim()) }
        val targetPeer = uiState.nearbyPeers.find { peer ->
            queryAliases.any { q ->
                peer.id.equals(q, ignoreCase = true) ||
                        peer.handle.equals(q, ignoreCase = true)
            }
        }

        val resolvedPeerId = targetPeer?.id?.takeIf { it.isNotBlank() }
            ?: targetPeer?.handle?.takeIf { it.isNotBlank() }
            ?: rawPeerId.trim()

        if (resolvedPeerId.isNotBlank() && resolvedPeerId != "00000000" && resolvedPeerId != "user") {
            val stableSeeds = listOfNotNull(
                rawPeerId,
                resolvedPeerId,
                targetPeer?.id,
                targetPeer?.handle?.ifEmpty { null }
            ).filter { PeerAliasRegistry.isStablePeerIdentifier(it) }

            PeerAliasRegistry.linkAliases(stableSeeds)

            val stableAliases = PeerAliasRegistry.resolveStableIdentifiers(stableSeeds)
                .ifEmpty { setOf(resolvedPeerId) }

            val updatedBlocked = uiState.blockedPeerIds
                .filter { PeerAliasRegistry.isStablePeerIdentifier(it) }
                .toMutableSet()
            val isCurrentlyBlocked = PeerAliasRegistry.matchesBlocklist(stableAliases, updatedBlocked)

            if (isCurrentlyBlocked) {
                updatedBlocked.removeAll { existing ->
                    val expandedExisting = PeerAliasRegistry.resolveStableIdentifiers(existing)
                    stableAliases.any { candidate ->
                        existing.equals(candidate, ignoreCase = true) ||
                            expandedExisting.any { it.equals(candidate, ignoreCase = true) }
                    }
                }
                uiState.transport.sendBlockState(resolvedPeerId, false)
                LayoverFileLogger.log("BLOCK ACTION: Unblocked peerId=$resolvedPeerId. Removed stable aliases=$stableAliases. Total blocked set size=${updatedBlocked.size}")
            } else {
                updatedBlocked.addAll(stableAliases)
                uiState.transport.sendBlockState(resolvedPeerId, true)
                LayoverFileLogger.log("BLOCK ACTION: Blocked peerId=$resolvedPeerId. Added stable aliases=$stableAliases. Total blocked set size=${updatedBlocked.size}, contents=$updatedBlocked")
            }
            onUpdateUiState(uiState.copy(blockedPeerIds = updatedBlocked))
        }
    }

    val toggleMutePeer = { rawPeerId: String ->
        val queryAliases = PeerAliasRegistry.resolveAliases(rawPeerId) + rawPeerId
        val targetPeer = uiState.nearbyPeers.find { peer ->
            queryAliases.any { q ->
                peer.id.equals(q, ignoreCase = true) ||
                        peer.handle.equals(q, ignoreCase = true) ||
                        peer.displayName.equals(q, ignoreCase = true)
            }
        }

        val resolvedPeerId = targetPeer?.id?.takeIf { it.isNotBlank() }
            ?: targetPeer?.handle?.takeIf { it.isNotBlank() }
            ?: rawPeerId.trim()

        if (resolvedPeerId.isNotBlank() && resolvedPeerId != "00000000" && resolvedPeerId != "user") {
            PeerAliasRegistry.linkAliases(
                listOfNotNull(
                    rawPeerId,
                    resolvedPeerId,
                    targetPeer?.id,
                    targetPeer?.handle?.ifEmpty { null },
                    targetPeer?.displayName?.ifEmpty { null }
                )
            )

            val aliases = (
                    PeerAliasRegistry.resolveAliases(resolvedPeerId) +
                            PeerAliasRegistry.resolveAliases(rawPeerId) +
                            listOfNotNull(
                                resolvedPeerId,
                                targetPeer?.id,
                                targetPeer?.handle?.ifEmpty { null },
                                targetPeer?.displayName?.ifEmpty { null }
                            )
                    ).filter { it.isNotBlank() && it != "00000000" && it != "user" }.toSet()

            val updatedMuted = uiState.mutedPeerIds.toMutableSet()
            val isCurrentlyMuted = aliases.any { candidate ->
                updatedMuted.any { existing -> existing.equals(candidate, ignoreCase = true) }
            }

            if (isCurrentlyMuted) {
                updatedMuted.removeAll { existing ->
                    aliases.any { candidate -> existing.equals(candidate, ignoreCase = true) }
                }
                LayoverFileLogger.log("MUTE ACTION: Unmuted peerId=$resolvedPeerId. Removed aliases=$aliases.")
            } else {
                updatedMuted.addAll(aliases)
                LayoverFileLogger.log("MUTE ACTION: Muted peerId=$resolvedPeerId. Added aliases=$aliases.")
            }
            onUpdateUiState(uiState.copy(mutedPeerIds = updatedMuted))
        }
    }

    val startDestination = remember(skipSplash) {
        if (skipSplash) {
            if (hasSetUsername == false) LayoverRoute.Auth.route else LayoverRoute.PeopleAround.route
        } else {
            LayoverRoute.Splash.route
        }
    }

    CompositionLocalProvider(LocalCustomBackgroundBitmap provides customBackgroundBitmap) {
        NavHost(
            navController = navController,
            startDestination = startDestination,
            modifier = modifier.fillMaxSize()
        ) {
        composable(LayoverRoute.Splash.route) {
            LayoverLoadingScreen(
                autoFinishDelayMs = DEFAULT_LOADING_DISPLAY_MS,
                isReady = isRuntimeReady,
                onFinished = {
                    if (navController.currentDestination?.route == LayoverRoute.Splash.route) {
                        val nextRoute = if (hasSetUsername == false) {
                            LayoverRoute.Auth.route
                        } else {
                            LayoverRoute.PeopleAround.route
                        }
                        navController.navigate(nextRoute) {
                            popUpTo(LayoverRoute.Splash.route) { inclusive = true }
                            launchSingleTop = true
                        }
                    }
                }
            )
        }

        composable(LayoverRoute.Auth.route) {
            AuthScreen(
                onCheckOnlineIdAvailability = onCheckOnlineIdAvailability,
                onRequestLoginOtp = onRequestLoginOtp,
                onVerifyLoginOtp = onVerifyLoginOtp,
                onRequestSignupOtp = onRequestSignupOtp,
                onVerifySignupOtp = onVerifySignupOtp,
                onAuthSuccess = {
                    if (navController.currentDestination?.route == LayoverRoute.Auth.route) {
                        navController.navigate(LayoverRoute.PeopleAround.route) {
                            popUpTo(LayoverRoute.Auth.route) { inclusive = true }
                            launchSingleTop = true
                        }
                    }
                }
            )
        }

        composable(LayoverRoute.Scan.route) {
            ScanScreen(
                uiState = uiState,
                onToggleScan = {
                    onUpdateUiState(uiState.copy(isScanning = !uiState.isScanning))
                },
                onNavigateToPeople = { openWithSearch ->
                    onUpdateUiState(uiState.copy(isSearchActive = openWithSearch))
                    navController.navigate(LayoverRoute.PeopleAround.route)
                },
                onNavigateToProfile = {
                    navController.navigate(LayoverRoute.Profile.route)
                },
                onNavigateToSettings = {
                    navController.navigate(LayoverRoute.Settings.route)
                }
            )
        }

        composable(LayoverRoute.PeopleAround.route) {
            PeopleAroundScreen(
                uiState = uiState,
                initialSearchActive = uiState.isSearchActive,
                hasBlePermissionsState = hasBlePermissionsState,
                hasNotificationsEnabledState = hasNotificationsEnabledState,
                isBlePermissionPromptOpen = isBlePermissionPromptOpen,
                isNotificationPermissionPromptOpen = isNotificationPermissionPromptOpen,
                initialBleFlowDone = initialBleFlowDone,
                initialNotificationFlowDone = initialNotificationFlowDone,
                hasSetUsername = hasSetUsername,
                onRequestBlePermissions = onRequestBlePermissions,
                onRequestNotificationsPermission = onRequestNotificationsPermission,
                onConnectPeer = { peerId ->
                    if (onConnectPeerRequest != null) {
                        onConnectPeerRequest(peerId)
                        return@PeopleAroundScreen
                    }
                    val queryAliases = PeerAliasRegistry.resolveAliases(peerId) + peerId
                    val matchingPeers = uiState.nearbyPeers.filter { peer ->
                        queryAliases.any { q ->
                            peer.id.equals(q, ignoreCase = true) ||
                                peer.handle.equals(q, ignoreCase = true)
                        }
                    }
                    val targetPeer = matchingPeers.firstOrNull()
                    if (targetPeer?.status == ConnectionStatus.ACCEPTED) {
                        return@PeopleAroundScreen
                    }
                    PeerAliasRegistry.linkAliases(
                        listOfNotNull(
                            peerId,
                            targetPeer?.id,
                            targetPeer?.handle?.ifEmpty { null },
                            targetPeer?.displayName?.ifEmpty { null }
                        )
                    )
                    val expandedAliases = PeerAliasRegistry.resolveAliases(peerId) + peerId
                    val targetId = targetPeer?.id?.takeIf { it.isNotBlank() } ?: peerId
                    uiState.transport.sendConnectionRequest(targetId)
                    val updatedPeers = canonicalDeduplicatePeers(
                        uiState.nearbyPeers.map { peer ->
                            val matches = expandedAliases.any { alias ->
                                peer.id.equals(alias, ignoreCase = true) ||
                                    peer.handle.equals(alias, ignoreCase = true)
                            }
                            if (matches) peer.copy(status = ConnectionStatus.REQUESTED) else peer
                        }
                    )
                    onUpdateUiState(uiState.copy(nearbyPeers = updatedPeers))
                },
                onOpenChat = { peerId ->
                    onOpenChatPeer(peerId)
                    navController.navigate(LayoverRoute.Chat.createRoute(peerId))
                },
                onReconnectByOnlineId = { rawOnlineKey ->
                    val reconnectedPeerId = onReconnectByOnlineId(rawOnlineKey)
                    if (!reconnectedPeerId.isNullOrBlank()) {
                        onOpenChatPeer(reconnectedPeerId)
                        navController.navigate(LayoverRoute.Chat.createRoute(reconnectedPeerId))
                    }
                },
                onLookupUserByOnlineId = onLookupUserByOnlineId,
                onConnectRemoteUserByOnlineId = { remoteUser ->
                    val connectedPeerId = onConnectRemoteUserByOnlineId(remoteUser)
                    if (!connectedPeerId.isNullOrBlank()) {
                        onOpenChatPeer(connectedPeerId)
                        navController.navigate(LayoverRoute.Chat.createRoute(connectedPeerId))
                    }
                },
                onToggleBlockPeer = toggleBlockPeer,
                onToggleMutePeer = toggleMutePeer,
                onRequestPeerFullResDp = { peerId, digest ->
                    if (peerId.isNotBlank() && digest.isNotBlank()) {
                        uiState.transport.downloadPeerProfilePicture(peerId, digest)
                    }
                },
                onEnsurePeerOnlineAvatar = onEnsurePeerOnlineAvatar,
                onNavigateToProfile = {
                    navController.navigate(LayoverRoute.Profile.route)
                },
                onNavigateToSettings = {
                    navController.navigate(LayoverRoute.Settings.route)
                },
                onNavigateToLogout = {
                    navController.navigate(LayoverRoute.Logout.route)
                },
                onNavigateBack = {
                    navController.popBackStack()
                }
            )
        }

        composable(LayoverRoute.Profile.route) {
            ProfileScreen(
                uiState = uiState,
                onSaveProfile = { updatedProfile ->
                    onUpdateUiState(uiState.copy(userProfile = updatedProfile))
                },
                onNavigateBack = {
                    navController.popBackStack()
                }
            )
        }

        composable(LayoverRoute.Settings.route) {
            SettingsScreen(
                customBackgroundPath = uiState.customBackgroundPath,
                onSaveCustomBackground = onSaveCustomBackground,
                onClearCustomBackground = onClearCustomBackground,
                onNavigateBack = {
                    navController.popBackStack()
                },
                lastBackupAtMillis = uiState.lastBackupAtMillis,
                onBackUpNow = onBackUpNow,
                onNavigateToLogout = {
                    navController.navigate(LayoverRoute.Logout.route)
                }
            )
        }

        composable(LayoverRoute.Logout.route) {
            LogoutScreen(
                username = uiState.userProfile.displayName,
                onlineId = uiState.userProfile.onlineKey,
                onConfirmLogout = onLogoutCurrentUser,
                onLoggedOut = {
                    navController.navigate(LayoverRoute.Auth.route) {
                        popUpTo(0) { inclusive = true }
                        launchSingleTop = true
                    }
                },
                onNavigateBack = {
                    navController.popBackStack()
                }
            )
        }

        composable(
            route = LayoverRoute.Chat.ROUTE_PATTERN,
            arguments = listOf(navArgument("peerId") { type = NavType.StringType })
        ) { backStackEntry ->
            val peerId = backStackEntry.arguments?.getString("peerId") ?: ""
            androidx.compose.runtime.LaunchedEffect(peerId) {
                if (peerId.isNotBlank()) {
                    onOpenChatPeer(peerId)
                }
            }
            val queryAliases = PeerAliasRegistry.resolveAliases(peerId) + peerId
            val matchingPeers = uiState.nearbyPeers.filter { p ->
                queryAliases.any { q ->
                    p.id.equals(q, ignoreCase = true) ||
                            p.handle.equals(q, ignoreCase = true) ||
                            p.displayName.equals(q, ignoreCase = true)
                }
            }
            val peer = matchingPeers.firstOrNull { it.avatar.avatarBase64OrBytes?.isNotEmpty() == true }
                ?: matchingPeers.firstOrNull()
            val resolvedAvatarBytes = matchingPeers
                .firstNotNullOfOrNull { it.avatar.avatarBase64OrBytes?.takeIf { b -> b.isNotEmpty() } }

            val chatAliases = LinkedHashSet<String>().apply {
                addAll(queryAliases)
                peer?.id?.takeIf { it.isNotBlank() }?.let {
                    add(it)
                    addAll(PeerAliasRegistry.resolveAliases(it))
                }
                peer?.handle?.takeIf { it.isNotBlank() }?.let {
                    add(it)
                    addAll(PeerAliasRegistry.resolveAliases(it))
                }
                peer?.displayName?.takeIf { it.isNotBlank() }?.let { add(it) }
            }

            val messages = resolveChatMessagesForPeer(
                chatMessages = uiState.chatMessages,
                candidateAliases = chatAliases
            )

            val stableBlockCandidates = listOfNotNull(
                peerId.takeIf { it.isNotBlank() },
                peer?.id?.takeIf { it.isNotBlank() },
                peer?.handle?.takeIf { it.isNotBlank() }
            )

            val isBlocked = PeerAliasRegistry.matchesBlocklist(stableBlockCandidates, uiState.blockedPeerIds)
            val isBlockedByPeer = PeerAliasRegistry.matchesBlocklist(stableBlockCandidates, uiState.blockedByPeerIds)

            val isMuted = listOfNotNull(peerId, peer?.id, peer?.handle).any { candidate ->
                val expanded = PeerAliasRegistry.resolveStableIdentifiers(candidate).ifEmpty { setOf(candidate) }
                expanded.any { exp -> uiState.mutedPeerIds.any { it.equals(exp, ignoreCase = true) } }
            }

            val photoErrorMessage = uiState.photoErrorsByPeerId.entries
                .firstOrNull { (key, _) ->
                    chatAliases.any { alias -> key.equals(alias, ignoreCase = true) }
                }?.value

            val peerPresence = peer?.id?.let { uiState.peerPresence[it] }
                ?: uiState.peerPresence[peerId]
                ?: chatAliases.firstNotNullOfOrNull { alias ->
                    uiState.peerPresence.entries.firstOrNull { (k, _) ->
                        k.equals(alias, ignoreCase = true)
                    }?.value
                }

            ChatScreen(
                peer = peer,
                messages = messages,
                presence = peerPresence,
                isBlocked = isBlocked,
                isBlockedByPeer = isBlockedByPeer,
                isMuted = isMuted,
                photoErrorMessage = photoErrorMessage,
                onDismissPhotoError = {
                    val updatedErrors = uiState.photoErrorsByPeerId.filterKeys { key ->
                        chatAliases.none { alias -> key.equals(alias, ignoreCase = true) }
                    }
                    onUpdateUiState(uiState.copy(photoErrorsByPeerId = updatedErrors))
                },
                onSendMessage = { text, replyTo ->
                    if (isBlocked || isBlockedByPeer) return@ChatScreen
                    val sentAtMillis = System.currentTimeMillis()
                    val msgId = "msg_$sentAtMillis"
                    val newMsg = ChatMessage(
                        id = msgId,
                        senderId = "user",
                        text = text,
                        timestampLabel = formatMessageBubbleTimestamp(sentAtMillis),
                        isOutgoing = true,
                        replyToText = replyTo,
                        timestampMillis = sentAtMillis,
                        deliveryStatus = MessageDeliveryStatus.SENDING
                    )
                    val updatedMap = uiState.chatMessages.toMutableMap()
                    val baseMessages = resolveChatMessagesForPeer(updatedMap, chatAliases).toMutableList()
                    if (!baseMessages.any { it.id == newMsg.id }) {
                        baseMessages.add(newMsg)
                    }
                    val writeKeys = LinkedHashSet<String>().apply {
                        add(peerId)
                        peer?.id?.takeIf { it.isNotBlank() }?.let { add(it) }
                        peer?.handle?.takeIf { it.isNotBlank() }?.let { add(it) }
                        addAll(chatAliases)
                        updatedMap.keys.filter { existingKey ->
                            chatAliases.any { alias -> existingKey.equals(alias, ignoreCase = true) }
                        }.forEach { add(it) }
                    }
                    writeKeys.forEach { key ->
                        if (key.isNotBlank()) {
                            updatedMap[key] = baseMessages
                        }
                    }
                    onUpdateUiState(uiState.copy(chatMessages = updatedMap))
                    if (onSendChatMessage != null) {
                        onSendChatMessage(peerId, text, msgId, replyTo)
                    } else {
                        uiState.transport.sendMessage(peerId, text, msgId)
                    }
                    onPlayOutgoingChatChime(peerId)
                },
                fallbackAvatarBytes = resolvedAvatarBytes,
                onToggleBlockPeer = toggleBlockPeer,
                onToggleMutePeer = toggleMutePeer,
                onOpenPeerProfile = { targetPeerId ->
                    val routeTarget = peer?.id?.takeIf { it.isNotBlank() } ?: targetPeerId
                    if (routeTarget.isNotBlank()) {
                        navController.navigate(LayoverRoute.PeerProfile.createRoute(routeTarget))
                    }
                },
                onSendPhotoUri = { uri ->
                    if (isBlocked || isBlockedByPeer) return@ChatScreen
                    val targetPeerId = peer?.id?.takeIf { it.isNotBlank() } ?: peerId
                    uiState.transport.sendPhoto(targetPeerId, uri.toString())
                },
                onDownloadPhoto = { transferId ->
                    if (isBlocked || isBlockedByPeer) return@ChatScreen
                    val targetPeerId = peer?.id?.takeIf { it.isNotBlank() } ?: peerId
                    uiState.transport.downloadPhoto(targetPeerId, transferId)
                },
                onCancelPhotoTransfer = { transferId ->
                    uiState.transport.cancelPhotoTransfer(transferId)
                },
                onDeleteMessageForMe = { message ->
                    val targetPeerId = peer?.id?.takeIf { it.isNotBlank() } ?: peerId
                    if (uiState.transport is com.intj.layover.ble.BleProximityTransport) {
                        uiState.transport.deleteMessageForMe(targetPeerId, message.id)
                    } else {
                        val result = com.intj.layover.ble.LayoverAppRuntime.removeMessageFromHistory(
                            chatMessages = uiState.chatMessages,
                            msgId = message.id,
                            peerAliases = chatAliases
                        )
                        onUpdateUiState(uiState.copy(chatMessages = result.updatedChatMessages))
                    }
                },
                onDeleteMessageForEveryone = { message ->
                    val targetPeerId = peer?.id?.takeIf { it.isNotBlank() } ?: peerId
                    if (uiState.transport is com.intj.layover.ble.BleProximityTransport) {
                        uiState.transport.deleteMessageForEveryone(targetPeerId, message.id)
                    } else {
                        val result = com.intj.layover.ble.LayoverAppRuntime.removeMessageFromHistory(
                            chatMessages = uiState.chatMessages,
                            msgId = message.id,
                            peerAliases = chatAliases
                        )
                        onUpdateUiState(uiState.copy(chatMessages = result.updatedChatMessages))
                    }
                },
                voiceCallStatusBanner = voiceCallState.statusBanner,
                isVoiceCallOfflineBanner = voiceCallState.isPeerOfflineError,
                onDismissVoiceCallBanner = onDismissVoiceCallBanner,
                onStartVoiceCall = {
                    if (isBlocked || isBlockedByPeer) return@ChatScreen
                    val targetPeerId = peer?.id?.takeIf { it.isNotBlank() } ?: peerId
                    val targetPeerName = peer?.displayName?.takeIf { it.isNotBlank() } ?: "Layover Peer"
                    onStartVoiceCallForPeer(targetPeerId, targetPeerName, chatAliases)
                },
                onStartVideoCall = {
                    if (isBlocked || isBlockedByPeer) return@ChatScreen
                    val targetPeerId = peer?.id?.takeIf { it.isNotBlank() } ?: peerId
                    val targetPeerName = peer?.displayName?.takeIf { it.isNotBlank() } ?: "Layover Peer"
                    onStartVideoCallForPeer(targetPeerId, targetPeerName, chatAliases)
                },
                onNavigateBack = {
                    navController.popBackStack()
                }
            )
        }

        composable(LayoverRoute.IncomingCall.route) {
            IncomingCallScreen(
                callState = voiceCallState,
                onAnswerCall = onAnswerIncomingCall,
                onDeclineCall = onDeclineIncomingCall
            )
        }

        composable(
            route = LayoverRoute.PeerProfile.ROUTE_PATTERN,
            arguments = listOf(navArgument("peerId") { type = NavType.StringType })
        ) { backStackEntry ->
            val targetPeerId = backStackEntry.arguments?.getString("peerId") ?: ""
            val queryAliases = PeerAliasRegistry.resolveAliases(targetPeerId) + targetPeerId
            val matchingTargetPeers = uiState.nearbyPeers.filter { p ->
                queryAliases.any { q ->
                    p.id.equals(q, ignoreCase = true) ||
                            p.handle.equals(q, ignoreCase = true) ||
                            p.displayName.equals(q, ignoreCase = true)
                }
            }
            val targetPeer = matchingTargetPeers.firstOrNull { it.avatar.avatarBase64OrBytes?.isNotEmpty() == true }
                ?: matchingTargetPeers.firstOrNull()
            val targetAvatarBytes = matchingTargetPeers
                .firstNotNullOfOrNull { it.avatar.avatarBase64OrBytes?.takeIf { b -> b.isNotEmpty() } }
            val resolvedPeerAge: Int? = matchingTargetPeers
                .firstNotNullOfOrNull { it.age?.takeIf { ageVal -> ageVal > 0 } }
            val resolvedPeerGender = matchingTargetPeers
                .firstNotNullOfOrNull { it.gender }

            val peerProfileStableIds = listOfNotNull(
                targetPeerId.takeIf { it.isNotBlank() },
                targetPeer?.id?.takeIf { it.isNotBlank() },
                targetPeer?.handle?.takeIf { it.isNotBlank() }
            )
            val peerProfileAliases = remember(targetPeerId, targetPeer?.id, targetPeer?.handle) {
                (PeerAliasRegistry.resolveStableIdentifiers(peerProfileStableIds) + peerProfileStableIds)
                    .filter { it.isNotBlank() }
                    .toSet()
            }
            val resolvedPeerOnlineKey = matchingTargetPeers
                .firstNotNullOfOrNull { it.onlineKey?.takeIf { key -> key.isNotBlank() } }
                ?: peerOnlineKeyResolver(peerProfileAliases + listOfNotNull(targetPeer?.displayName))
            val enrichedTargetPeer = targetPeer?.copy(
                age = targetPeer.age ?: resolvedPeerAge,
                gender = targetPeer.gender ?: resolvedPeerGender,
                onlineKey = targetPeer.onlineKey ?: resolvedPeerOnlineKey
            )
            val peerBlocked = PeerAliasRegistry.matchesBlocklist(peerProfileStableIds, uiState.blockedPeerIds)
            val peerBlockedByPeer = PeerAliasRegistry.matchesBlocklist(peerProfileStableIds, uiState.blockedByPeerIds)

            val peerProfileContext = LocalContext.current
            val resolvedTargetId = targetPeer?.id?.takeIf { it.isNotBlank() } ?: targetPeerId
            val currentAvatarDigest = remember(targetAvatarBytes) {
                com.intj.layover.wifi.PeerDpCacheStore.computeAvatarDigest(targetAvatarBytes)
            }
            val dpDownloadState = remember(uiState.peerDpDownloadsByKey, peerProfileAliases, currentAvatarDigest) {
                if (currentAvatarDigest.isNullOrBlank()) {
                    null
                } else {
                    peerProfileAliases.firstNotNullOfOrNull { alias ->
                        uiState.peerDpDownloadsByKey["${alias.lowercase()}|$currentAvatarDigest"]
                    }
                }
            }
            val cachedFullResDpPath = remember(peerProfileAliases, currentAvatarDigest, dpDownloadState?.localFilePath) {
                if (currentAvatarDigest.isNullOrBlank()) {
                    null
                } else {
                    com.intj.layover.wifi.PeerDpCacheStore(peerProfileContext)
                        .getCachedPeerDpFile(peerProfileAliases, currentAvatarDigest)
                        ?.absolutePath
                }
            }

            com.intj.layover.ui.screens.PeerProfileScreen(
                peer = enrichedTargetPeer,
                peerIdFallback = targetPeerId,
                age = resolvedPeerAge,
                fallbackAvatarBytes = targetAvatarBytes,
                isBlocked = peerBlocked,
                isBlockedByPeer = peerBlockedByPeer,
                avatarDigest = currentAvatarDigest,
                dpDownloadState = dpDownloadState,
                cachedFullResDpPath = cachedFullResDpPath,
                onRequestFullResDp = { digest ->
                    if (resolvedTargetId.isNotBlank() && digest.isNotBlank()) {
                        uiState.transport.downloadPeerProfilePicture(resolvedTargetId, digest)
                    }
                },
                onEnsurePeerOnlineAvatar = onEnsurePeerOnlineAvatar,
                onNavigateBack = {
                    navController.popBackStack()
                }
            )
        }
        }
    }
}