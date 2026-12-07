package com.intj.layover.wifi

enum class PhotoTransportRoute {
    ONLINE_RELAY,
    LOCAL_HOTSPOT_FALLBACK
}

/**
 * Pure, deterministic online-first-then-LocalOnlyHotspot transport policy for Layover photo transfers.
 *
 * Photos always try the encrypted HTTP relay + E2EE `SignalingWS` frame first when the local device
 * has an active auth session, signaling connection, and target peer Online ID. Only when offline,
 * when the relay upload fails, or when the peer is `PEER_OFFLINE` on signaling does Layover fall
 * back to the existing `LocalOnlyHotspot` + BLE photo transfer pipeline.
 */
object OnlinePhotoTransferPolicy {
    fun selectInitialPhotoRoute(
        hasAuthToken: Boolean,
        hasPeerOnlineKey: Boolean,
        isSignalingRegistered: Boolean,
        isPeerKnownOffline: Boolean = false
    ): PhotoTransportRoute {
        return if (hasAuthToken && hasPeerOnlineKey && isSignalingRegistered && !isPeerKnownOffline) {
            PhotoTransportRoute.ONLINE_RELAY
        } else {
            PhotoTransportRoute.LOCAL_HOTSPOT_FALLBACK
        }
    }

    fun shouldFallbackToLocalHotspot(
        uploadSucceeded: Boolean,
        signalingFrameSent: Boolean,
        peerReportedOffline: Boolean
    ): Boolean {
        return !uploadSucceeded || !signalingFrameSent || peerReportedOffline
    }
}
