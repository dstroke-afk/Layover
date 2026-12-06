package com.intj.layover

import android.Manifest
import com.intj.layover.ble.BlePermissionHelper
import com.intj.layover.ble.BleRecoveryAction
import com.intj.layover.ble.NotificationRecoveryAction
import com.intj.layover.ble.OnboardingPermissionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingAndPermissionCardsTest {

    @Test
    fun oneTimeUsernameDialog_showsFirstBeforeAnyPermissionPrompts_andHidesOnceRegistered() {
        // 1. Blocked while on splash
        assertFalse(
            OnboardingPermissionPolicy.shouldShowOneTimeUsernameDialog(
                isOnSplash = true,
                hasSetUsername = false,
                isCallIdle = true
            )
        )

        // 2. Shown immediately after splash when usernameSet == false (BEFORE any permission dialogs)
        assertTrue(
            OnboardingPermissionPolicy.shouldShowOneTimeUsernameDialog(
                isOnSplash = false,
                hasSetUsername = false,
                isCallIdle = true
            )
        )

        // 3. Never shown once username is already set or while a call is active
        assertFalse(
            OnboardingPermissionPolicy.shouldShowOneTimeUsernameDialog(
                isOnSplash = false,
                hasSetUsername = true,
                isCallIdle = true
            )
        )
        assertFalse(
            OnboardingPermissionPolicy.shouldShowOneTimeUsernameDialog(
                isOnSplash = false,
                hasSetUsername = false,
                isCallIdle = false
            )
        )
    }

    @Test
    fun initialPermissionPrompts_areGatedUntilAfterUserRegistrationCompletes() {
        // While usernameSet == false: NEITHER Nearby/BLE NOR Notifications prompts may launch,
        // and pinned recovery cards stay hidden behind registration.
        assertFalse(
            OnboardingPermissionPolicy.shouldLaunchInitialNearbyPermissionPrompt(
                isOnSplash = false,
                hasSetUsername = false,
                initialBleFlowDone = false,
                blePromptLaunchedInSession = false,
                isBlePromptVisible = false,
                hasAllNearbyPermissions = false
            )
        )
        assertFalse(
            OnboardingPermissionPolicy.shouldLaunchInitialNotificationPrompt(
                sdkInt = 33,
                isOnSplash = false,
                hasSetUsername = false,
                initialBleFlowDone = true,
                isBlePromptVisible = false,
                initialNotificationFlowDone = false,
                notificationPromptLaunchedInSession = false,
                hasNotificationsEnabled = false
            )
        )
        val cardsBeforeRegistration = OnboardingPermissionPolicy.resolvePinnedPermissionCards(
            hasBlePermissions = false,
            hasNotificationsEnabled = false,
            isBlePromptOpen = false,
            isNotificationPromptOpen = false,
            initialBleFlowDone = true,
            initialNotificationFlowDone = true,
            hasSetUsername = false
        )
        assertFalse(cardsBeforeRegistration.showBleCard)
        assertFalse(cardsBeforeRegistration.showNotificationsCard)

        // Immediately after registration completes (hasSetUsername == true): launch Nearby/BLE once
        assertTrue(
            OnboardingPermissionPolicy.shouldLaunchInitialNearbyPermissionPrompt(
                isOnSplash = false,
                hasSetUsername = true,
                initialBleFlowDone = false,
                blePromptLaunchedInSession = false,
                isBlePromptVisible = false,
                hasAllNearbyPermissions = false
            )
        )

        // Never launch Nearby prompt on splash, while already open, if already launched, or if already done/granted
        assertFalse(
            OnboardingPermissionPolicy.shouldLaunchInitialNearbyPermissionPrompt(
                isOnSplash = true,
                hasSetUsername = true,
                initialBleFlowDone = false,
                blePromptLaunchedInSession = false,
                isBlePromptVisible = false,
                hasAllNearbyPermissions = false
            )
        )
        assertFalse(
            OnboardingPermissionPolicy.shouldLaunchInitialNearbyPermissionPrompt(
                isOnSplash = false,
                hasSetUsername = true,
                initialBleFlowDone = true,
                blePromptLaunchedInSession = false,
                isBlePromptVisible = false,
                hasAllNearbyPermissions = false
            )
        )
        assertFalse(
            OnboardingPermissionPolicy.shouldLaunchInitialNearbyPermissionPrompt(
                isOnSplash = false,
                hasSetUsername = true,
                initialBleFlowDone = false,
                blePromptLaunchedInSession = true,
                isBlePromptVisible = false,
                hasAllNearbyPermissions = false
            )
        )
        assertFalse(
            OnboardingPermissionPolicy.shouldLaunchInitialNearbyPermissionPrompt(
                isOnSplash = false,
                hasSetUsername = true,
                initialBleFlowDone = false,
                blePromptLaunchedInSession = false,
                isBlePromptVisible = false,
                hasAllNearbyPermissions = true
            )
        )

        // Notifications prompt waits until BOTH registration AND Nearby/BLE prompt settle on Android 13+
        assertFalse(
            OnboardingPermissionPolicy.shouldLaunchInitialNotificationPrompt(
                sdkInt = 33,
                isOnSplash = false,
                hasSetUsername = true,
                initialBleFlowDone = false,
                isBlePromptVisible = true,
                initialNotificationFlowDone = false,
                notificationPromptLaunchedInSession = false,
                hasNotificationsEnabled = false
            )
        )
        assertTrue(
            OnboardingPermissionPolicy.shouldLaunchInitialNotificationPrompt(
                sdkInt = 33,
                isOnSplash = false,
                hasSetUsername = true,
                initialBleFlowDone = true,
                isBlePromptVisible = false,
                initialNotificationFlowDone = false,
                notificationPromptLaunchedInSession = false,
                hasNotificationsEnabled = false
            )
        )
        assertTrue(
            OnboardingPermissionPolicy.shouldLaunchInitialNotificationPrompt(
                sdkInt = 36,
                isOnSplash = false,
                hasSetUsername = true,
                initialBleFlowDone = true,
                isBlePromptVisible = false,
                initialNotificationFlowDone = false,
                notificationPromptLaunchedInSession = false,
                hasNotificationsEnabled = false
            )
        )

        // Never launch Notifications prompt on Android < 13, after already launched/settled, or when already enabled
        assertFalse(
            OnboardingPermissionPolicy.shouldLaunchInitialNotificationPrompt(
                sdkInt = 32,
                isOnSplash = false,
                hasSetUsername = true,
                initialBleFlowDone = true,
                isBlePromptVisible = false,
                initialNotificationFlowDone = false,
                notificationPromptLaunchedInSession = false,
                hasNotificationsEnabled = false
            )
        )
        assertFalse(
            OnboardingPermissionPolicy.shouldLaunchInitialNotificationPrompt(
                sdkInt = 33,
                isOnSplash = false,
                hasSetUsername = true,
                initialBleFlowDone = true,
                isBlePromptVisible = false,
                initialNotificationFlowDone = true,
                notificationPromptLaunchedInSession = false,
                hasNotificationsEnabled = false
            )
        )
        assertFalse(
            OnboardingPermissionPolicy.shouldLaunchInitialNotificationPrompt(
                sdkInt = 33,
                isOnSplash = false,
                hasSetUsername = true,
                initialBleFlowDone = true,
                isBlePromptVisible = false,
                initialNotificationFlowDone = false,
                notificationPromptLaunchedInSession = true,
                hasNotificationsEnabled = false
            )
        )
        assertFalse(
            OnboardingPermissionPolicy.shouldLaunchInitialNotificationPrompt(
                sdkInt = 33,
                isOnSplash = false,
                hasSetUsername = true,
                initialBleFlowDone = true,
                isBlePromptVisible = false,
                initialNotificationFlowDone = false,
                notificationPromptLaunchedInSession = false,
                hasNotificationsEnabled = true
            )
        )
    }

    @Test
    fun pinnedPermissionCards_followExactPinningMatrix_andDisappearWhenGranted() {
        assertEquals(
            "Notifications Permissions are required to recieve alerts",
            OnboardingPermissionPolicy.NOTIFICATIONS_PERMISSION_CARD_MESSAGE
        )

        // Both missing -> pin both cards
        val bothMissing = OnboardingPermissionPolicy.resolvePinnedPermissionCards(
            hasBlePermissions = false,
            hasNotificationsEnabled = false,
            isBlePromptOpen = false,
            isNotificationPromptOpen = false,
            initialBleFlowDone = true,
            initialNotificationFlowDone = true
        )
        assertTrue(bothMissing.showBleCard)
        assertTrue(bothMissing.showNotificationsCard)

        // Only BLE missing -> pin only BLE card
        val onlyBleMissing = OnboardingPermissionPolicy.resolvePinnedPermissionCards(
            hasBlePermissions = false,
            hasNotificationsEnabled = true,
            isBlePromptOpen = false,
            isNotificationPromptOpen = false,
            initialBleFlowDone = true,
            initialNotificationFlowDone = true
        )
        assertTrue(onlyBleMissing.showBleCard)
        assertFalse(onlyBleMissing.showNotificationsCard)

        // Only Notifications missing -> pin only Notifications card
        val onlyNotifMissing = OnboardingPermissionPolicy.resolvePinnedPermissionCards(
            hasBlePermissions = true,
            hasNotificationsEnabled = false,
            isBlePromptOpen = false,
            isNotificationPromptOpen = false,
            initialBleFlowDone = true,
            initialNotificationFlowDone = true
        )
        assertFalse(onlyNotifMissing.showBleCard)
        assertTrue(onlyNotifMissing.showNotificationsCard)

        // Both granted/enabled -> show neither card
        val bothEnabled = OnboardingPermissionPolicy.resolvePinnedPermissionCards(
            hasBlePermissions = true,
            hasNotificationsEnabled = true,
            isBlePromptOpen = false,
            isNotificationPromptOpen = false,
            initialBleFlowDone = true,
            initialNotificationFlowDone = true
        )
        assertFalse(bothEnabled.showBleCard)
        assertFalse(bothEnabled.showNotificationsCard)

        // Hidden while respective system prompt is open
        val whilePromptsOpen = OnboardingPermissionPolicy.resolvePinnedPermissionCards(
            hasBlePermissions = false,
            hasNotificationsEnabled = false,
            isBlePromptOpen = true,
            isNotificationPromptOpen = true,
            initialBleFlowDone = true,
            initialNotificationFlowDone = true
        )
        assertFalse(whilePromptsOpen.showBleCard)
        assertFalse(whilePromptsOpen.showNotificationsCard)
    }

    @Test
    fun notificationsCardTap_requestsRuntimeOnAndroid13Plus_orOpensSettingsWhenPermanentlyDeniedOrDisabled() {
        // Android 13+: first denial with rationale -> request runtime POST_NOTIFICATIONS
        assertEquals(
            NotificationRecoveryAction.REQUEST_RUNTIME_PERMISSION,
            OnboardingPermissionPolicy.resolveNotificationRecoveryTapAction(
                sdkInt = 33,
                hasPostNotificationsPermission = false,
                areNotificationsEnabled = false,
                alreadyRequestedRuntimePermission = true,
                shouldShowRationale = true
            )
        )

        // Android 13+: never requested before -> request runtime POST_NOTIFICATIONS
        assertEquals(
            NotificationRecoveryAction.REQUEST_RUNTIME_PERMISSION,
            OnboardingPermissionPolicy.resolveNotificationRecoveryTapAction(
                sdkInt = 36,
                hasPostNotificationsPermission = false,
                areNotificationsEnabled = false,
                alreadyRequestedRuntimePermission = false,
                shouldShowRationale = false
            )
        )

        // Android 13+: permanently denied (already requested + rationale=false) -> open settings
        assertEquals(
            NotificationRecoveryAction.OPEN_NOTIFICATION_SETTINGS,
            OnboardingPermissionPolicy.resolveNotificationRecoveryTapAction(
                sdkInt = 33,
                hasPostNotificationsPermission = false,
                areNotificationsEnabled = false,
                alreadyRequestedRuntimePermission = true,
                shouldShowRationale = false
            )
        )

        // Android 13+: permission granted but notifications disabled in settings -> open settings
        assertEquals(
            NotificationRecoveryAction.OPEN_NOTIFICATION_SETTINGS,
            OnboardingPermissionPolicy.resolveNotificationRecoveryTapAction(
                sdkInt = 34,
                hasPostNotificationsPermission = true,
                areNotificationsEnabled = false,
                alreadyRequestedRuntimePermission = true,
                shouldShowRationale = false
            )
        )

        // Android < 13: disabled in settings -> open settings
        assertEquals(
            NotificationRecoveryAction.OPEN_NOTIFICATION_SETTINGS,
            OnboardingPermissionPolicy.resolveNotificationRecoveryTapAction(
                sdkInt = 31,
                hasPostNotificationsPermission = true,
                areNotificationsEnabled = false,
                alreadyRequestedRuntimePermission = false,
                shouldShowRationale = false
            )
        )

        // Already enabled -> NONE
        assertEquals(
            NotificationRecoveryAction.NONE,
            OnboardingPermissionPolicy.resolveNotificationRecoveryTapAction(
                sdkInt = 33,
                hasPostNotificationsPermission = true,
                areNotificationsEnabled = true,
                alreadyRequestedRuntimePermission = true,
                shouldShowRationale = false
            )
        )
    }

    @Test
    fun bleCardTap_requestsRuntimePermissionsFirst_andFallsBackToAppSettingsWhenPermanentlyDenied() {
        // Never requested before -> request runtime Nearby/BLE permissions
        assertEquals(
            BleRecoveryAction.REQUEST_RUNTIME_PERMISSIONS,
            OnboardingPermissionPolicy.resolveBleRecoveryTapAction(
                hasAllBlePermissions = false,
                alreadyRequestedRuntimePermissions = false,
                shouldShowAnyRationale = false
            )
        )

        // Denied once (rationale=true) -> show runtime permission popup first
        assertEquals(
            BleRecoveryAction.REQUEST_RUNTIME_PERMISSIONS,
            OnboardingPermissionPolicy.resolveBleRecoveryTapAction(
                hasAllBlePermissions = false,
                alreadyRequestedRuntimePermissions = true,
                shouldShowAnyRationale = true
            )
        )

        // Permanently denied (already requested + rationale=false) -> fall back to App Settings
        assertEquals(
            BleRecoveryAction.OPEN_APP_SETTINGS,
            OnboardingPermissionPolicy.resolveBleRecoveryTapAction(
                hasAllBlePermissions = false,
                alreadyRequestedRuntimePermissions = true,
                shouldShowAnyRationale = false
            )
        )

        // Already granted -> NONE
        assertEquals(
            BleRecoveryAction.NONE,
            OnboardingPermissionPolicy.resolveBleRecoveryTapAction(
                hasAllBlePermissions = true,
                alreadyRequestedRuntimePermissions = true,
                shouldShowAnyRationale = false
            )
        )
    }

    @Test
    fun nearbyPermissionRecoveryList_includesNearbyWifiDevicesOnApi33Plus_andCardStaysPinnedUntilGranted() {
        // Android 13 (API 33) and Android 16 (API 36): must include NEARBY_WIFI_DEVICES alongside BLE perms
        for (sdk in listOf(33, 34, 35, 36)) {
            val perms = BlePermissionHelper.getNearbyRecoveryPermissionsForSdk(sdk).toSet()
            assertEquals(
                setOf(
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.NEARBY_WIFI_DEVICES
                ),
                perms
            )
        }

        // Android 12 (API 31-32): BLE runtime permissions without NEARBY_WIFI_DEVICES
        for (sdk in listOf(31, 32)) {
            val perms = BlePermissionHelper.getNearbyRecoveryPermissionsForSdk(sdk).toSet()
            assertEquals(
                setOf(
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_CONNECT
                ),
                perms
            )
        }

        // Android 11 and below (API <= 30): fine location
        assertEquals(
            setOf(Manifest.permission.ACCESS_FINE_LOCATION),
            BlePermissionHelper.getNearbyRecoveryPermissionsForSdk(30).toSet()
        )

        // While NEARBY_WIFI_DEVICES is missing on API 33+, hasAllNearbyRecoveryPermissions is false
        // -> BlePermissionRecoveryCard stays pinned until granted, then dismisses immediately.
        val missingWifiOnly = OnboardingPermissionPolicy.resolvePinnedPermissionCards(
            hasBlePermissions = false,
            hasNotificationsEnabled = true,
            isBlePromptOpen = false,
            isNotificationPromptOpen = false,
            initialBleFlowDone = true,
            initialNotificationFlowDone = true
        )
        assertTrue(missingWifiOnly.showBleCard)
        assertFalse(missingWifiOnly.showNotificationsCard)

        val allNearbyGranted = OnboardingPermissionPolicy.resolvePinnedPermissionCards(
            hasBlePermissions = true,
            hasNotificationsEnabled = true,
            isBlePromptOpen = false,
            isNotificationPromptOpen = false,
            initialBleFlowDone = true,
            initialNotificationFlowDone = true
        )
        assertFalse(allNearbyGranted.showBleCard)
        assertFalse(allNearbyGranted.showNotificationsCard)
    }
}
