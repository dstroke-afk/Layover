package com.intj.layover.calling

import org.json.JSONObject
import java.util.Base64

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
        val callerUsername: String? = null,
        val e2ee: VoiceCallE2eePayload? = null,
        val callMediaType: CallMediaType = CallMediaType.AUDIO
    ) : SignalingEvent

    data class CallAnswer(
        val from: String,
        val sdp: String,
        val e2ee: VoiceCallE2eePayload? = null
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

    data class OnlineChatEnvelope(
        val from: String,
        val kind: String,
        val msgId: String,
        val ephemeralPublicKey: String? = null,
        val senderIdentityPublicKey: String? = null,
        val iv: String? = null,
        val ciphertext: String? = null,
        val requestReply: Boolean = false,
        val isOnline: Boolean? = null,
        val timestampMillis: Long? = null
    ) : SignalingEvent

    data class ServerError(
        val code: String?,
        val message: String?
    ) : SignalingEvent

    data object Pong : SignalingEvent
}

object OnlineChatEnvelopeKind {
    const val CHAT_ENCRYPTED = "CHAT_ENCRYPTED"
    const val PHOTO_RELAY = "PHOTO_RELAY"
    const val MESSAGE_DELIVERED = "MESSAGE_DELIVERED"
    const val MESSAGE_SEEN = "MESSAGE_SEEN"
    const val ONLINE_KEY_EXCHANGE = "ONLINE_KEY_EXCHANGE"
    const val PEER_PRESENCE = "PEER_PRESENCE"
}

object SignalingTypes {
    const val REGISTER = "REGISTER"
    const val REGISTER_RESULT = "REGISTER_RESULT"
    const val CALL_INVITE = "CALL_INVITE"
    const val CALL_ANSWER = "CALL_ANSWER"
    const val ICE_CANDIDATE = "ICE_CANDIDATE"
    const val CALL_HANGUP = "CALL_HANGUP"
    const val CHAT_RELAY = "CHAT_RELAY"
    const val SIGNAL_FAILED = "SIGNAL_FAILED"
    const val ERROR = "ERROR"
    const val PING = "PING"
    const val PONG = "PONG"

    const val REASON_KEY_COLLISION = "KEY_COLLISION"
    const val REASON_PEER_OFFLINE = "PEER_OFFLINE"
    const val REASON_KEY_VERIFICATION_FAILED = "KEY_VERIFICATION_FAILED"
}

/**
 * Pure UTF-8 JSON serializer/deserializer for the Layover WebSocket signaling protocol.
 */
object SignalingJsonCodec {

    fun encodePing(): String {
        return JSONObject().apply {
            put("type", SignalingTypes.PING)
        }.toString()
    }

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

    private const val SDP_E2EE_CARRIER_PREFIX = "a=x-layover-e2ee:"
    internal const val ONLINE_CHAT_CARRIER_PREFIX = "layover-chat-v1:"
    internal const val ONLINE_CHAT_CARRIER_SDP_MID = "layover-chat-v1"

    fun encodeOnlineChatEnvelope(
        to: String,
        kind: String,
        msgId: String,
        ephemeralPublicKey: String? = null,
        senderIdentityPublicKey: String? = null,
        iv: String? = null,
        ciphertext: String? = null,
        requestReply: Boolean = false,
        isOnline: Boolean? = null,
        timestampMillis: Long? = null
    ): String {
        val innerJson = JSONObject().apply {
            put("kind", kind)
            put("msgId", msgId)
            if (!ephemeralPublicKey.isNullOrBlank()) put("ephPub", ephemeralPublicKey)
            if (!senderIdentityPublicKey.isNullOrBlank()) put("idPub", senderIdentityPublicKey)
            if (!iv.isNullOrBlank()) put("iv", iv)
            if (!ciphertext.isNullOrBlank()) put("ct", ciphertext)
            if (requestReply) put("reqReply", true)
            if (isOnline != null) put("online", isOnline)
            if (timestampMillis != null && timestampMillis > 0L) put("ts", timestampMillis)
        }.toString()
        val encodedCarrier = ONLINE_CHAT_CARRIER_PREFIX +
            Base64.getUrlEncoder().withoutPadding()
                .encodeToString(innerJson.toByteArray(Charsets.UTF_8))
        // Transport over ICE_CANDIDATE so Layover's existing server.js relays it transparently
        // between registered online_keys without requiring server-side schema changes.
        return JSONObject().apply {
            put("type", SignalingTypes.ICE_CANDIDATE)
            put("to", to)
            put("candidate", encodedCarrier)
            put("sdpMid", ONLINE_CHAT_CARRIER_SDP_MID)
            put("sdpMLineIndex", 0)
        }.toString()
    }

    fun encodeCallInvite(
        to: String,
        sdp: String,
        callerUsername: String? = null,
        e2ee: VoiceCallE2eePayload? = null,
        callMediaType: CallMediaType = CallMediaType.AUDIO
    ): String {
        val wireSdp = if (e2ee != null) appendE2eeCarrierToSdp(sdp, e2ee, callMediaType) else sdp
        return JSONObject().apply {
            put("type", SignalingTypes.CALL_INVITE)
            put("to", to)
            put("sdp", wireSdp)
            put("call_media_type", callMediaType.wireValue)
            if (!callerUsername.isNullOrBlank()) {
                put("caller_username", callerUsername)
            }
            if (e2ee != null) {
                putE2eePayload(e2ee)
            }
        }.toString()
    }

    fun encodeCallAnswer(
        to: String,
        sdp: String,
        e2ee: VoiceCallE2eePayload? = null
    ): String {
        val wireSdp = if (e2ee != null) appendE2eeCarrierToSdp(sdp, e2ee) else sdp
        return JSONObject().apply {
            put("type", SignalingTypes.CALL_ANSWER)
            put("to", to)
            put("sdp", wireSdp)
            if (e2ee != null) {
                putE2eePayload(e2ee)
            }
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
                val rawSdp = extractSdpString(json) ?: return null
                val (cleanSdp, embeddedE2ee, embeddedMediaType) = stripE2eeCarrierFromSdp(rawSdp)
                val callerName = json.optNonBlankString("caller_username")
                    ?: json.optNonBlankString("username")
                val topLevelE2ee = extractE2eePayload(json)
                val resolvedE2ee = resolveConsistentE2eePayload(topLevelE2ee, embeddedE2ee)
                val rawMediaType = json.optNonBlankString("call_media_type") ?: embeddedMediaType
                val resolvedMediaType = CallMediaType.fromWireValue(rawMediaType, sdpFallback = cleanSdp)
                SignalingEvent.CallInvite(
                    from = from,
                    sdp = cleanSdp,
                    callerUsername = callerName,
                    e2ee = resolvedE2ee,
                    callMediaType = resolvedMediaType
                )
            }

            SignalingTypes.CALL_ANSWER -> {
                val from = json.optNonBlankString("from") ?: return null
                val rawSdp = extractSdpString(json) ?: return null
                val (cleanSdp, embeddedE2ee, _) = stripE2eeCarrierFromSdp(rawSdp)
                val topLevelE2ee = extractE2eePayload(json)
                val resolvedE2ee = resolveConsistentE2eePayload(topLevelE2ee, embeddedE2ee)
                SignalingEvent.CallAnswer(
                    from = from,
                    sdp = cleanSdp,
                    e2ee = resolvedE2ee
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

                if (candidateSdp.startsWith(ONLINE_CHAT_CARRIER_PREFIX)) {
                    return parseOnlineChatCarrier(from = from, carrier = candidateSdp)
                }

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

            SignalingTypes.CHAT_RELAY -> {
                val from = json.optNonBlankString("from") ?: return null
                parseOnlineChatJsonObject(from = from, obj = json)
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

            SignalingTypes.PONG -> SignalingEvent.Pong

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

    private fun appendE2eeCarrierToSdp(
        sdp: String,
        payload: VoiceCallE2eePayload,
        callMediaType: CallMediaType? = null
    ): String {
        val compactJson = JSONObject().apply {
            putE2eePayload(payload)
            if (callMediaType != null) {
                put("call_media_type", callMediaType.wireValue)
            }
        }.toString()
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(compactJson.toByteArray(Charsets.UTF_8))
        val lineBreak = if (sdp.contains("\r\n")) "\r\n" else "\n"
        val base = sdp.trimEnd('\r', '\n')
        return "$base$lineBreak$SDP_E2EE_CARRIER_PREFIX$encoded$lineBreak"
    }

    private data class StrippedSdpCarrier(
        val cleanSdp: String,
        val payload: VoiceCallE2eePayload?,
        val callMediaTypeWire: String?
    )

    private fun stripE2eeCarrierFromSdp(rawSdp: String): StrippedSdpCarrier {
        if (!rawSdp.contains(SDP_E2EE_CARRIER_PREFIX, ignoreCase = true)) {
            return StrippedSdpCarrier(rawSdp, null, null)
        }
        val lineBreak = if (rawSdp.contains("\r\n")) "\r\n" else "\n"
        val hadTrailingNewline = rawSdp.endsWith("\n") || rawSdp.endsWith("\r")
        var extracted: VoiceCallE2eePayload? = null
        var extractedMediaType: String? = null
        val keptLines = ArrayList<String>()
        rawSdp.split(Regex("\\r?\\n")).forEach { line ->
            val trimmed = line.trim()
            if (trimmed.startsWith(SDP_E2EE_CARRIER_PREFIX, ignoreCase = true)) {
                val b64 = trimmed.substring(SDP_E2EE_CARRIER_PREFIX.length).trim()
                if (extracted == null && b64.isNotEmpty()) {
                    runCatching {
                        val decodedJson = String(Base64.getUrlDecoder().decode(b64), Charsets.UTF_8)
                        val obj = JSONObject(decodedJson)
                        extracted = extractE2eePayload(obj)
                        extractedMediaType = obj.optNonBlankString("call_media_type")
                    }
                }
            } else {
                keptLines.add(line)
            }
        }
        // Drop empty element caused by trailing newline before joining
        while (keptLines.isNotEmpty() && keptLines.last().isEmpty()) {
            keptLines.removeAt(keptLines.lastIndex)
        }
        val cleaned = keptLines.joinToString(lineBreak) + if (hadTrailingNewline) lineBreak else ""
        return StrippedSdpCarrier(cleaned, extracted, extractedMediaType)
    }

    private fun resolveConsistentE2eePayload(
        topLevel: VoiceCallE2eePayload?,
        embedded: VoiceCallE2eePayload?
    ): VoiceCallE2eePayload? {
        return when {
            topLevel != null && embedded != null -> if (topLevel == embedded) topLevel else null
            topLevel != null -> topLevel
            else -> embedded
        }
    }

    private fun JSONObject.putE2eePayload(payload: VoiceCallE2eePayload) {
        put("e2ee_version", payload.e2eeVersion)
        put("call_id", payload.callId)
        put("identity_public_key", payload.identityPublicKeyBase64)
        put("ephemeral_public_key", payload.ephemeralPublicKeyBase64)
        put("key_signature", payload.keySignatureBase64)
    }

    private fun extractE2eePayload(json: JSONObject): VoiceCallE2eePayload? {
        val version = json.optInt("e2ee_version", -1)
        if (version <= 0) return null
        val callId = json.optNonBlankString("call_id") ?: return null
        val identityPub = json.optNonBlankString("identity_public_key") ?: return null
        val ephemeralPub = json.optNonBlankString("ephemeral_public_key") ?: return null
        val keySig = json.optNonBlankString("key_signature") ?: return null
        return VoiceCallE2eePayload(
            e2eeVersion = version,
            callId = callId,
            identityPublicKeyBase64 = identityPub,
            ephemeralPublicKeyBase64 = ephemeralPub,
            keySignatureBase64 = keySig
        )
    }

    private fun parseOnlineChatCarrier(from: String, carrier: String): SignalingEvent.OnlineChatEnvelope? {
        val b64 = carrier.removePrefix(ONLINE_CHAT_CARRIER_PREFIX).trim()
        if (b64.isEmpty()) return null
        val decodedJson = runCatching {
            String(Base64.getUrlDecoder().decode(b64), Charsets.UTF_8)
        }.getOrNull() ?: return null
        val obj = runCatching { JSONObject(decodedJson) }.getOrNull() ?: return null
        return parseOnlineChatJsonObject(from = from, obj = obj)
    }

    private fun parseOnlineChatJsonObject(
        from: String,
        obj: JSONObject
    ): SignalingEvent.OnlineChatEnvelope? {
        val kind = obj.optNonBlankString("kind") ?: return null
        val msgId = obj.optNonBlankString("msgId") ?: return null
        return SignalingEvent.OnlineChatEnvelope(
            from = from,
            kind = kind,
            msgId = msgId,
            ephemeralPublicKey = obj.optNonBlankString("ephPub"),
            senderIdentityPublicKey = obj.optNonBlankString("idPub"),
            iv = obj.optNonBlankString("iv"),
            ciphertext = obj.optNonBlankString("ct"),
            requestReply = obj.optBoolean("reqReply", false),
            isOnline = if (obj.has("online") && !obj.isNull("online")) obj.optBoolean("online") else null,
            timestampMillis = if (obj.has("ts") && !obj.isNull("ts")) obj.optLong("ts", 0L).takeIf { it > 0L } else null
        )
    }

    private fun JSONObject.optNonBlankString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val value = optString(key, "").trim()
        return value.takeIf { it.isNotEmpty() }
    }
}
