package com.intj.layover.calling

import org.json.JSONObject

/**
 * Typed incoming signaling events matching Layover's `server.js` JSON contract.
 */
sealed interface SignalingEvent {
    data class RegisterResult(
        val ok: Boolean,
        val onlineKey: String?,
        val reason: String?,
        val message: String?
    ) : SignalingEvent {
        val isKeyCollision: Boolean
            get() = !ok && reason.equals(SignalingTypes.REASON_KEY_COLLISION, ignoreCase = true)
    }

    data class CallInvite(
        val from: String,
        val sdp: String,
        val callerUsername: String? = null
    ) : SignalingEvent

    data class CallAnswer(
        val from: String,
        val sdp: String
    ) : SignalingEvent

    data class IceCandidate(
        val from: String,
        val candidate: String,
        val sdpMid: String?,
        val sdpMLineIndex: Int
    ) : SignalingEvent

    data class CallHangup(
        val from: String,
        val reason: String? = null
    ) : SignalingEvent

    data class SignalFailed(
        val to: String,
        val signalType: String,
        val reason: String
    ) : SignalingEvent {
        val isPeerOffline: Boolean
            get() = reason.equals(SignalingTypes.REASON_PEER_OFFLINE, ignoreCase = true)
    }

    data class ServerError(
        val code: String?,
        val message: String?
    ) : SignalingEvent
}

object SignalingTypes {
    const val REGISTER = "REGISTER"
    const val REGISTER_RESULT = "REGISTER_RESULT"
    const val CALL_INVITE = "CALL_INVITE"
    const val CALL_ANSWER = "CALL_ANSWER"
    const val ICE_CANDIDATE = "ICE_CANDIDATE"
    const val CALL_HANGUP = "CALL_HANGUP"
    const val SIGNAL_FAILED = "SIGNAL_FAILED"
    const val ERROR = "ERROR"

    const val REASON_KEY_COLLISION = "KEY_COLLISION"
    const val REASON_PEER_OFFLINE = "PEER_OFFLINE"
}

/**
 * Pure UTF-8 JSON serializer/deserializer for the Layover WebSocket signaling protocol.
 */
object SignalingJsonCodec {

    fun encodeRegister(
        onlineKey: String,
        username: String,
        publicKey: String
    ): String {
        return JSONObject().apply {
            put("type", SignalingTypes.REGISTER)
            put("online_key", onlineKey)
            put("username", username)
            put("public_key", publicKey)
        }.toString()
    }

    fun encodeCallInvite(
        to: String,
        sdp: String,
        callerUsername: String? = null
    ): String {
        return JSONObject().apply {
            put("type", SignalingTypes.CALL_INVITE)
            put("to", to)
            put("sdp", sdp)
            if (!callerUsername.isNullOrBlank()) {
                put("caller_username", callerUsername)
            }
        }.toString()
    }

    fun encodeCallAnswer(
        to: String,
        sdp: String
    ): String {
        return JSONObject().apply {
            put("type", SignalingTypes.CALL_ANSWER)
            put("to", to)
            put("sdp", sdp)
        }.toString()
    }

    fun encodeIceCandidate(
        to: String,
        candidate: String,
        sdpMid: String?,
        sdpMLineIndex: Int
    ): String {
        return JSONObject().apply {
            put("type", SignalingTypes.ICE_CANDIDATE)
            put("to", to)
            put("candidate", candidate)
            if (sdpMid != null) {
                put("sdpMid", sdpMid)
            }
            put("sdpMLineIndex", sdpMLineIndex)
        }.toString()
    }

    fun encodeCallHangup(
        to: String,
        reason: String? = null
    ): String {
        return JSONObject().apply {
            put("type", SignalingTypes.CALL_HANGUP)
            put("to", to)
            if (!reason.isNullOrBlank()) {
                put("reason", reason)
            }
        }.toString()
    }

    fun parseIncoming(rawJson: String): SignalingEvent? {
        val json = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val type = json.optString("type", "").trim()
        if (type.isEmpty()) return null

        return when (type) {
            SignalingTypes.REGISTER_RESULT -> {
                SignalingEvent.RegisterResult(
                    ok = json.optBoolean("ok", false),
                    onlineKey = json.optNonBlankString("online_key"),
                    reason = json.optNonBlankString("reason"),
                    message = json.optNonBlankString("message")
                )
            }

            SignalingTypes.CALL_INVITE -> {
                val from = json.optNonBlankString("from") ?: return null
                val sdp = extractSdpString(json) ?: return null
                val callerName = json.optNonBlankString("caller_username")
                    ?: json.optNonBlankString("username")
                SignalingEvent.CallInvite(
                    from = from,
                    sdp = sdp,
                    callerUsername = callerName
                )
            }

            SignalingTypes.CALL_ANSWER -> {
                val from = json.optNonBlankString("from") ?: return null
                val sdp = extractSdpString(json) ?: return null
                SignalingEvent.CallAnswer(
                    from = from,
                    sdp = sdp
                )
            }

            SignalingTypes.ICE_CANDIDATE -> {
                val from = json.optNonBlankString("from") ?: return null
                val nestedCandidate = json.optJSONObject("candidate")
                val candidateSdp = if (nestedCandidate != null) {
                    nestedCandidate.optNonBlankString("candidate")
                } else {
                    json.optNonBlankString("candidate")
                } ?: return null

                val sdpMid = nestedCandidate?.optNonBlankString("sdpMid")
                    ?: json.optNonBlankString("sdpMid")
                val sdpMLineIndex = if (nestedCandidate != null && nestedCandidate.has("sdpMLineIndex")) {
                    nestedCandidate.optInt("sdpMLineIndex", 0)
                } else {
                    json.optInt("sdpMLineIndex", 0)
                }
                SignalingEvent.IceCandidate(
                    from = from,
                    candidate = candidateSdp,
                    sdpMid = sdpMid,
                    sdpMLineIndex = sdpMLineIndex
                )
            }

            SignalingTypes.CALL_HANGUP -> {
                val from = json.optNonBlankString("from") ?: return null
                SignalingEvent.CallHangup(
                    from = from,
                    reason = json.optNonBlankString("reason")
                )
            }

            SignalingTypes.SIGNAL_FAILED -> {
                val to = json.optNonBlankString("to").orEmpty()
                val signalType = json.optNonBlankString("signalType").orEmpty()
                val reason = json.optNonBlankString("reason").orEmpty()
                SignalingEvent.SignalFailed(
                    to = to,
                    signalType = signalType,
                    reason = reason
                )
            }

            SignalingTypes.ERROR -> {
                SignalingEvent.ServerError(
                    code = json.optNonBlankString("code"),
                    message = json.optNonBlankString("message")
                )
            }

            else -> null
        }
    }

    private fun extractSdpString(json: JSONObject): String? {
        val rawObj = json.opt("sdp") ?: return null
        return when (rawObj) {
            is String -> rawObj.takeIf { it.isNotBlank() }
            is JSONObject -> rawObj.optNonBlankString("sdp")
            else -> null
        }
    }

    private fun JSONObject.optNonBlankString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val value = optString(key, "").trim()
        return value.takeIf { it.isNotEmpty() }
    }
}
