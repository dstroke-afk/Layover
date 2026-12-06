package com.intj.layover.calling

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.intj.layover.diagnostics.LayoverFileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import kotlin.math.min

sealed interface SignalingConnectionState {
    data object Disconnected : SignalingConnectionState
    data object Connecting : SignalingConnectionState
    data class Registering(val onlineKey: String) : SignalingConnectionState
    data class Registered(val onlineKey: String) : SignalingConnectionState
    data class CollisionRetrying(val attempt: Int, val maxAttempts: Int) : SignalingConnectionState
    data class Reconnecting(val attempt: Int, val nextRetryDelayMs: Long, val lastError: String?) : SignalingConnectionState
    data class Error(val message: String) : SignalingConnectionState
}

/**
 * Minimal socket abstraction so [SignalingWebSocketClient] uses OkHttp WebSocket in production
 * while remaining 100% deterministic in JVM unit tests.
 */
interface SignalingSocket {
    fun send(text: String): Boolean
    fun close(code: Int, reason: String): Boolean
    fun cancel()
}

interface SignalingSocketCallbacks {
    fun onOpen(socket: SignalingSocket)
    fun onMessage(socket: SignalingSocket, text: String)
    fun onClosing(socket: SignalingSocket, code: Int, reason: String)
    fun onClosed(socket: SignalingSocket, code: Int, reason: String)
    fun onFailure(socket: SignalingSocket, errorMessage: String)
}

fun interface SignalingSocketFactory {
    fun open(url: String, callbacks: SignalingSocketCallbacks): SignalingSocket
}

class OkHttpSignalingSocketFactory(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()
) : SignalingSocketFactory {
    override fun open(url: String, callbacks: SignalingSocketCallbacks): SignalingSocket {
        val request = Request.Builder().url(url).build()
        lateinit var wrapper: SignalingSocket
        val webSocket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    callbacks.onOpen(wrapper)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    callbacks.onMessage(wrapper, text)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    callbacks.onClosing(wrapper, code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    callbacks.onClosed(wrapper, code, reason)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val detail = t.message ?: response?.message ?: t.javaClass.simpleName
                    callbacks.onFailure(wrapper, detail)
                }
            }
        )
        wrapper = object : SignalingSocket {
            override fun send(text: String): Boolean = webSocket.send(text)
            override fun close(code: Int, reason: String): Boolean = webSocket.close(code, reason)
            override fun cancel() = webSocket.cancel()
        }
        return wrapper
    }
}

/**
 * Lifecycle-aware WebSocket signaling client that:
 * - Connects to the configured `wss://` endpoint
 * - Validates and sends `REGISTER` with the persisted `online_key` on `onOpen`
 * - Automatically regenerates the 6-digit suffix and retries `REGISTER` up to [MAX_COLLISION_RETRIES]
 *   times upon `KEY_COLLISION`
 * - Performs exponential-backoff reconnect + re-`REGISTER` on drops or network switches
 * - Exposes incoming signaling events via [events] (`SharedFlow`)
 */
class SignalingWebSocketClient(
    private val scope: CoroutineScope,
    private val socketFactory: SignalingSocketFactory = OkHttpSignalingSocketFactory(),
    private val onKeyCollision: suspend (collidedKey: String) -> OnlineIdentity?,
    private val initialBackoffMs: Long = DEFAULT_INITIAL_BACKOFF_MS,
    private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS
) {
    companion object {
        const val MAX_COLLISION_RETRIES = 3
        const val DEFAULT_INITIAL_BACKOFF_MS = 1_000L
        const val DEFAULT_MAX_BACKOFF_MS = 30_000L
    }

    private val stateLock = Any()

    private val _connectionState = MutableStateFlow<SignalingConnectionState>(
        SignalingConnectionState.Disconnected
    )
    val connectionState: StateFlow<SignalingConnectionState> = _connectionState.asStateFlow()

    private val _events = MutableSharedFlow<SignalingEvent>(
        replay = 0,
        extraBufferCapacity = 64
    )
    val events: SharedFlow<SignalingEvent> = _events.asSharedFlow()

    @Volatile
    private var activeSocket: SignalingSocket? = null

    @Volatile
    private var activeUrl: String = ""

    @Volatile
    private var activeIdentity: OnlineIdentity? = null

    @Volatile
    private var shouldStayConnected: Boolean = false

    @Volatile
    private var reconnectAttempt: Int = 0

    @Volatile
    private var collisionRetriesUsed: Int = 0

    private var reconnectJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var registeredConnectivityManager: ConnectivityManager? = null

    fun attachNetworkMonitor(context: Context) {
        if (networkCallback != null) return
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                logInfo("SignalingWS: network available; checking WebSocket state")
                onNetworkChanged()
            }

            override fun onLost(network: Network) {
                logInfo("SignalingWS: active network lost")
            }
        }
        runCatching {
            cm.registerNetworkCallback(request, callback)
            registeredConnectivityManager = cm
            networkCallback = callback
        }.onFailure {
            logErr("SignalingWS: failed to register NetworkCallback", it)
        }
    }

    fun detachNetworkMonitor() {
        val cm = registeredConnectivityManager
        val cb = networkCallback
        registeredConnectivityManager = null
        networkCallback = null
        if (cm != null && cb != null) {
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
    }

    fun connect(url: String, identity: OnlineIdentity) {
        val trimmedUrl = url.trim()
        if (!OnlineIdentityRules.isValidSignalingUrl(trimmedUrl)) {
            _connectionState.value = SignalingConnectionState.Error("Invalid signaling URL")
            return
        }
        if (OnlineIdentityRules.validateUsername(identity.username) !is UsernameValidationResult.Valid ||
            !OnlineIdentityRules.isValidOnlineKey(identity.onlineKey)
        ) {
            _connectionState.value = SignalingConnectionState.Error("Invalid username or online key format")
            return
        }

        val needsReconnect: Boolean
        synchronized(stateLock) {
            val sameUrl = activeUrl == trimmedUrl
            val sameKey = activeIdentity?.onlineKey == identity.onlineKey &&
                activeIdentity?.username == identity.username &&
                activeIdentity?.publicKeyBase64 == identity.publicKeyBase64
            activeUrl = trimmedUrl
            activeIdentity = identity
            shouldStayConnected = true

            val currentState = _connectionState.value
            val alreadyHealthy = sameUrl && sameKey && activeSocket != null &&
                (currentState is SignalingConnectionState.Registered ||
                    currentState is SignalingConnectionState.Registering ||
                    currentState is SignalingConnectionState.Connecting)
            needsReconnect = !alreadyHealthy
        }

        if (needsReconnect) {
            reconnectAttempt = 0
            collisionRetriesUsed = 0
            openSocketInternal(resetOldSocket = true)
        }
    }

    fun updateIdentity(identity: OnlineIdentity) {
        val previousKey: String?
        val currentSocket: SignalingSocket?
        synchronized(stateLock) {
            previousKey = activeIdentity?.onlineKey
            activeIdentity = identity
            currentSocket = activeSocket
        }
        if (shouldStayConnected && activeUrl.isNotBlank()) {
            if (currentSocket != null && previousKey != identity.onlineKey) {
                // Reconnect so server cleans up old key mapping cleanly and registers new key
                collisionRetriesUsed = 0
                openSocketInternal(resetOldSocket = true)
            } else if (currentSocket == null) {
                openSocketInternal(resetOldSocket = false)
            }
        }
    }

    fun updateServerUrl(newUrl: String) {
        val trimmed = newUrl.trim()
        if (!OnlineIdentityRules.isValidSignalingUrl(trimmed)) {
            _connectionState.value = SignalingConnectionState.Error("Invalid signaling URL")
            return
        }
        val identitySnapshot: OnlineIdentity?
        synchronized(stateLock) {
            activeUrl = trimmed
            identitySnapshot = activeIdentity
        }
        if (shouldStayConnected && identitySnapshot != null) {
            reconnectAttempt = 0
            collisionRetriesUsed = 0
            openSocketInternal(resetOldSocket = true)
        }
    }

    fun onNetworkChanged() {
        if (!shouldStayConnected) return
        val state = _connectionState.value
        val shouldRetryNow = state is SignalingConnectionState.Reconnecting ||
            state is SignalingConnectionState.Disconnected ||
            state is SignalingConnectionState.Error ||
            activeSocket == null
        if (shouldRetryNow && activeUrl.isNotBlank() && activeIdentity != null) {
            reconnectAttempt = 0
            openSocketInternal(resetOldSocket = true)
        }
    }

    fun disconnect() {
        val socketToClose: SignalingSocket?
        synchronized(stateLock) {
            shouldStayConnected = false
            reconnectJob?.cancel()
            reconnectJob = null
            socketToClose = activeSocket
            activeSocket = null
        }
        runCatching { socketToClose?.close(1000, "Client disconnect") }
        _connectionState.value = SignalingConnectionState.Disconnected
    }

    fun sendJson(payload: String): Boolean {
        val socket = activeSocket ?: return false
        return runCatching { socket.send(payload) }.getOrDefault(false)
    }

    fun isRegistered(): Boolean = _connectionState.value is SignalingConnectionState.Registered

    private fun openSocketInternal(resetOldSocket: Boolean) {
        val urlSnapshot: String
        val identitySnapshot: OnlineIdentity
        var oldSocket: SignalingSocket? = null

        synchronized(stateLock) {
            if (!shouldStayConnected) return
            urlSnapshot = activeUrl
            identitySnapshot = activeIdentity ?: return
            reconnectJob?.cancel()
            reconnectJob = null
            if (resetOldSocket) {
                oldSocket = activeSocket
                activeSocket = null
            }
        }

        if (oldSocket != null) {
            runCatching { oldSocket?.close(1000, "Reconnecting") }
        }

        _connectionState.value = SignalingConnectionState.Connecting
        logInfo("SignalingWS: connecting to signaling server ($urlSnapshot)")

        val socket = socketFactory.open(
            url = urlSnapshot,
            callbacks = object : SignalingSocketCallbacks {
                override fun onOpen(socket: SignalingSocket) {
                    if (activeSocket !== socket) return
                    reconnectAttempt = 0
                    val currentIdentity = activeIdentity ?: return
                    sendRegisterOnSocket(socket, currentIdentity)
                }

                override fun onMessage(socket: SignalingSocket, text: String) {
                    if (activeSocket !== socket) return
                    handleIncomingText(socket, text)
                }

                override fun onClosing(socket: SignalingSocket, code: Int, reason: String) {
                    if (activeSocket !== socket) return
                    runCatching { socket.close(code, reason) }
                }

                override fun onClosed(socket: SignalingSocket, code: Int, reason: String) {
                    if (activeSocket !== socket) return
                    logInfo("SignalingWS: closed code=$code reason=$reason")
                    synchronized(stateLock) {
                        if (activeSocket === socket) activeSocket = null
                    }
                    scheduleReconnectIfWanted("Connection closed ($code)")
                }

                override fun onFailure(socket: SignalingSocket, errorMessage: String) {
                    if (activeSocket !== socket) return
                    logInfo("SignalingWS: failure=$errorMessage")
                    synchronized(stateLock) {
                        if (activeSocket === socket) activeSocket = null
                    }
                    scheduleReconnectIfWanted(errorMessage)
                }
            }
        )

        synchronized(stateLock) {
            if (!shouldStayConnected) {
                runCatching { socket.cancel() }
                return
            }
            activeSocket = socket
        }
    }

    private fun sendRegisterOnSocket(socket: SignalingSocket, identity: OnlineIdentity) {
        if (OnlineIdentityRules.validateUsername(identity.username) !is UsernameValidationResult.Valid ||
            !OnlineIdentityRules.isValidOnlineKey(identity.onlineKey)
        ) {
            _connectionState.value = SignalingConnectionState.Error("Invalid local identity for REGISTER")
            return
        }
        _connectionState.value = SignalingConnectionState.Registering(identity.onlineKey)
        val payload = SignalingJsonCodec.encodeRegister(
            onlineKey = identity.onlineKey,
            username = identity.username,
            publicKey = identity.publicKeyBase64
        )
        logInfo("SignalingWS -> REGISTER sent")
        val sent = runCatching { socket.send(payload) }.getOrDefault(false)
        if (!sent) {
            scheduleReconnectIfWanted("Failed to send REGISTER frame")
        }
    }

    private fun handleIncomingText(socket: SignalingSocket, text: String) {
        val event = SignalingJsonCodec.parseIncoming(text)
        if (event == null) {
            logInfo("SignalingWS <- ignored unrecognized frame: ${text.take(160)}")
            return
        }

        when (event) {
            is SignalingEvent.RegisterResult -> {
                if (event.ok) {
                    collisionRetriesUsed = 0
                    val confirmedKey = event.onlineKey ?: activeIdentity?.onlineKey.orEmpty()
                    _connectionState.value = SignalingConnectionState.Registered(confirmedKey)
                    logInfo("SignalingWS <- REGISTER_RESULT ok=true")
                } else if (event.isKeyCollision) {
                    handleKeyCollision(socket)
                } else {
                    val err = event.message ?: event.reason ?: "Registration rejected"
                    _connectionState.value = SignalingConnectionState.Error(err)
                    logInfo("SignalingWS <- REGISTER_RESULT ok=false reason=${event.reason} msg=${event.message}")
                }
            }

            is SignalingEvent.ServerError -> {
                logInfo("SignalingWS <- ERROR code=${event.code} message=${event.message}")
            }

            else -> {
                logInfo("SignalingWS <- event=${event.javaClass.simpleName}")
            }
        }

        _events.tryEmit(event)
    }

    private fun handleKeyCollision(socket: SignalingSocket) {
        val attempt = collisionRetriesUsed + 1
        if (attempt > MAX_COLLISION_RETRIES) {
            val msg = "Online key collision persisted after $MAX_COLLISION_RETRIES attempts"
            logInfo("SignalingWS: $msg")
            _connectionState.value = SignalingConnectionState.Error(msg)
            return
        }
        collisionRetriesUsed = attempt
        val collidedKey = activeIdentity?.onlineKey.orEmpty()
        _connectionState.value = SignalingConnectionState.CollisionRetrying(attempt, MAX_COLLISION_RETRIES)
        logInfo(
            "SignalingWS: KEY_COLLISION received; regenerating suffix (attempt $attempt/$MAX_COLLISION_RETRIES)"
        )
        scope.launch {
            val regenerated = runCatching { onKeyCollision(collidedKey) }.getOrNull()
            if (regenerated == null) {
                _connectionState.value = SignalingConnectionState.Error("Unable to regenerate online key")
                return@launch
            }
            synchronized(stateLock) {
                activeIdentity = regenerated
            }
            if (activeSocket === socket && shouldStayConnected) {
                sendRegisterOnSocket(socket, regenerated)
            } else if (shouldStayConnected) {
                openSocketInternal(resetOldSocket = false)
            }
        }
    }

    private fun scheduleReconnectIfWanted(lastError: String?) {
        val delayMs: Long
        val attemptNumber: Int
        synchronized(stateLock) {
            if (!shouldStayConnected) {
                _connectionState.value = SignalingConnectionState.Disconnected
                return
            }
            reconnectAttempt += 1
            attemptNumber = reconnectAttempt
            val shift = (attemptNumber - 1).coerceIn(0, 6)
            delayMs = min(initialBackoffMs * (1L shl shift), maxBackoffMs)
            reconnectJob?.cancel()
            _connectionState.value = SignalingConnectionState.Reconnecting(
                attempt = attemptNumber,
                nextRetryDelayMs = delayMs,
                lastError = lastError
            )
            reconnectJob = scope.launch {
                logInfo(
                    "SignalingWS: scheduling reconnect #$attemptNumber in ${delayMs}ms (reason=$lastError)"
                )
                delay(delayMs)
                if (shouldStayConnected) {
                    openSocketInternal(resetOldSocket = false)
                }
            }
        }
    }

    private fun logInfo(message: String) {
        runCatching { LayoverFileLogger.log(message) }
    }

    private fun logErr(message: String, throwable: Throwable? = null) {
        runCatching { LayoverFileLogger.logError(message, throwable) }
    }
}
