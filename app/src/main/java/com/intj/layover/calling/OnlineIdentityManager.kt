package com.intj.layover.calling

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.intj.layover.BuildConfig
import com.intj.layover.diagnostics.LayoverFileLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Locale
import java.util.Random

private val Context.onlineIdentityDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "layover_online_identity"
)

data class OnlineIdentity(
    val username: String,
    val onlineKey: String,
    val publicKeyBase64: String
)

sealed interface UsernameValidationResult {
    data class Valid(val trimmedUsername: String, val normalizedPrefix: String) : UsernameValidationResult
    data class Invalid(val reason: String) : UsernameValidationResult
}

sealed interface DialTargetValidationResult {
    data class Valid(val normalizedTargetKey: String) : DialTargetValidationResult
    data class Invalid(val reason: String) : DialTargetValidationResult
}

object OnlineIdentityRules {
    const val MIN_USERNAME_LENGTH = 1
    const val MAX_USERNAME_LENGTH = 32
    const val MAX_PREFIX_LENGTH = 24
    const val RANDOM_SUFFIX_DIGITS = 6
    const val RANDOM_SUFFIX_BOUND = 1_000_000

    private val LEGACY_ONLINE_KEY_REGEX = Regex("^[a-z0-9_]+_[0-9]{6}$")
    private val SERVER_ONLINE_ID_REGEX = Regex("^[A-Za-z0-9_-]{4,32}$")
    private val NON_ALNUM_UNDERSCORE_REGEX = Regex("[^a-z0-9_]")
    private val MULTI_UNDERSCORE_REGEX = Regex("_+")

    /**
     * Normalizes a display username to lowercase `[a-z0-9_]` characters suitable as the prefix
     * of `<normalized_username>_<6_digit_random>`.
     * Example: `"BalajiE"` -> `"balajie"`, `"Alex Rivera"` -> `"alex_rivera"`.
     */
    fun normalizeUsername(raw: String): String {
        val lowered = raw.trim().lowercase(Locale.ROOT)
        if (lowered.isEmpty()) return ""
        val spacedAsUnderscore = lowered.replace(Regex("[\\s-]+"), "_")
        val stripped = NON_ALNUM_UNDERSCORE_REGEX.replace(spacedAsUnderscore, "")
        val collapsed = MULTI_UNDERSCORE_REGEX.replace(stripped, "_")
        return collapsed.trim('_').take(MAX_PREFIX_LENGTH).trimEnd('_')
    }

    fun validateUsername(raw: String): UsernameValidationResult {
        val trimmed = raw.trim()
        if (trimmed.length < MIN_USERNAME_LENGTH) {
            return UsernameValidationResult.Invalid("Username cannot be empty.")
        }
        if (trimmed.length > MAX_USERNAME_LENGTH) {
            return UsernameValidationResult.Invalid("Username must be at most $MAX_USERNAME_LENGTH characters.")
        }
        val normalized = normalizeUsername(trimmed)
        if (normalized.isEmpty()) {
            return UsernameValidationResult.Invalid("Username must contain at least one letter or digit.")
        }
        return UsernameValidationResult.Valid(
            trimmedUsername = trimmed,
            normalizedPrefix = normalized
        )
    }

    fun isLegacyOnlineKey(onlineKey: String): Boolean {
        return LEGACY_ONLINE_KEY_REGEX.matches(onlineKey)
    }

    fun isValidOnlineKey(onlineKey: String): Boolean {
        return LEGACY_ONLINE_KEY_REGEX.matches(onlineKey) || SERVER_ONLINE_ID_REGEX.matches(onlineKey)
    }

    fun generateOnlineKey(
        username: String,
        random: Random = SecureRandom()
    ): String {
        val validation = validateUsername(username)
        require(validation is UsernameValidationResult.Valid) {
            (validation as? UsernameValidationResult.Invalid)?.reason ?: "Invalid username"
        }
        val suffixNumber = random.nextInt(RANDOM_SUFFIX_BOUND)
        val suffix = String.format(Locale.ROOT, "%06d", suffixNumber)
        return "${validation.normalizedPrefix}_$suffix"
    }

    fun generateDifferentOnlineKey(
        username: String,
        collidedKey: String,
        random: Random = SecureRandom()
    ): String {
        repeat(16) {
            val candidate = generateOnlineKey(username, random)
            if (!candidate.equals(collidedKey, ignoreCase = true)) {
                return candidate
            }
        }
        // Fallback deterministic increment if RNG ever repeats
        val validation = validateUsername(username) as UsernameValidationResult.Valid
        val oldSuffix = collidedKey.substringAfterLast('_').toIntOrNull() ?: 0
        val nextSuffix = (oldSuffix + 1) % RANDOM_SUFFIX_BOUND
        return "${validation.normalizedPrefix}_${String.format(Locale.ROOT, "%06d", nextSuffix)}"
    }

    fun extractPrefixFromOnlineKey(onlineKey: String): String? {
        if (!LEGACY_ONLINE_KEY_REGEX.matches(onlineKey)) return null
        return onlineKey.substringBeforeLast('_')
    }

    fun validateDialTarget(
        rawTarget: String,
        selfOnlineKey: String?
    ): DialTargetValidationResult {
        val trimmed = rawTarget.trim()
        if (trimmed.isEmpty()) {
            return DialTargetValidationResult.Invalid("Enter a peer's online key to call.")
        }
        val candidate = trimmed.lowercase(Locale.ROOT)
        if (!isValidOnlineKey(candidate)) {
            return DialTargetValidationResult.Invalid(
                "Invalid Online ID format."
            )
        }
        if (!selfOnlineKey.isNullOrBlank() && candidate.equals(selfOnlineKey.trim(), ignoreCase = true)) {
            return DialTargetValidationResult.Invalid("You cannot dial your own online key.")
        }
        return DialTargetValidationResult.Valid(candidate)
    }

    fun signalingUrlToHttpBaseUrl(wsUrl: String): String {
        val trimmed = wsUrl.trim().trimEnd('/')
        val lower = trimmed.lowercase(Locale.ROOT)
        return when {
            lower.startsWith("wss://") -> "https://" + trimmed.substring(6)
            lower.startsWith("ws://") -> "http://" + trimmed.substring(5)
            else -> trimmed
        }
    }

    fun isValidSignalingUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        val lower = trimmed.lowercase(Locale.ROOT)
        if (!lower.startsWith("wss://") && !lower.startsWith("ws://")) return false
        val afterScheme = trimmed.substringAfter("://")
        return afterScheme.isNotBlank() && !afterScheme.contains(' ')
    }

    /**
     * Resolves the effective signaling WebSocket URL from an optional persisted override and the
     * build's [defaultUrl]. Because Cloudflare Quick Tunnel (`*.trycloudflare.com`) hostnames rotate
     * across tunnel restarts, any persisted override pointing to a stale `trycloudflare.com` host
     * different from [defaultUrl] is automatically ignored in favor of [defaultUrl].
     */
    fun resolveEffectiveSignalingUrl(storedOverride: String?, defaultUrl: String): String {
        val fallback = defaultUrl.trim()
        val candidate = storedOverride?.trim().orEmpty()
        if (!isValidSignalingUrl(candidate)) return fallback
        val candidateHost = candidate
            .substringAfter("://")
            .substringBefore("/")
            .substringBefore(":")
            .lowercase(Locale.ROOT)
        val fallbackHost = fallback
            .substringAfter("://")
            .substringBefore("/")
            .substringBefore(":")
            .lowercase(Locale.ROOT)
        if (candidateHost.endsWith(".trycloudflare.com") &&
            fallbackHost.isNotEmpty() &&
            candidateHost != fallbackHost
        ) {
            return fallback
        }
        return candidate
    }
}

/**
 * Generates, validates, and persists the local user's online calling identity (`username`,
 * `online_key`, EC keypair) and configurable signaling URL in Jetpack DataStore Preferences.
 */
class OnlineIdentityManager(
    private val appContext: Context,
    private val defaultSignalingUrl: String = BuildConfig.LAYOVER_SIGNALING_URL,
    private val random: Random = SecureRandom()
) {
    companion object {
        private val KEY_USERNAME = stringPreferencesKey("online_username")
        private val KEY_ONLINE_KEY = stringPreferencesKey("online_key")
        private val KEY_PUBLIC_KEY = stringPreferencesKey("online_public_key_b64")
        private val KEY_PRIVATE_KEY = stringPreferencesKey("online_private_key_b64")
        private val KEY_SIGNALING_URL_OVERRIDE = stringPreferencesKey("signaling_url_override")
        private val KEY_AUTH_TOKEN = stringPreferencesKey("auth_token")
    }

    private val mutex = Mutex()

    private val _identity = MutableStateFlow<OnlineIdentity?>(null)
    val identity: StateFlow<OnlineIdentity?> = _identity.asStateFlow()

    private val _signalingUrl = MutableStateFlow(defaultSignalingUrl.trim())
    val signalingUrl: StateFlow<String> = _signalingUrl.asStateFlow()

    @Volatile
    private var cachedPrivateKeyBase64: String? = null

    @Volatile
    private var cachedAuthToken: String? = null

    fun hasCachedSession(): Boolean {
        return !cachedAuthToken.isNullOrBlank() || !_identity.value?.onlineKey.isNullOrBlank()
    }

    suspend fun loadPersistedState(): OnlineIdentity? = mutex.withLock {
        val prefs = appContext.onlineIdentityDataStore.data.first()
        val storedOverride = prefs[KEY_SIGNALING_URL_OVERRIDE]?.trim().orEmpty()
        val effectiveUrl = OnlineIdentityRules.resolveEffectiveSignalingUrl(storedOverride, defaultSignalingUrl)
        _signalingUrl.value = effectiveUrl
        if (storedOverride.isNotEmpty() && effectiveUrl != storedOverride) {
            appContext.onlineIdentityDataStore.edit { mutable ->
                mutable.remove(KEY_SIGNALING_URL_OVERRIDE)
            }
            LayoverFileLogger.log("OnlineIdentityManager: cleared stale signaling URL override; using default=$effectiveUrl")
        }

        val storedToken = prefs[KEY_AUTH_TOKEN]?.trim()?.takeIf { it.isNotEmpty() }
        if (storedToken != null) {
            cachedAuthToken = storedToken
        }

        val username = prefs[KEY_USERNAME]?.trim().orEmpty()
        val onlineKey = prefs[KEY_ONLINE_KEY]?.trim().orEmpty()
        val publicKey = prefs[KEY_PUBLIC_KEY]?.trim().orEmpty()
        val privateKey = prefs[KEY_PRIVATE_KEY]?.trim().orEmpty()
        if (username.isNotEmpty() &&
            OnlineIdentityRules.isValidOnlineKey(onlineKey) &&
            publicKey.isNotEmpty() &&
            privateKey.isNotEmpty()
        ) {
            cachedPrivateKeyBase64 = privateKey
            val loaded = OnlineIdentity(
                username = username,
                onlineKey = onlineKey,
                publicKeyBase64 = publicKey
            )
            _identity.value = loaded
            return loaded
        }
        return _identity.value
    }

    suspend fun saveAuthToken(token: String) = mutex.withLock {
        val clean = token.trim()
        if (clean.isEmpty()) return@withLock
        appContext.onlineIdentityDataStore.edit { mutable ->
            mutable[KEY_AUTH_TOKEN] = clean
        }
        cachedAuthToken = clean
    }

    suspend fun getAuthToken(): String? {
        cachedAuthToken?.takeIf { it.isNotBlank() }?.let { return it }
        return mutex.withLock {
            cachedAuthToken?.takeIf { it.isNotBlank() }?.let { return@withLock it }
            val prefs = appContext.onlineIdentityDataStore.data.first()
            prefs[KEY_AUTH_TOKEN]?.trim()?.takeIf { it.isNotEmpty() }?.also {
                cachedAuthToken = it
            }
        }
    }

    suspend fun clearAuthToken() = mutex.withLock {
        appContext.onlineIdentityDataStore.edit { mutable ->
            mutable.remove(KEY_AUTH_TOKEN)
        }
        cachedAuthToken = null
    }

    /**
     * Clears the active session auth token and online identity metadata on logout while retaining
     * the device's EC keypair and signaling URL configuration.
     */
    suspend fun clearSession() = mutex.withLock {
        appContext.onlineIdentityDataStore.edit { mutable ->
            mutable.remove(KEY_AUTH_TOKEN)
            mutable.remove(KEY_USERNAME)
            mutable.remove(KEY_ONLINE_KEY)
        }
        cachedAuthToken = null
        _identity.value = null
        LayoverFileLogger.log("OnlineIdentityManager: cleared active session on logout.")
    }

    /**
     * Ensures the persistent EC P-256 identity keypair exists in DataStore and returns its
     * Base64-encoded X.509 public key (used during server signup/login).
     */
    suspend fun ensureKeyPairPublicKeyBase64(): String = mutex.withLock {
        val prefs = appContext.onlineIdentityDataStore.data.first()
        var publicKey = prefs[KEY_PUBLIC_KEY]?.trim().orEmpty()
        var privateKey = prefs[KEY_PRIVATE_KEY]?.trim().orEmpty()
        if (publicKey.isEmpty() || privateKey.isEmpty()) {
            val generated = generatePersistedKeyPairBase64()
            publicKey = generated.first
            privateKey = generated.second
            appContext.onlineIdentityDataStore.edit { mutable ->
                mutable[KEY_PUBLIC_KEY] = publicKey
                mutable[KEY_PRIVATE_KEY] = privateKey
            }
        }
        cachedPrivateKeyBase64 = privateKey
        publicKey
    }

    /**
     * Persists a server-assigned [onlineKey] and [username] in DataStore while preserving the
     * existing EC P-256 keypair (or generating one if none exists yet) and updating [identity].
     */
    suspend fun setServerAssignedIdentity(username: String, onlineKey: String): OnlineIdentity = mutex.withLock {
        val cleanUsername = username.trim()
        val cleanOnlineKey = onlineKey.trim()
        require(cleanUsername.isNotEmpty()) { "Username cannot be empty." }
        require(OnlineIdentityRules.isValidOnlineKey(cleanOnlineKey)) {
            "Invalid server-assigned Online ID format."
        }

        val prefs = appContext.onlineIdentityDataStore.data.first()
        val storedOverride = prefs[KEY_SIGNALING_URL_OVERRIDE]?.trim().orEmpty()
        val effectiveUrl = OnlineIdentityRules.resolveEffectiveSignalingUrl(storedOverride, defaultSignalingUrl)
        _signalingUrl.value = effectiveUrl

        var publicKey = prefs[KEY_PUBLIC_KEY]?.trim().orEmpty()
        var privateKey = prefs[KEY_PRIVATE_KEY]?.trim().orEmpty()
        if (publicKey.isEmpty() || privateKey.isEmpty()) {
            val generated = generatePersistedKeyPairBase64()
            publicKey = generated.first
            privateKey = generated.second
        }

        appContext.onlineIdentityDataStore.edit { mutable ->
            mutable[KEY_USERNAME] = cleanUsername
            mutable[KEY_ONLINE_KEY] = cleanOnlineKey
            mutable[KEY_PUBLIC_KEY] = publicKey
            mutable[KEY_PRIVATE_KEY] = privateKey
        }

        cachedPrivateKeyBase64 = privateKey
        val result = OnlineIdentity(
            username = cleanUsername,
            onlineKey = cleanOnlineKey,
            publicKeyBase64 = publicKey
        )
        _identity.value = result
        LayoverFileLogger.log("OnlineIdentityManager: persisted server-assigned identity for username=${result.username}")
        result
    }

    /**
     * Returns the locally persisted PKCS#8 EC P-256 signing private key (Base64) used solely for
     * signing per-call E2EE handshakes. Never log or expose this value in UI state.
     */
    internal suspend fun getSigningPrivateKeyBase64(): String? {
        cachedPrivateKeyBase64?.takeIf { it.isNotBlank() }?.let { return it }
        return mutex.withLock {
            cachedPrivateKeyBase64?.takeIf { it.isNotBlank() }?.let { return@withLock it }
            val prefs = appContext.onlineIdentityDataStore.data.first()
            prefs[KEY_PRIVATE_KEY]?.trim()?.takeIf { it.isNotEmpty() }?.also {
                cachedPrivateKeyBase64 = it
            }
        }
    }

    /**
     * Ensures a valid persisted [OnlineIdentity] exists for [username].
     * Preserves an already-persisted `online_key` when its normalized prefix still matches
     * [username] so the user's callable handle remains stable across restarts and reconnects.
     */
    suspend fun ensureIdentityForUsername(username: String): OnlineIdentity? = mutex.withLock {
        val validation = OnlineIdentityRules.validateUsername(username)
        if (validation !is UsernameValidationResult.Valid) {
            LayoverFileLogger.log("OnlineIdentityManager: skipping identity generation for invalid username='$username'")
            return null
        }

        val prefs = appContext.onlineIdentityDataStore.data.first()
        val storedOverride = prefs[KEY_SIGNALING_URL_OVERRIDE]?.trim().orEmpty()
        val effectiveUrl = OnlineIdentityRules.resolveEffectiveSignalingUrl(storedOverride, defaultSignalingUrl)
        _signalingUrl.value = effectiveUrl
        if (storedOverride.isNotEmpty() && effectiveUrl != storedOverride) {
            appContext.onlineIdentityDataStore.edit { mutable ->
                mutable.remove(KEY_SIGNALING_URL_OVERRIDE)
            }
            LayoverFileLogger.log("OnlineIdentityManager: cleared stale signaling URL override; using default=$effectiveUrl")
        }

        var publicKey = prefs[KEY_PUBLIC_KEY]?.trim().orEmpty()
        var privateKey = prefs[KEY_PRIVATE_KEY]?.trim().orEmpty()
        if (publicKey.isEmpty() || privateKey.isEmpty()) {
            val generated = generatePersistedKeyPairBase64()
            publicKey = generated.first
            privateKey = generated.second
        }

        val existingKey = prefs[KEY_ONLINE_KEY]?.trim().orEmpty()
        val existingPrefix = OnlineIdentityRules.extractPrefixFromOnlineKey(existingKey)
        val preserveExistingKey = OnlineIdentityRules.isValidOnlineKey(existingKey) && (
            !OnlineIdentityRules.isLegacyOnlineKey(existingKey) ||
                existingPrefix == validation.normalizedPrefix
            )
        val resolvedOnlineKey = if (preserveExistingKey) {
            existingKey
        } else {
            OnlineIdentityRules.generateOnlineKey(validation.trimmedUsername, random)
        }

        appContext.onlineIdentityDataStore.edit { mutable ->
            mutable[KEY_USERNAME] = validation.trimmedUsername
            mutable[KEY_ONLINE_KEY] = resolvedOnlineKey
            mutable[KEY_PUBLIC_KEY] = publicKey
            mutable[KEY_PRIVATE_KEY] = privateKey
        }

        cachedPrivateKeyBase64 = privateKey
        val result = OnlineIdentity(
            username = validation.trimmedUsername,
            onlineKey = resolvedOnlineKey,
            publicKeyBase64 = publicKey
        )
        _identity.value = result
        LayoverFileLogger.log(
            "OnlineIdentityManager: online voice identity ready for username=${result.username}"
        )
        return result
    }

    /**
     * Regenerates only the 6-digit random suffix after a server `KEY_COLLISION` response,
     * persists the new `online_key` locally, and updates [identity].
     */
    suspend fun regenerateOnKeyCollision(collidedKey: String): OnlineIdentity? = mutex.withLock {
        val current = _identity.value ?: run {
            val prefs = appContext.onlineIdentityDataStore.data.first()
            val u = prefs[KEY_USERNAME]?.trim().orEmpty()
            val k = prefs[KEY_ONLINE_KEY]?.trim().orEmpty()
            val pk = prefs[KEY_PUBLIC_KEY]?.trim().orEmpty()
            if (u.isEmpty() || pk.isEmpty()) null else OnlineIdentity(u, k, pk)
        } ?: return null

        val newKey = OnlineIdentityRules.generateDifferentOnlineKey(
            username = current.username,
            collidedKey = collidedKey.ifBlank { current.onlineKey },
            random = random
        )
        appContext.onlineIdentityDataStore.edit { mutable ->
            mutable[KEY_ONLINE_KEY] = newKey
        }
        val updated = current.copy(onlineKey = newKey)
        _identity.value = updated
        LayoverFileLogger.log(
            "OnlineIdentityManager: regenerated internal online voice identity after KEY_COLLISION"
        )
        return updated
    }

    suspend fun updateSignalingUrl(rawUrl: String): Result<String> = mutex.withLock {
        val trimmed = rawUrl.trim()
        if (!OnlineIdentityRules.isValidSignalingUrl(trimmed)) {
            return Result.failure(IllegalArgumentException("Signaling URL must start with wss:// or ws://"))
        }
        appContext.onlineIdentityDataStore.edit { mutable ->
            mutable[KEY_SIGNALING_URL_OVERRIDE] = trimmed
        }
        _signalingUrl.value = trimmed
        LayoverFileLogger.log("OnlineIdentityManager: updated signaling URL to $trimmed")
        return Result.success(trimmed)
    }

    suspend fun resetSignalingUrlToDefault(): String = mutex.withLock {
        appContext.onlineIdentityDataStore.edit { mutable ->
            mutable.remove(KEY_SIGNALING_URL_OVERRIDE)
        }
        val fallback = defaultSignalingUrl.trim()
        _signalingUrl.value = fallback
        LayoverFileLogger.log("OnlineIdentityManager: reset signaling URL to BuildConfig default=$fallback")
        return fallback
    }

    private fun generatePersistedKeyPairBase64(): Pair<String, String> {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val encoder = Base64.getEncoder()
        return encoder.encodeToString(kp.public.encoded) to encoder.encodeToString(kp.private.encoded)
    }
}

fun signalingUrlToHttpBaseUrl(wsUrl: String): String =
    OnlineIdentityRules.signalingUrlToHttpBaseUrl(wsUrl)
