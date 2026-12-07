package com.intj.layover.calling

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.time.Instant
import java.util.concurrent.TimeUnit

data class RemoteAuthUser(
    val onlineId: String,
    val username: String,
    val email: String? = null,
    val age: Int? = null,
    val gender: String? = null,
    val onlinePublicKey: String? = null,
    val avatarUpdatedAtMillis: Long? = null,
    val backupKeyB64: String? = null
)

data class AuthResult(
    val token: String,
    val user: RemoteAuthUser
)

data class RemoteUserLookup(
    val onlineId: String,
    val username: String,
    val age: Int? = null,
    val gender: String? = null,
    val onlinePublicKey: String? = null,
    val avatarUpdatedAtMillis: Long? = null,
    val isOnline: Boolean = false
)

data class RelayPhotoUploadResponse(
    val transferId: String,
    val sizeBytes: Long
)

data class ChatBackupResponse(
    val onlineId: String,
    val encryptedPayload: String,
    val iv: String,
    val salt: String,
    val version: Int = 1,
    val updatedAtMillis: Long? = null
)

class LayoverApiException(
    val statusCode: Int,
    val errorCode: String?,
    override val message: String
) : IOException(message) {
    fun toDiagnosticSummary(): String {
        val codePart = errorCode?.trim()?.takeIf { it.isNotEmpty() }?.let { " $it" }.orEmpty()
        return "HTTP $statusCode$codePart ($message)"
    }
}

/**
 * REST client for Layover backend auth and user lookup endpoints backed by OkHttp + org.json.
 */
class LayoverApiClient(
    private val baseUrlProvider: () -> String,
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val OCTET_STREAM_MEDIA_TYPE = "application/octet-stream".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()

        internal fun parseGenerateOnlineIdResponse(body: String): String {
            val json = JSONObject(body)
            val onlineId = json.optString("onlineId", "").trim()
            if (onlineId.isEmpty()) {
                throw IllegalArgumentException("Server response missing onlineId")
            }
            return onlineId
        }

        internal fun parseCheckOnlineIdAvailabilityResponse(body: String): Boolean {
            val json = JSONObject(body)
            if (!json.has("available") || json.isNull("available")) {
                throw IllegalArgumentException("Server response missing available field")
            }
            return json.getBoolean("available")
        }

        internal fun parseLoginOtpRequestResponse(body: String): String {
            val json = JSONObject(body)
            val maskedEmail = json.optString("maskedEmail", "").trim()
            if (maskedEmail.isEmpty()) {
                throw IllegalArgumentException("Server response missing maskedEmail")
            }
            return maskedEmail
        }

        internal fun parseAuthResponse(body: String): AuthResult {
            val json = JSONObject(body)
            val token = json.optString("token", "").trim()
            val userObj = json.optJSONObject("user")
                ?: throw IllegalArgumentException("Server response missing user object")
            val onlineId = userObj.optString("onlineId", "").trim()
            val username = userObj.optString("username", "").trim()
            if (token.isEmpty() || onlineId.isEmpty() || username.isEmpty()) {
                throw IllegalArgumentException("Server response missing required auth fields")
            }
            val email = userObj.optStringOrNull("email")
            val age = if (userObj.has("age") && !userObj.isNull("age")) {
                userObj.optInt("age", -1).takeIf { it > 0 }
            } else {
                null
            }
            val gender = userObj.optStringOrNull("gender")
            val onlinePublicKey = userObj.optStringOrNull("onlinePublicKey")
            val avatarUpdatedAtMillis = parseTimestampMillis(userObj, "avatarUpdatedAt")
            val backupKeyB64 = userObj.optStringOrNull("backupKeyB64")
            return AuthResult(
                token = token,
                user = RemoteAuthUser(
                    onlineId = onlineId,
                    username = username,
                    email = email,
                    age = age,
                    gender = gender,
                    onlinePublicKey = onlinePublicKey,
                    avatarUpdatedAtMillis = avatarUpdatedAtMillis,
                    backupKeyB64 = backupKeyB64
                )
            )
        }

        internal fun parseUserLookupResponse(body: String): RemoteUserLookup {
            val json = JSONObject(body)
            val onlineId = json.optString("onlineId", "").trim()
            val username = json.optString("username", "").trim()
            if (onlineId.isEmpty() || username.isEmpty()) {
                throw IllegalArgumentException("Server lookup response missing onlineId or username")
            }
            val age = if (json.has("age") && !json.isNull("age")) {
                json.optInt("age", -1).takeIf { it > 0 }
            } else {
                null
            }
            val gender = json.optStringOrNull("gender")
            val onlinePublicKey = json.optStringOrNull("onlinePublicKey")
            val avatarUpdatedAtMillis = parseTimestampMillis(json, "avatarUpdatedAt")
            val isOnline = json.optBoolean("isOnline", false)
            return RemoteUserLookup(
                onlineId = onlineId,
                username = username,
                age = age,
                gender = gender,
                onlinePublicKey = onlinePublicKey,
                avatarUpdatedAtMillis = avatarUpdatedAtMillis,
                isOnline = isOnline
            )
        }

        internal fun parseUploadAvatarResponse(
            body: String,
            fallbackNowMillis: Long = System.currentTimeMillis()
        ): Long {
            val json = JSONObject(body)
            return parseTimestampMillis(json, "avatarUpdatedAt") ?: fallbackNowMillis
        }

        internal fun parseUploadRelayPhotoResponse(body: String): RelayPhotoUploadResponse {
            val json = JSONObject(body)
            val transferId = json.optString("transferId", "").trim()
            if (transferId.isEmpty()) {
                throw IllegalArgumentException("Server relay upload response missing transferId")
            }
            val sizeBytes = json.optLong("sizeBytes", -1L).coerceAtLeast(0L)
            return RelayPhotoUploadResponse(
                transferId = transferId,
                sizeBytes = sizeBytes
            )
        }

        internal fun parseUploadChatBackupResponse(
            body: String,
            fallbackNowMillis: Long = System.currentTimeMillis()
        ): Long {
            val json = JSONObject(body)
            return parseTimestampMillis(json, "updatedAt") ?: fallbackNowMillis
        }

        internal fun parseDownloadChatBackupResponse(body: String): ChatBackupResponse {
            val json = JSONObject(body)
            val onlineId = json.optString("onlineId", "").trim()
            val encryptedPayload = json.optString("encryptedPayload", "").trim()
            val iv = json.optString("iv", "").trim()
            val salt = json.optString("salt", "").trim()
            if (encryptedPayload.isEmpty() || iv.isEmpty() || salt.isEmpty()) {
                throw IllegalArgumentException("Server chat backup response missing required encryption fields")
            }
            val version = json.optInt("version", 1).takeIf { it > 0 } ?: 1
            val updatedAtMillis = parseTimestampMillis(json, "updatedAt")
            return ChatBackupResponse(
                onlineId = onlineId,
                encryptedPayload = encryptedPayload,
                iv = iv,
                salt = salt,
                version = version,
                updatedAtMillis = updatedAtMillis
            )
        }

        internal fun parseTimestampMillis(json: JSONObject, key: String): Long? {
            if (!json.has(key) || json.isNull(key)) return null
            val raw = json.opt(key) ?: return null
            return when (raw) {
                is Number -> raw.toLong().takeIf { it > 0L }
                is String -> {
                    val trimmed = raw.trim()
                    if (trimmed.isEmpty()) {
                        null
                    } else {
                        trimmed.toLongOrNull()?.takeIf { it > 0L }
                            ?: runCatching { Instant.parse(trimmed).toEpochMilli() }.getOrNull()
                    }
                }
                else -> null
            }
        }

        internal fun parseErrorCodeAndMessage(statusCode: Int, body: String?): Pair<String?, String> {
            val rawCode = runCatching {
                if (body.isNullOrBlank()) null else JSONObject(body).optString("error", "").trim().ifEmpty { null }
            }.getOrNull()
            val friendly = when (rawCode) {
                "INVALID_CREDENTIALS" -> "Invalid Online ID or credentials."
                "ONLINE_ID_TAKEN" -> "That Online ID is already taken. Please choose another one."
                "EMAIL_ALREADY_IN_USE" -> "That email address is already linked to another account."
                "ALREADY_LOGGED_IN_ON_ANOTHER_DEVICE" -> "This account is already logged in on another device. Log out on that device first."
                "INVALID_OR_EXPIRED_OTP" -> "Invalid or expired verification code. Please check the code or request a new one."
                "SESSION_EXPIRED" -> "Your session has expired. Please log in again."
                "INVALID_EMAIL" -> "Please enter a valid email address."
                "INVALID_GENDER" -> "Please select your gender."
                "EMAIL_NOT_CONFIGURED" -> "No email address is registered for this account."
                "INVALID_ONLINE_ID" -> "Invalid Online ID format."
                "INVALID_USERNAME" -> "Please enter a valid username."
                "INVALID_PASSWORD" -> "Password must be at least 4 characters."
                "INVALID_AGE" -> "Age must be between 13 and 120."
                "UNAUTHORIZED" -> "Session expired. Please log in again."
                "DATABASE_UNAVAILABLE" -> "Server database is temporarily unavailable. Please try again."
                "ID_GENERATION_FAILED" -> "Could not generate an Online ID. Please try again."
                "USER_NOT_FOUND" -> "No account found for that Online ID or email."
                "INVALID_BACKUP_PAYLOAD" -> "Backup payload is invalid."
                "NO_BACKUP_FOUND" -> "No backup found on server."
                "INVALID_FILE_ID" -> "Invalid media file identifier."
                "EMPTY_MEDIA_BODY" -> "Media file is empty."
                "MEDIA_NOT_FOUND" -> "Media backup not found."
                "AVATAR_NOT_FOUND" -> "Profile photo not found."
                "RELAY_MEDIA_NOT_FOUND" -> "Photo is no longer available on relay."
                "INVALID_TRANSFER_ID" -> "Invalid photo transfer identifier."
                "PAYLOAD_TOO_LARGE" -> "Backup size exceeds server limit."
                else -> when (statusCode) {
                    401 -> "Session expired or unauthorized. Please log in again."
                    404 -> "Not found."
                    409 -> "Account conflict. Please check your details."
                    413 -> "Backup size exceeds server limit."
                    503 -> "Server is temporarily unavailable. Please try again."
                    else -> "Server error (HTTP $statusCode). Please try again."
                }
            }
            return rawCode to friendly
        }

        fun formatThrowableForDiagnostics(error: Throwable?): String {
            return when (error) {
                null -> "unknown error"
                is LayoverApiException -> error.toDiagnosticSummary()
                else -> "${error.javaClass.simpleName}: ${error.message ?: "no detail"}"
            }
        }

        private fun JSONObject.optStringOrNull(key: String): String? {
            if (!has(key) || isNull(key)) return null
            return optString(key, "").trim().takeIf { it.isNotEmpty() }
        }
    }

    private val backupHttpClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    fun currentHttpBaseUrl(): String {
        return runCatching { resolveHttpBaseUrl() }.getOrElse { baseUrlProvider().trim() }
    }

    private fun resolveHttpBaseUrl(): String {
        val base = signalingUrlToHttpBaseUrl(baseUrlProvider()).trimEnd('/')
        require(base.startsWith("https://") || base.startsWith("http://")) {
            "Invalid backend HTTP base URL: $base"
        }
        return base
    }

    suspend fun generateOnlineId(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${resolveHttpBaseUrl()}/api/auth/generate-id"
            val request = Request.Builder()
                .url(url)
                .get()
                .build()
            httpClient.newCall(request).execute().use { response ->
                val body = response.body.string()
                if (!response.isSuccessful) {
                    val (code, message) = parseErrorCodeAndMessage(response.code, body)
                    throw LayoverApiException(response.code, code, message)
                }
                parseGenerateOnlineIdResponse(body)
            }
        }
    }

    suspend fun checkOnlineIdAvailability(onlineId: String): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanId = onlineId.trim()
            require(cleanId.isNotEmpty()) { "Online ID must not be empty" }
            val encodedId = URLEncoder.encode(cleanId, "UTF-8")
            val url = "${resolveHttpBaseUrl()}/api/auth/check-id/$encodedId"
            val request = Request.Builder()
                .url(url)
                .get()
                .build()
            httpClient.newCall(request).execute().use { response ->
                val body = response.body.string()
                if (!response.isSuccessful) {
                    val (code, message) = parseErrorCodeAndMessage(response.code, body)
                    throw LayoverApiException(response.code, code, message)
                }
                parseCheckOnlineIdAvailabilityResponse(body)
            }
        }
    }

    suspend fun requestSignupOtp(
        onlineId: String,
        username: String,
        email: String,
        age: Int,
        gender: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${resolveHttpBaseUrl()}/api/auth/signup/request-otp"
            val payload = JSONObject().apply {
                put("onlineId", onlineId.trim())
                put("username", username.trim())
                put("email", email.trim().lowercase())
                put("age", age)
                put("gender", gender.trim())
            }
            val request = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
            httpClient.newCall(request).execute().use { response ->
                val body = response.body.string()
                if (!response.isSuccessful) {
                    val (code, message) = parseErrorCodeAndMessage(response.code, body)
                    throw LayoverApiException(response.code, code, message)
                }
            }
        }
    }

    suspend fun verifySignupOtp(
        onlineId: String,
        username: String,
        email: String,
        otp: String,
        age: Int,
        gender: String,
        deviceId: String?,
        onlinePublicKey: String?,
        backupKeyB64: String?
    ): Result<AuthResult> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${resolveHttpBaseUrl()}/api/auth/signup/verify-otp"
            val payload = JSONObject().apply {
                put("onlineId", onlineId.trim())
                put("username", username.trim())
                put("email", email.trim().lowercase())
                put("otp", otp.trim())
                put("age", age)
                put("gender", gender.trim())
                if (!deviceId.isNullOrBlank()) {
                    put("deviceId", deviceId.trim())
                }
                if (!onlinePublicKey.isNullOrBlank()) {
                    put("onlinePublicKey", onlinePublicKey.trim())
                }
                if (!backupKeyB64.isNullOrBlank()) {
                    put("backupKeyB64", backupKeyB64.trim())
                }
            }
            val request = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
            httpClient.newCall(request).execute().use { response ->
                val body = response.body.string()
                if (!response.isSuccessful) {
                    val (code, message) = parseErrorCodeAndMessage(response.code, body)
                    throw LayoverApiException(response.code, code, message)
                }
                parseAuthResponse(body)
            }
        }
    }

    suspend fun requestLoginOtp(
        identifier: String,
        deviceId: String?
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${resolveHttpBaseUrl()}/api/auth/login/request-otp"
            val payload = JSONObject().apply {
                put("identifier", identifier.trim())
                if (!deviceId.isNullOrBlank()) {
                    put("deviceId", deviceId.trim())
                }
            }
            val request = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
            httpClient.newCall(request).execute().use { response ->
                val body = response.body.string()
                if (!response.isSuccessful) {
                    val (code, message) = parseErrorCodeAndMessage(response.code, body)
                    throw LayoverApiException(response.code, code, message)
                }
                parseLoginOtpRequestResponse(body)
            }
        }
    }

    suspend fun verifyLoginOtp(
        identifier: String,
        otp: String,
        deviceId: String?,
        onlinePublicKey: String?
    ): Result<AuthResult> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${resolveHttpBaseUrl()}/api/auth/login/verify-otp"
            val payload = JSONObject().apply {
                put("identifier", identifier.trim())
                put("otp", otp.trim())
                if (!deviceId.isNullOrBlank()) {
                    put("deviceId", deviceId.trim())
                }
                if (!onlinePublicKey.isNullOrBlank()) {
                    put("onlinePublicKey", onlinePublicKey.trim())
                }
            }
            val request = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
            httpClient.newCall(request).execute().use { response ->
                val body = response.body.string()
                if (!response.isSuccessful) {
                    val (code, message) = parseErrorCodeAndMessage(response.code, body)
                    throw LayoverApiException(response.code, code, message)
                }
                parseAuthResponse(body)
            }
        }
    }

    suspend fun logout(authToken: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanToken = authToken.trim()
            require(cleanToken.isNotEmpty()) { "Missing auth token" }
            val url = "${resolveHttpBaseUrl()}/api/auth/logout"
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $cleanToken")
                .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                .build()
            httpClient.newCall(request).execute().use { response ->
                val body = response.body.string()
                if (!response.isSuccessful) {
                    val (code, message) = parseErrorCodeAndMessage(response.code, body)
                    throw LayoverApiException(response.code, code, message)
                }
            }
        }
    }

    suspend fun lookupUserByOnlineId(
        onlineId: String,
        authToken: String
    ): Result<RemoteUserLookup?> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanId = onlineId.trim()
            if (cleanId.isEmpty()) return@runCatching null
            val encodedId = URLEncoder.encode(cleanId, "UTF-8")
            val url = "${resolveHttpBaseUrl()}/api/users/lookup/$encodedId"
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${authToken.trim()}")
                .get()
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (response.code == 404) {
                    return@runCatching null
                }
                val body = response.body.string()
                if (!response.isSuccessful) {
                    val (code, message) = parseErrorCodeAndMessage(response.code, body)
                    throw LayoverApiException(response.code, code, message)
                }
                parseUserLookupResponse(body)
            }
        }
    }

    suspend fun uploadChatBackup(
        authToken: String,
        encryptedPayloadB64: String,
        ivB64: String,
        saltB64: String,
        version: Int = 1
    ): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanToken = authToken.trim()
            require(cleanToken.isNotEmpty()) { "Missing auth token" }
            val url = "${resolveHttpBaseUrl()}/api/backup/chats"
            val payload = JSONObject().apply {
                put("encryptedPayload", encryptedPayloadB64)
                put("iv", ivB64)
                put("salt", saltB64)
                put("version", version)
            }
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $cleanToken")
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
            backupHttpClient.newCall(request).execute().use { response ->
                val body = response.body.string()
                if (!response.isSuccessful) {
                    val (code, message) = parseErrorCodeAndMessage(response.code, body)
                    throw LayoverApiException(response.code, code, message)
                }
                parseUploadChatBackupResponse(body)
            }
        }
    }

    suspend fun downloadChatBackup(
        authToken: String
    ): Result<ChatBackupResponse?> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanToken = authToken.trim()
            require(cleanToken.isNotEmpty()) { "Missing auth token" }
            val url = "${resolveHttpBaseUrl()}/api/backup/chats"
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $cleanToken")
                .get()
                .build()
            backupHttpClient.newCall(request).execute().use { response ->
                if (response.code == 404) {
                    return@runCatching null
                }
                val body = response.body.string()
                if (!response.isSuccessful) {
                    val (code, message) = parseErrorCodeAndMessage(response.code, body)
                    throw LayoverApiException(response.code, code, message)
                }
                parseDownloadChatBackupResponse(body)
            }
        }
    }

    suspend fun uploadMediaBackup(
        authToken: String,
        fileId: String,
        encryptedBytes: ByteArray
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanToken = authToken.trim()
            val cleanFileId = fileId.trim()
            require(cleanToken.isNotEmpty()) { "Missing auth token" }
            require(cleanFileId.isNotEmpty()) { "Missing media fileId" }
            require(encryptedBytes.isNotEmpty()) { "Encrypted media bytes must not be empty" }
            val encodedFileId = URLEncoder.encode(cleanFileId, "UTF-8")
            val url = "${resolveHttpBaseUrl()}/api/backup/media/$encodedFileId"
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $cleanToken")
                .post(encryptedBytes.toRequestBody(OCTET_STREAM_MEDIA_TYPE))
                .build()
            backupHttpClient.newCall(request).execute().use { response ->
                val body = response.body.string()
                if (!response.isSuccessful) {
                    val (code, message) = parseErrorCodeAndMessage(response.code, body)
                    throw LayoverApiException(response.code, code, message)
                }
            }
        }
    }

    suspend fun downloadMediaBackup(
        authToken: String,
        fileId: String
    ): Result<ByteArray?> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanToken = authToken.trim()
            val cleanFileId = fileId.trim()
            require(cleanToken.isNotEmpty()) { "Missing auth token" }
            if (cleanFileId.isEmpty()) return@runCatching null
            val encodedFileId = URLEncoder.encode(cleanFileId, "UTF-8")
            val url = "${resolveHttpBaseUrl()}/api/backup/media/$encodedFileId"
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $cleanToken")
                .get()
                .build()
            backupHttpClient.newCall(request).execute().use { response ->
                if (response.code == 404) {
                    return@runCatching null
                }
                if (!response.isSuccessful) {
                    val body = response.body.string()
                    val (code, message) = parseErrorCodeAndMessage(response.code, body)
                    throw LayoverApiException(response.code, code, message)
                }
                response.body.bytes()
            }
        }
    }

    suspend fun uploadAvatar(
        authToken: String,
        jpegBytes: ByteArray
    ): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanToken = authToken.trim()
            require(cleanToken.isNotEmpty()) { "Missing auth token" }
            require(jpegBytes.isNotEmpty()) { "Avatar bytes must not be empty" }
            val url = "${resolveHttpBaseUrl()}/api/users/avatar"
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $cleanToken")
                .post(jpegBytes.toRequestBody(OCTET_STREAM_MEDIA_TYPE))
                .build()
            backupHttpClient.newCall(request).execute().use { response ->
                val body = response.body.string()
                if (!response.isSuccessful) {
                    val (code, message) = parseErrorCodeAndMessage(response.code, body)
                    throw LayoverApiException(response.code, code, message)
                }
                parseUploadAvatarResponse(body)
            }
        }
    }

    suspend fun downloadAvatar(
        authToken: String,
        onlineId: String
    ): Result<ByteArray?> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanToken = authToken.trim()
            val cleanOnlineId = onlineId.trim()
            require(cleanToken.isNotEmpty()) { "Missing auth token" }
            if (cleanOnlineId.isEmpty()) return@runCatching null
            val encodedId = URLEncoder.encode(cleanOnlineId, "UTF-8")
            val url = "${resolveHttpBaseUrl()}/api/users/avatar/$encodedId"
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $cleanToken")
                .get()
                .build()
            backupHttpClient.newCall(request).execute().use { response ->
                if (response.code == 404) {
                    return@runCatching null
                }
                if (!response.isSuccessful) {
                    val body = response.body.string()
                    val (code, message) = parseErrorCodeAndMessage(response.code, body)
                    throw LayoverApiException(response.code, code, message)
                }
                response.body.bytes()
            }
        }
    }

    suspend fun uploadRelayPhoto(
        authToken: String,
        transferId: String,
        encryptedBytes: ByteArray
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanToken = authToken.trim()
            val cleanTransferId = transferId.trim()
            require(cleanToken.isNotEmpty()) { "Missing auth token" }
            require(cleanTransferId.isNotEmpty()) { "Missing transferId" }
            require(encryptedBytes.isNotEmpty()) { "Encrypted relay photo bytes must not be empty" }
            val encodedTransferId = URLEncoder.encode(cleanTransferId, "UTF-8")
            val url = "${resolveHttpBaseUrl()}/api/media/relay/$encodedTransferId"
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $cleanToken")
                .post(encryptedBytes.toRequestBody(OCTET_STREAM_MEDIA_TYPE))
                .build()
            backupHttpClient.newCall(request).execute().use { response ->
                val body = response.body.string()
                if (!response.isSuccessful) {
                    val (code, message) = parseErrorCodeAndMessage(response.code, body)
                    throw LayoverApiException(response.code, code, message)
                }
                parseUploadRelayPhotoResponse(body)
            }
            Unit
        }
    }

    suspend fun downloadRelayPhoto(
        authToken: String,
        transferId: String
    ): Result<ByteArray?> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanToken = authToken.trim()
            val cleanTransferId = transferId.trim()
            require(cleanToken.isNotEmpty()) { "Missing auth token" }
            if (cleanTransferId.isEmpty()) return@runCatching null
            val encodedTransferId = URLEncoder.encode(cleanTransferId, "UTF-8")
            val url = "${resolveHttpBaseUrl()}/api/media/relay/$encodedTransferId"
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $cleanToken")
                .get()
                .build()
            backupHttpClient.newCall(request).execute().use { response ->
                if (response.code == 404) {
                    return@runCatching null
                }
                if (!response.isSuccessful) {
                    val body = response.body.string()
                    val (code, message) = parseErrorCodeAndMessage(response.code, body)
                    throw LayoverApiException(response.code, code, message)
                }
                response.body.bytes()
            }
        }
    }
}
