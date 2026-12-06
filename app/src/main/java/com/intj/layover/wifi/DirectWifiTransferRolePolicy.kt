package com.intj.layover.wifi

/**
 * Outcome when the sender fails to start `LocalOnlyHotspot` before serving a transfer.
 */
enum class SenderHotspotStartFailureAction {
    /**
     * Regular interactive chat photo (`ph_*`): notify receiver via `WIFI_AP_FALLBACK` so the
     * receiver can optionally host a 1-on-1 fallback AP.
     */
    SEND_WIFI_AP_FALLBACK,

    /**
     * Passive on-demand DP request (`dp_*`): NEVER send `WIFI_AP_FALLBACK` (which would cause
     * the passive DP owner to connect as a `WifiNetworkSpecifier` client and show an unsolicited
     * system Wi-Fi prompt). Fail the full-res upgrade cleanly via `PHOTO_TRANSFER_DONE(success=false)`.
     */
    FAIL_CLEANLY_WITHOUT_FALLBACK
}

/**
 * Outcome when a sender receives `WIFI_AP_READY(isReceiverFallbackHost = true)` asking it to
 * connect to the receiver's hotspot via `WifiNetworkSpecifier`.
 */
enum class ReverseWifiClientPushDecision {
    ALLOW_CLIENT_PUSH,
    REJECT_PASSIVE_DP_NO_POPUP
}

/**
 * Pure, testable role policy ensuring a passive DP owner (`dp_*`) never initiates a
 * `WifiNetworkSpecifier` client connection (which shows an unsolicited system Wi-Fi popup).
 *
 * Regular interactive chat photo transfers (`ph_*`) retain 1-on-1 role-inversion fallback.
 */
object DirectWifiTransferRolePolicy {

    fun isDpTransferId(transferId: String): Boolean =
        transferId.startsWith("dp_", ignoreCase = true)

    fun resolveSenderHotspotStartFailureAction(transferId: String): SenderHotspotStartFailureAction {
        return if (isDpTransferId(transferId)) {
            SenderHotspotStartFailureAction.FAIL_CLEANLY_WITHOUT_FALLBACK
        } else {
            SenderHotspotStartFailureAction.SEND_WIFI_AP_FALLBACK
        }
    }

    fun resolveReverseWifiClientPushDecision(transferId: String): ReverseWifiClientPushDecision {
        return if (isDpTransferId(transferId)) {
            ReverseWifiClientPushDecision.REJECT_PASSIVE_DP_NO_POPUP
        } else {
            ReverseWifiClientPushDecision.ALLOW_CLIENT_PUSH
        }
    }

    fun allowReceiverRoleInversionFallback(transferId: String): Boolean =
        !isDpTransferId(transferId)
}
