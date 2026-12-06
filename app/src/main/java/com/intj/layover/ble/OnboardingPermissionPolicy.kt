package com.intj.layover.ble

/**
 * Action to take when the user taps the pinned Nearby/BLE permission recovery card.
 */
enum class BleRecoveryAction {
    NONE,
    REQUEST_RUNTIME_PERMISSIONS,
    OPEN_APP_SETTINGS
}

/**
 * Action to take when the user taps the pinned Notifications permission recovery card.
 */
enum class NotificationRecoveryAction {
    NONE,
    REQUEST_RUNTIME_PERMISSION,
    OPEN_NOTIFICATION_SETTINGS
}

/**
 * Visibility state for the top-of-list pinned permission recovery cards on PeopleAroundScreen.
 */
data class PinnedPermissionCardsState(
    val showBleCard: Boolean,
    val showNotificationsCard: Boolean
)

/**
 * Pure, testable policy governing:
 * 1. First-launch onboarding order: `OneTimeUsernameDialog` (user registration) appears FIRST
 *    before any runtime permission prompts are launched.
 * 2. Post-registration permission prompt sequence: once `hasSetUsername == true`, launch the
 *    initial Nearby/BLE (+ `NEARBY_WIFI_DEVICES` on API 33+) prompt once, followed by
 *    `POST_NOTIFICATIONS` on Android 13+, without looping if denied.
 * 3. Top-of-list pinned recovery cards on `PeopleAroundScreen` for Nearby/BLE and Notifications.
 * 4. Tap behavior for the pinned Nearby/BLE and Notifications permission recovery cards.
 */
object OnboardingPermissionPolicy {

    const val BLE_PERMISSION_CARD_MESSAGE =
        "The app needs Nearby Devices permission to discover devices and send and receive media."

    // Exact copy required for the pinned notifications permission recovery card.
    const val NOTIFICATIONS_PERMISSION_CARD_MESSAGE =
        "Notifications Permissions are required to recieve alerts"

    private const val API_LEVEL_TIRAMISU = 33

    /**
     * Returns `true` when user registration (`OneTimeUsernameDialog`) should be displayed FIRST:
     * - The splash screen is dismissed (`!isOnSplash`),
     * - Username setup has not yet been completed (`!hasSetUsername`),
     * - No voice/video call UI is active (`isCallIdle`).
     */
    fun shouldShowOneTimeUsernameDialog(
        isOnSplash: Boolean,
        hasSetUsername: Boolean,
        isCallIdle: Boolean
    ): Boolean {
        return !isOnSplash && !hasSetUsername && isCallIdle
    }

    /**
     * Determines whether the initial Nearby/BLE (+ `NEARBY_WIFI_DEVICES` on API 33+) runtime
     * permission prompt should be launched once AFTER user registration completes (`hasSetUsername == true`).
     */
    fun shouldLaunchInitialNearbyPermissionPrompt(
        isOnSplash: Boolean,
        hasSetUsername: Boolean,
        initialBleFlowDone: Boolean,
        blePromptLaunchedInSession: Boolean,
        isBlePromptVisible: Boolean,
        hasAllNearbyPermissions: Boolean
    ): Boolean {
        if (isOnSplash || !hasSetUsername) return false
        if (initialBleFlowDone || blePromptLaunchedInSession || isBlePromptVisible) return false
        return !hasAllNearbyPermissions
    }

    /**
     * Determines whether the initial Notifications permission prompt should be launched next:
     * - Never launched while `hasSetUsername == false` or `isOnSplash == true`.
     * - Launches once on Android 13+ immediately after the post-registration Nearby/BLE prompt settles.
     */
    fun shouldLaunchInitialNotificationPrompt(
        sdkInt: Int,
        isOnSplash: Boolean = false,
        hasSetUsername: Boolean,
        initialBleFlowDone: Boolean,
        isBlePromptVisible: Boolean,
        initialNotificationFlowDone: Boolean,
        notificationPromptLaunchedInSession: Boolean,
        hasNotificationsEnabled: Boolean
    ): Boolean {
        if (sdkInt < API_LEVEL_TIRAMISU) return false
        if (isOnSplash || !hasSetUsername) return false
        if (!initialBleFlowDone || isBlePromptVisible) return false
        if (initialNotificationFlowDone || notificationPromptLaunchedInSession) return false
        return !hasNotificationsEnabled
    }

    /**
     * Resolves which permission recovery cards should be pinned at the top of `PeopleAroundScreen`:
     * - Never shown before user registration completes (`!hasSetUsername`).
     * - Pin both cards if both Nearby/BLE and Notifications are disabled/missing.
     * - Pin only the missing/disabled card if only one is unavailable.
     * - Show neither when both are enabled/granted.
     * - Hide a card while its own system prompt is actively open or before its initial flow settles.
     */
    fun resolvePinnedPermissionCards(
        hasBlePermissions: Boolean,
        hasNotificationsEnabled: Boolean,
        isBlePromptOpen: Boolean,
        isNotificationPromptOpen: Boolean,
        initialBleFlowDone: Boolean,
        initialNotificationFlowDone: Boolean,
        bleDeniedOrDismissed: Boolean = false,
        notificationsDeniedOrDismissed: Boolean = false,
        hasSetUsername: Boolean = true
    ): PinnedPermissionCardsState {
        if (!hasSetUsername) {
            return PinnedPermissionCardsState(showBleCard = false, showNotificationsCard = false)
        }
        val showBle = !hasBlePermissions &&
            !isBlePromptOpen &&
            (initialBleFlowDone || bleDeniedOrDismissed)
        val showNotifications = !hasNotificationsEnabled &&
            !isNotificationPromptOpen &&
            (initialNotificationFlowDone || notificationsDeniedOrDismissed)
        return PinnedPermissionCardsState(
            showBleCard = showBle,
            showNotificationsCard = showNotifications
        )
    }

    /**
     * Determines what happens when the user taps the pinned Nearby/BLE permission recovery card:
     * - If all required Nearby/BLE permissions are already granted, returns [BleRecoveryAction.NONE].
     * - Requests the missing runtime permissions (`BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`,
     *   `BLUETOOTH_CONNECT` on Android 12+) first whenever they have not been requested before OR
     *   Android indicates a rationale can be shown (`shouldShowAnyRationale == true`).
     * - Falls back to [BleRecoveryAction.OPEN_APP_SETTINGS] only after denial when
     *   `shouldShowAnyRationale == false` (permanently denied).
     */
    fun resolveBleRecoveryTapAction(
        hasAllBlePermissions: Boolean,
        alreadyRequestedRuntimePermissions: Boolean,
        shouldShowAnyRationale: Boolean
    ): BleRecoveryAction {
        if (hasAllBlePermissions) {
            return BleRecoveryAction.NONE
        }
        if (!alreadyRequestedRuntimePermissions || shouldShowAnyRationale) {
            return BleRecoveryAction.REQUEST_RUNTIME_PERMISSIONS
        }
        return BleRecoveryAction.OPEN_APP_SETTINGS
    }

    /**
     * Determines what happens when the user taps the pinned Notifications recovery card:
     * - If notifications are already enabled, no action is needed.
     * - On Android 13+ (API 33+) when `POST_NOTIFICATIONS` is not granted and the system can still
     *   display the runtime prompt (either never requested before or rationale is available),
     *   request `POST_NOTIFICATIONS`.
     * - Otherwise (permanently denied on API 33+, disabled in system settings, or API < 33),
     *   open system notification/app settings.
     */
    fun resolveNotificationRecoveryTapAction(
        sdkInt: Int,
        hasPostNotificationsPermission: Boolean,
        areNotificationsEnabled: Boolean,
        alreadyRequestedRuntimePermission: Boolean,
        shouldShowRationale: Boolean
    ): NotificationRecoveryAction {
        if (hasPostNotificationsPermission && areNotificationsEnabled) {
            return NotificationRecoveryAction.NONE
        }
        if (sdkInt >= API_LEVEL_TIRAMISU &&
            !hasPostNotificationsPermission &&
            (!alreadyRequestedRuntimePermission || shouldShowRationale)
        ) {
            return NotificationRecoveryAction.REQUEST_RUNTIME_PERMISSION
        }
        return NotificationRecoveryAction.OPEN_NOTIFICATION_SETTINGS
    }
}
