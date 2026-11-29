package com.intj.layover.calling

import com.intj.layover.BuildConfig
import org.webrtc.PeerConnection

/**
 * Pure JVM-testable descriptor for a STUN or TURN ICE server entry.
 */
data class IceServerSpec(
    val uri: String,
    val username: String? = null,
    val password: String? = null
) {
    val isTurn: Boolean
        get() = uri.startsWith("turn:", ignoreCase = true) || uri.startsWith("turns:", ignoreCase = true)
}

/**
 * Builds the configured STUN + Metered Open Relay TURN ICE server list from [BuildConfig]
 * (populated from Git-ignored `local.properties`).
 */
object WebRtcIceConfig {

    fun buildIceServerSpecs(
        stunUrl: String = BuildConfig.LAYOVER_STUN_URL,
        turnUdpUrl: String = BuildConfig.LAYOVER_TURN_UDP_URL,
        turnTcpUrl: String = BuildConfig.LAYOVER_TURN_TCP_URL,
        turnUsername: String = BuildConfig.LAYOVER_TURN_USERNAME,
        turnPassword: String = BuildConfig.LAYOVER_TURN_PASSWORD
    ): List<IceServerSpec> {
        val result = ArrayList<IceServerSpec>(3)
        val cleanStun = stunUrl.trim()
        if (cleanStun.isNotEmpty()) {
            result.add(IceServerSpec(uri = cleanStun))
        }

        val cleanUser = turnUsername.trim()
        val cleanPass = turnPassword.trim()
        if (cleanUser.isNotEmpty() && cleanPass.isNotEmpty()) {
            val cleanTurnUdp = turnUdpUrl.trim()
            if (cleanTurnUdp.isNotEmpty()) {
                result.add(
                    IceServerSpec(
                        uri = cleanTurnUdp,
                        username = cleanUser,
                        password = cleanPass
                    )
                )
            }
            val cleanTurnTcp = turnTcpUrl.trim()
            if (cleanTurnTcp.isNotEmpty()) {
                result.add(
                    IceServerSpec(
                        uri = cleanTurnTcp,
                        username = cleanUser,
                        password = cleanPass
                    )
                )
            }
        }
        return result
    }

    fun toWebRtcIceServers(specs: List<IceServerSpec> = buildIceServerSpecs()): List<PeerConnection.IceServer> {
        return specs.map { spec ->
            val builder = PeerConnection.IceServer.builder(spec.uri)
            if (!spec.username.isNullOrBlank() && !spec.password.isNullOrBlank()) {
                builder.setUsername(spec.username).setPassword(spec.password)
            }
            builder.createIceServer()
        }
    }
}

/**
 * Pure thread-safe buffer for trickle ICE candidates arriving before `setRemoteDescription`
 * finishes on a WebRTC `PeerConnection`.
 */
data class RemoteIceCandidateData(
    val sdpMid: String?,
    val sdpMLineIndex: Int,
    val candidate: String
)

class IceCandidateBuffer {
    private val lock = Any()
    private val pending = ArrayDeque<RemoteIceCandidateData>()
    private var remoteDescriptionReady = false

    fun enqueueOrDeliver(
        candidate: RemoteIceCandidateData,
        onDeliver: (RemoteIceCandidateData) -> Unit
    ) {
        val shouldDeliverNow = synchronized(lock) {
            if (remoteDescriptionReady) {
                true
            } else {
                pending.addLast(candidate)
                false
            }
        }
        if (shouldDeliverNow) {
            onDeliver(candidate)
        }
    }

    fun markRemoteDescriptionReadyAndDrain(onDeliver: (RemoteIceCandidateData) -> Unit): Int {
        val toDeliver = synchronized(lock) {
            remoteDescriptionReady = true
            val drained = pending.toList()
            pending.clear()
            drained
        }
        toDeliver.forEach(onDeliver)
        return toDeliver.size
    }

    fun pendingCount(): Int = synchronized(lock) { pending.size }

    fun reset() {
        synchronized(lock) {
            remoteDescriptionReady = false
            pending.clear()
        }
    }
}
