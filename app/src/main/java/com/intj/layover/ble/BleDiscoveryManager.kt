package com.intj.layover.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.graphics.BitmapFactory
import com.intj.layover.diagnostics.LayoverFileLogger
import com.intj.layover.model.ConnectionStatus
import com.intj.layover.model.NearbyPeer
import com.intj.layover.model.PeerAvatar
import com.intj.layover.model.UserProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

data class DiscoveredPeerRecord(
    val peer: NearbyPeer,
    val device: BluetoothDevice,
    val lastSeenTimestamp: Long
)

class BleDiscoveryManager(
    private val context: Context,
    private val bleStateController: BleStateController,
    private val onRequestAvatarFetch: ((BluetoothDevice, String, (ByteArray) -> Unit) -> Unit)? = null,
    private val isChatSessionActiveOrConnecting: ((BluetoothDevice, String) -> Boolean)? = null
) {
    private val scope = CoroutineScope(Dispatchers.Main + Job())

    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter

    private val _discoveredPeers = MutableStateFlow<List<NearbyPeer>>(emptyList())
    val discoveredPeers: StateFlow<List<NearbyPeer>> = _discoveredPeers.asStateFlow()

    private val peerMap = ConcurrentHashMap<String, DiscoveredPeerRecord>()
    private val fetchedAvatarKeys = ConcurrentHashMap.newKeySet<String>()
    private val inFlightAvatarKeys = ConcurrentHashMap.newKeySet<String>()
    private val cachedAvatarsByKey = ConcurrentHashMap<String, ByteArray>()
    private val avatarVersionByKey = ConcurrentHashMap<String, String>()
    private val lastAvatarFetchTimeByKey = ConcurrentHashMap<String, Long>()
    private var pruneJob: Job? = null

    private var protectedIdentifiers: Set<String> = emptySet()
    private var activeGattIdentifiers: Set<String> = emptySet()

    private var currentAdvertiser: BluetoothLeAdvertiser? = null
    private var currentScanner: BluetoothLeScanner? = null

    private var advertiseCallback: AdvertiseCallback? = null
    private var scanCallback: ScanCallback? = null

    @Volatile
    var onPeerScanActivity: ((peerId: String, macAddress: String, displayName: String) -> Boolean)? = null

    init {
        startPruningTask()
    }

    fun updateProtectedIdentifiers(blocked: Set<String>, muted: Set<String>, activeSessionIds: Set<String> = emptySet()) {
        protectedIdentifiers = (blocked + muted).map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        activeGattIdentifiers = activeSessionIds.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    fun clearDiscoveredPeers() {
        peerMap.clear()
        fetchedAvatarKeys.clear()
        inFlightAvatarKeys.clear()
        cachedAvatarsByKey.clear()
        avatarVersionByKey.clear()
        lastAvatarFetchTimeByKey.clear()
        protectedIdentifiers = emptySet()
        activeGattIdentifiers = emptySet()
        _discoveredPeers.value = emptyList()
    }

    private fun isPeerProtected(peer: NearbyPeer): Boolean {
        val stableCandidates = listOfNotNull(
            peer.id.takeIf { it.isNotBlank() },
            peer.handle.takeIf { it.isNotBlank() }
        )
        val hasActiveStatus = peer.status != ConnectionStatus.NONE
        val isKnownDevId = peer.id.startsWith("dev_", ignoreCase = true) ||
                peer.handle.startsWith("dev_", ignoreCase = true) ||
                stableCandidates.any { id ->
                    PeerAliasRegistry.resolveStableIdentifiers(id).any { it.startsWith("dev_", ignoreCase = true) }
                }
        val isProtectedBySafetyOrSession =
            PeerAliasRegistry.matchesBlocklist(stableCandidates, protectedIdentifiers) ||
                PeerAliasRegistry.matchesBlocklist(stableCandidates, activeGattIdentifiers)
        return hasActiveStatus || isKnownDevId || isProtectedBySafetyOrSession
    }

    private fun startPruningTask() {
        pruneJob?.cancel()
        pruneJob = scope.launch {
            while (isActive) {
                delay(10000)
                val now = System.currentTimeMillis()
                var updated = false

                peerMap.entries.removeIf { entry ->
                    val peer = entry.value.peer
                    val isStale = (now - entry.value.lastSeenTimestamp) > LayoverBleConstants.PEER_STALE_TIMEOUT_MS
                    val shouldPrune = isStale && !isPeerProtected(peer)
                    if (shouldPrune) {
                        LayoverFileLogger.log("Pruning stale BLE peer: ${entry.key}")
                        updated = true
                    }
                    shouldPrune
                }

                if (updated) {
                    _discoveredPeers.value = peerMap.values.map { it.peer }
                    LayoverFileLogger.log("Discovered peers list updated after pruning. Total count: ${_discoveredPeers.value.size}")
                }
            }
        }
    }

    fun getDiscoveredDeviceRecord(
        peerId: String,
        extraAliases: Collection<String> = emptyList()
    ): DiscoveredPeerRecord? {
        val aliases = LinkedHashSet<String>()
        fun addWithDerived(raw: String) {
            val clean = raw.trim()
            if (clean.isEmpty()) return
            aliases.add(clean)
            if (clean.startsWith("dev_", ignoreCase = true)) {
                aliases.add(LayoverBlePayloadEncoder.getInstanceIdHex(clean))
            }
            PeerAliasRegistry.resolveAliases(clean).forEach { alias ->
                val trimmed = alias.trim()
                if (trimmed.isNotEmpty()) {
                    aliases.add(trimmed)
                    if (trimmed.startsWith("dev_", ignoreCase = true)) {
                        aliases.add(LayoverBlePayloadEncoder.getInstanceIdHex(trimmed))
                    }
                }
            }
        }
        addWithDerived(peerId)
        extraAliases.forEach { addWithDerived(it) }
        val matchingRecords = peerMap.entries.filter { (mapKey, record) ->
            aliases.any { key ->
                mapKey.equals(key, ignoreCase = true) ||
                    record.peer.id.equals(key, ignoreCase = true) ||
                    record.peer.handle.equals(key, ignoreCase = true) ||
                    record.device.address.equals(key, ignoreCase = true) ||
                    (record.peer.displayName.isNotBlank() &&
                        !record.peer.displayName.startsWith("Layover Peer (", ignoreCase = true) &&
                        record.peer.displayName.equals(key, ignoreCase = true))
            }
        }.map { it.value }
        return matchingRecords.maxByOrNull { it.lastSeenTimestamp }
    }

    fun getDiscoveredDevice(
        peerId: String,
        extraAliases: Collection<String> = emptyList()
    ): BluetoothDevice? {
        return getDiscoveredDeviceRecord(peerId, extraAliases)?.device
    }

    fun findDiscoveredPeer(peerId: String): NearbyPeer? {
        val aliases = PeerAliasRegistry.resolveAliases(peerId) + peerId
        return aliases.firstNotNullOfOrNull { key ->
            peerMap[key]?.peer ?: peerMap.values.find {
                it.peer.id.equals(key, ignoreCase = true) ||
                        it.peer.handle.equals(key, ignoreCase = true) ||
                        it.device.address.equals(key, ignoreCase = true) ||
                        (it.peer.displayName.isNotBlank() && it.peer.displayName.equals(key, ignoreCase = true))
            }?.peer
        }
    }

    @SuppressLint("MissingPermission")
    fun startAdvertising(userProfile: UserProfile) {
        if (!userProfile.isVisibleToNearby) {
            LayoverFileLogger.log("User opted out of visibility. Stopping BLE advertising.")
            stopAdvertising()
            return
        }

        if (!BlePermissionHelper.hasAllRequiredPermissions(context)) {
            LayoverFileLogger.logError("Cannot start BLE advertising: permissions missing.")
            bleStateController.updateState()
            return
        }

        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            LayoverFileLogger.logError("Cannot start BLE advertising: Bluetooth hardware null or disabled.")
            bleStateController.updateState()
            return
        }

        val advertiser = adapter.bluetoothLeAdvertiser
        if (advertiser == null) {
            LayoverFileLogger.logError("Cannot start BLE advertising: BluetoothLeAdvertiser unavailable.")
            bleStateController.updateState()
            return
        }

        stopAdvertising()
        startAdvertisingInternal(advertiser, userProfile, tier = 0)
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertisingInternal(
        advertiser: BluetoothLeAdvertiser,
        userProfile: UserProfile,
        tier: Int
    ) {
        currentAdvertiser = advertiser

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()

        val advertiseData = AdvertiseData.Builder()
            .addServiceUuid(LayoverBleConstants.LAYOVER_SERVICE_UUID)
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .build()

        val payload: ByteArray? = when (tier) {
            0 -> LayoverBlePayloadEncoder.encodePayload(
                displayName = userProfile.displayName,
                isVisible = userProfile.isVisibleToNearby,
                handleOrDeviceId = userProfile.handle,
                age = userProfile.age,
                gender = userProfile.gender,
                maxPayloadBytes = LayoverBleConstants.MAX_SERVICE_DATA_PAYLOAD_BYTES
            )
            1 -> LayoverBlePayloadEncoder.encodePayload(
                displayName = userProfile.displayName,
                isVisible = userProfile.isVisibleToNearby,
                handleOrDeviceId = userProfile.handle,
                age = userProfile.age,
                gender = userProfile.gender,
                maxPayloadBytes = LayoverBleConstants.COMPACT_SERVICE_DATA_PAYLOAD_BYTES
            )
            else -> null
        }

        val scanResponseData = payload?.let {
            AdvertiseData.Builder()
                .addServiceData(LayoverBleConstants.LAYOVER_SERVICE_UUID, it)
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .build()
        }

        val primaryBytes = LayoverBlePayloadEncoder.calculatePrimaryAdvertiseBytes(includeFlags = true)
        val serviceDataPayloadBytes = payload?.size ?: 0
        val scanResponseBytes = LayoverBlePayloadEncoder.calculateScanResponseBytes(serviceDataPayloadBytes)

        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                val instId = LayoverBlePayloadEncoder.getInstanceIdHex(userProfile.handle)
                LayoverFileLogger.log(
                    "SUCCESS: BLE Advertising started (tier=$tier, LOW_LATENCY, HIGH_POWER, CONNECTABLE). " +
                        "InstanceId=$instId, Primary=${primaryBytes}B, ScanResponse=${scanResponseBytes}B, " +
                        "ServiceDataPayload=${serviceDataPayloadBytes}B"
                )
                bleStateController.startAdvertising()
            }

            override fun onStartFailure(errorCode: Int) {
                val errReason = when (errorCode) {
                    ADVERTISE_FAILED_DATA_TOO_LARGE -> "ADVERTISE_FAILED_DATA_TOO_LARGE (1)"
                    ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "ADVERTISE_FAILED_TOO_MANY_ADVERTISERS (2)"
                    ADVERTISE_FAILED_ALREADY_STARTED -> "ADVERTISE_FAILED_ALREADY_STARTED (3)"
                    ADVERTISE_FAILED_INTERNAL_ERROR -> "ADVERTISE_FAILED_INTERNAL_ERROR (4)"
                    ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "ADVERTISE_FAILED_FEATURE_UNSUPPORTED (5)"
                    else -> "ErrorCode $errorCode"
                }
                LayoverFileLogger.logError(
                    "BLE Advertising failed (tier=$tier) with $errReason. " +
                        "Primary=${primaryBytes}B, ScanResponse=${scanResponseBytes}B, " +
                        "ServiceDataPayload=${serviceDataPayloadBytes}B."
                )

                val shouldFallback = when {
                    tier == 0 && errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE -> true
                    tier < 2 && (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE || errorCode == ADVERTISE_FAILED_FEATURE_UNSUPPORTED) -> true
                    else -> false
                }
                if (shouldFallback) {
                    val nextTier = if (errorCode == ADVERTISE_FAILED_FEATURE_UNSUPPORTED) 2 else tier + 1
                    LayoverFileLogger.log("Retrying BLE advertising with fallback tier=$nextTier...")
                    advertiseCallback = null
                    startAdvertisingInternal(advertiser, userProfile, tier = nextTier)
                } else {
                    bleStateController.stopAdvertising()
                }
            }
        }

        advertiseCallback = callback

        try {
            LayoverFileLogger.log(
                "Requesting BluetoothLeAdvertiser.startAdvertising(...) " +
                    "[tier=$tier, Primary=${primaryBytes}B, ScanResponse=${scanResponseBytes}B, " +
                    "ServiceDataPayload=${serviceDataPayloadBytes}B]"
            )
            if (scanResponseData != null) {
                advertiser.startAdvertising(settings, advertiseData, scanResponseData, callback)
            } else {
                advertiser.startAdvertising(settings, advertiseData, callback)
            }
        } catch (e: Exception) {
            LayoverFileLogger.logError("Exception starting BLE advertising (tier=$tier)", e)
            bleStateController.stopAdvertising()
        }
    }

    @SuppressLint("MissingPermission")
    fun stopAdvertising() {
        val callback = advertiseCallback
        val advertiser = currentAdvertiser
        if (advertiser != null && callback != null) {
            try {
                LayoverFileLogger.log("Stopping BLE advertising...")
                advertiser.stopAdvertising(callback)
            } catch (e: Exception) {
                LayoverFileLogger.logError("Exception stopping BLE advertising", e)
            }
        }
        advertiseCallback = null
        currentAdvertiser = null
        bleStateController.stopAdvertising()
    }

    @SuppressLint("MissingPermission")
    fun startScanning() {
        if (!BlePermissionHelper.hasAllRequiredPermissions(context)) {
            LayoverFileLogger.logError("Cannot start BLE scanning: missing runtime permissions.")
            bleStateController.updateState()
            return
        }

        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            LayoverFileLogger.logError("Cannot start BLE scanning: Bluetooth adapter null or off.")
            bleStateController.updateState()
            return
        }

        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            LayoverFileLogger.logError("Cannot start BLE scanning: BluetoothLeScanner null.")
            bleStateController.updateState()
            return
        }

        stopScanning()
        currentScanner = scanner

        val filter = ScanFilter.Builder()
            .setServiceUuid(LayoverBleConstants.LAYOVER_SERVICE_UUID)
            .build()

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                processScanResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>?) {
                results?.forEach { processScanResult(it) }
            }

            override fun onScanFailed(errorCode: Int) {
                LayoverFileLogger.logError("BLE Scanning failed with errorCode: $errorCode")
                bleStateController.stopScanning()
            }
        }

        scanCallback = callback

        try {
            LayoverFileLogger.log("Starting BluetoothLeScanner.startScan(...) with Layover UUID filter & LOW_LATENCY.")
            scanner.startScan(listOf(filter), settings, callback)
            bleStateController.startScanning()
        } catch (e: Exception) {
            LayoverFileLogger.logError("Exception starting BLE scan", e)
            bleStateController.stopScanning()
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScanning() {
        val callback = scanCallback
        val scanner = currentScanner
        if (scanner != null && callback != null) {
            try {
                LayoverFileLogger.log("Stopping BLE scanner...")
                scanner.stopScan(callback)
            } catch (e: Exception) {
                LayoverFileLogger.logError("Exception stopping BLE scan", e)
            }
        }
        scanCallback = null
        currentScanner = null
        bleStateController.stopScanning()
    }

    @SuppressLint("MissingPermission")
    private fun processScanResult(result: ScanResult?) {
        if (result == null) return
        val scanRecord = result.scanRecord ?: return
        val macAddress = result.device?.address ?: return

        val serviceData = scanRecord.getServiceData(LayoverBleConstants.LAYOVER_SERVICE_UUID)
        val payload = LayoverBlePayloadEncoder.decodePayload(serviceData)

        if (payload != null && !payload.isVisible) {
            LayoverFileLogger.log("Peer $macAddress sent payload with isVisible=false. Ignoring.")
            return
        }

        val payloadInstanceKey = payload?.instanceIdHex?.takeIf { it.isNotBlank() }
        val macAliases = PeerAliasRegistry.resolveAliases(macAddress) + macAddress

        val existingEntry = (payloadInstanceKey?.let { key -> peerMap.entries.find { it.key.equals(key, ignoreCase = true) } })
            ?: peerMap.entries.find { entry ->
                entry.value.device.address.equals(macAddress, ignoreCase = true) ||
                    entry.value.peer.id.equals(macAddress, ignoreCase = true) ||
                    (payloadInstanceKey != null && entry.value.peer.handle.equals(payloadInstanceKey, ignoreCase = true)) ||
                    macAliases.any { alias ->
                        entry.key.equals(alias, ignoreCase = true) ||
                            entry.value.peer.id.equals(alias, ignoreCase = true)
                    }
            }
        val existingRecord = existingEntry?.value

        val mapKey = payloadInstanceKey ?: existingEntry?.key ?: macAddress
        if (existingEntry != null && !existingEntry.key.equals(mapKey, ignoreCase = true)) {
            peerMap.remove(existingEntry.key)
        }

        val existingName = existingRecord?.peer?.displayName?.takeIf { it.isNotBlank() }
        val incomingName = payload?.displayName?.takeIf { it.isNotBlank() }
        val existingNameIsReal = existingName != null && !existingName.startsWith("Layover Peer (", ignoreCase = true)
        val incomingNameIsReal = incomingName != null && !incomingName.startsWith("Layover Peer (", ignoreCase = true)

        val resolvedName = when {
            incomingNameIsReal && existingNameIsReal &&
                existingName.length > incomingName.length &&
                existingName.startsWith(incomingName, ignoreCase = true) -> existingName
            incomingNameIsReal -> incomingName
            existingNameIsReal -> existingName
            incomingName != null -> incomingName
            existingName != null -> existingName
            else -> "Layover Peer (${macAddress.takeLast(4)})"
        }

        val incomingAdTag: String? = serviceData?.takeIf { it.isNotEmpty() }?.let { bytes ->
            bytes.joinToString("") { "%02X".format(it) }
        }

        val currentStatus = existingRecord?.peer?.status ?: ConnectionStatus.NONE

        val hasValidCachedAvatar = cachedAvatarsByKey.containsKey(mapKey) ||
            PeerAliasRegistry.resolveAliases(mapKey).any { cachedAvatarsByKey.containsKey(it) }

        val previousAdTag = avatarVersionByKey[mapKey]
            ?: PeerAliasRegistry.resolveAliases(mapKey).firstNotNullOfOrNull { avatarVersionByKey[it] }
        val adTagChanged = !hasValidCachedAvatar &&
            incomingAdTag != null &&
            previousAdTag != null &&
            !previousAdTag.equals(incomingAdTag, ignoreCase = true)

        if (adTagChanged) {
            LayoverFileLogger.log("Ad tag changed before avatar cached for Key=$mapKey ($previousAdTag -> $incomingAdTag). Invalidating cache.")
            invalidateAvatarCache(mapKey)
        }
        if (!hasValidCachedAvatar && incomingAdTag != null) {
            avatarVersionByKey[mapKey] = incomingAdTag
            PeerAliasRegistry.resolveAliases(mapKey).forEach { avatarVersionByKey[it] = incomingAdTag }
        }

        val preservedAvatarBytes = if (adTagChanged) {
            null
        } else {
            existingRecord?.peer?.avatar?.avatarBase64OrBytes
                ?: cachedAvatarsByKey[mapKey]
                ?: PeerAliasRegistry.resolveAliases(mapKey).firstNotNullOfOrNull { cachedAvatarsByKey[it] }
        }

        val resolvedAge = payload?.age ?: existingRecord?.peer?.age
        val resolvedGender = payload?.gender ?: existingRecord?.peer?.gender

        val updatedPeer = NearbyPeer(
            id = mapKey,
            displayName = resolvedName,
            handle = mapKey,
            gender = resolvedGender,
            age = resolvedAge,
            status = currentStatus,
            avatar = PeerAvatar(
                peerId = mapKey,
                initials = resolvedName.split(" ")
                    .mapNotNull { it.firstOrNull()?.toString() }
                    .take(2)
                    .joinToString("")
                    .ifEmpty { "?" },
                avatarBase64OrBytes = preservedAvatarBytes
            )
        )

        val previousMac = existingRecord?.device?.address
        if (previousMac != null && !previousMac.equals(macAddress, ignoreCase = true)) {
            LayoverFileLogger.log(
                "BLE RPA MAC rotation detected for Key=$mapKey ($resolvedName): $previousMac -> $macAddress"
            )
        }

        PeerAliasRegistry.linkAliases(
            listOfNotNull(
                mapKey,
                payload?.instanceIdHex,
                macAddress,
                previousMac,
                existingRecord?.peer?.id,
                existingRecord?.peer?.handle
            ).filter { PeerAliasRegistry.isStablePeerIdentifier(it) }
        )

        peerMap[mapKey] = DiscoveredPeerRecord(
            peer = updatedPeer,
            device = result.device,
            lastSeenTimestamp = System.currentTimeMillis()
        )

        _discoveredPeers.value = peerMap.values.map { it.peer }
        LayoverFileLogger.logThrottled(
            "scan_$mapKey",
            "BLE scan result emitted: Key=$mapKey, MAC=$macAddress, Name=$resolvedName, " +
                "age=$resolvedAge, gender=$resolvedGender, hasServiceData=${serviceData != null}, " +
                "DiscoveredTotal=${_discoveredPeers.value.size}"
        )

        val skipAvatarForOutboxChat = onPeerScanActivity?.invoke(updatedPeer.id, macAddress, resolvedName) == true
        if (!skipAvatarForOutboxChat) {
            maybeFetchAvatar(result.device, mapKey)
        } else {
            LayoverFileLogger.logThrottled(
                "skip_avatar_outbox_$mapKey",
                "Prioritizing chat GATT connect for pending outbox over avatar probe: Key=$mapKey ($macAddress)"
            )
        }
    }

    fun invalidateAvatarCache(key: String) {
        val aliases = (PeerAliasRegistry.resolveAliases(key) + key).filter { it.isNotBlank() }
        aliases.forEach { alias ->
            fetchedAvatarKeys.remove(alias)
            cachedAvatarsByKey.remove(alias)
            inFlightAvatarKeys.remove(alias)
        }
    }

    fun forceRefreshAvatar(peerId: String, newVersionTag: String? = null) {
        val record = peerMap[peerId] ?: peerMap.values.find {
            it.peer.id.equals(peerId, ignoreCase = true) ||
                it.peer.handle.equals(peerId, ignoreCase = true) ||
                it.device.address.equals(peerId, ignoreCase = true)
        } ?: return
        val targetKey = peerMap.entries.find { it.value.peer.id == record.peer.id }?.key ?: record.peer.id
        invalidateAvatarCache(targetKey)
        if (newVersionTag != null) {
            avatarVersionByKey[targetKey] = newVersionTag
            PeerAliasRegistry.resolveAliases(targetKey).forEach { avatarVersionByKey[it] = newVersionTag }
        }
        maybeFetchAvatar(record.device, targetKey, force = true)
    }

    private fun computeAvatarDigest(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.take(4).joinToString("") { "%02X".format(it) }
    }

    private fun isValidDecodedAvatar(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        return opts.outWidth > 0 && opts.outHeight > 0
    }

    private fun maybeFetchAvatar(device: BluetoothDevice, mapKey: String, force: Boolean = false) {
        val fetcher = onRequestAvatarFetch ?: run {
            LayoverFileLogger.logThrottled("no_fetcher_$mapKey", "Avatar fetcher callback is null for Key=$mapKey")
            return
        }

        if (isChatSessionActiveOrConnecting?.invoke(device, mapKey) == true) {
            LayoverFileLogger.logThrottled(
                "skip_avatar_gatt_$mapKey",
                "Skipping avatar GATT probe for Key=$mapKey (${device.address}): active or connecting chat GATT session in progress."
            )
            return
        }

        val aliases = PeerAliasRegistry.resolveAliases(mapKey) + mapKey
        val alreadyCached = aliases.any { fetchedAvatarKeys.contains(it) || cachedAvatarsByKey.containsKey(it) }
        if (!force && alreadyCached) return

        val now = System.currentTimeMillis()
        val lastFetch = aliases.firstNotNullOfOrNull { lastAvatarFetchTimeByKey[it] } ?: 0L
        if (!force && (now - lastFetch) < 10_000L) return

        if (!inFlightAvatarKeys.add(mapKey)) return

        lastAvatarFetchTimeByKey[mapKey] = now
        aliases.forEach { lastAvatarFetchTimeByKey[it] = now }

        LayoverFileLogger.log("Scheduling avatar fetch for Key=$mapKey, MAC=${device.address} (force=$force)")
        fetcher(device, mapKey) { avatarBytes ->
            inFlightAvatarKeys.remove(mapKey)
            if (isValidDecodedAvatar(avatarBytes)) {
                val newDigest = computeAvatarDigest(avatarBytes)
                val prevDigest = aliases.firstNotNullOfOrNull { avatarVersionByKey[it] }
                val digestChanged = prevDigest == null || !prevDigest.equals(newDigest, ignoreCase = true)

                fetchedAvatarKeys.add(mapKey)
                PeerAliasRegistry.resolveAliases(mapKey).forEach { fetchedAvatarKeys.add(it) }
                cachedAvatarsByKey[mapKey] = avatarBytes
                PeerAliasRegistry.resolveAliases(mapKey).forEach { cachedAvatarsByKey[it] = avatarBytes }
                avatarVersionByKey[mapKey] = newDigest
                PeerAliasRegistry.resolveAliases(mapKey).forEach { avatarVersionByKey[it] = newDigest }

                val currentRecord = peerMap[mapKey] ?: peerMap.values.find {
                    it.peer.id.equals(mapKey, ignoreCase = true) ||
                            it.peer.handle.equals(mapKey, ignoreCase = true)
                }
                if (currentRecord != null) {
                    val targetKey = peerMap.entries.find { it.value.peer.id == currentRecord.peer.id }?.key ?: mapKey
                    val updatedPeer = currentRecord.peer.copy(
                        avatar = currentRecord.peer.avatar.copy(avatarBase64OrBytes = avatarBytes)
                    )
                    peerMap[targetKey] = currentRecord.copy(peer = updatedPeer)
                    _discoveredPeers.value = peerMap.values.map { it.peer }
                    LayoverFileLogger.log("Updated peer avatar in discovery list for Key=$mapKey (${avatarBytes.size} bytes, digest=$newDigest, changed=$digestChanged)")
                }
            } else {
                LayoverFileLogger.log("Avatar fetch returned invalid/undecodable image (${avatarBytes.size} bytes) for Key=$mapKey; not caching.")
            }
        }
    }

    /**
     * Caches and propagates compact avatar bytes received over an active GATT chat session
     * (`PROFILE_SYNC`), where background avatar GATT probes in [maybeFetchAvatar] are skipped.
     * Ensures subsequent BLE scan emissions preserve the latest avatar instead of reverting.
     */
    fun updatePeerAvatarFromProfileSync(
        peerId: String,
        avatarBytes: ByteArray,
        extraAliases: Collection<String> = emptyList(),
        validateBitmap: Boolean = true
    ): Boolean {
        if (avatarBytes.isEmpty()) return false
        if (validateBitmap && !isValidDecodedAvatar(avatarBytes)) {
            LayoverFileLogger.log(
                "Ignoring invalid/undecodable avatar bytes from PROFILE_SYNC for peerId=$peerId (${avatarBytes.size} bytes)."
            )
            return false
        }

        val derivedInstanceId = peerId.takeIf { it.startsWith("dev_", ignoreCase = true) }
            ?.let { LayoverBlePayloadEncoder.getInstanceIdHex(it) }

        val seedAliases = LinkedHashSet<String>()
        fun addSeed(raw: String?) {
            val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return
            seedAliases.add(clean)
            PeerAliasRegistry.resolveAliases(clean).forEach { resolved ->
                val trimmed = resolved.trim()
                if (trimmed.isNotEmpty()) seedAliases.add(trimmed)
            }
        }

        addSeed(peerId)
        addSeed(derivedInstanceId)
        extraAliases.forEach { addSeed(it) }

        val matchingEntries = peerMap.entries.filter { entry ->
            seedAliases.any { alias ->
                entry.key.equals(alias, ignoreCase = true) ||
                    entry.value.peer.id.equals(alias, ignoreCase = true) ||
                    entry.value.peer.handle.equals(alias, ignoreCase = true) ||
                    entry.value.device.address.equals(alias, ignoreCase = true) ||
                    (entry.value.peer.displayName.isNotBlank() &&
                        entry.value.peer.displayName.equals(alias, ignoreCase = true))
            }
        }

        val allAliases = LinkedHashSet<String>(seedAliases)
        matchingEntries.forEach { entry ->
            allAliases.add(entry.key)
            if (entry.value.peer.id.isNotBlank()) allAliases.add(entry.value.peer.id)
            if (entry.value.peer.handle.isNotBlank()) allAliases.add(entry.value.peer.handle)
            if (entry.value.device.address.isNotBlank()) allAliases.add(entry.value.device.address)
            PeerAliasRegistry.resolveAliases(entry.key).forEach { if (it.isNotBlank()) allAliases.add(it) }
        }

        val newDigest = computeAvatarDigest(avatarBytes)
        val avatarCopy = avatarBytes.copyOf()
        allAliases.forEach { alias ->
            inFlightAvatarKeys.remove(alias)
            fetchedAvatarKeys.add(alias)
            cachedAvatarsByKey[alias] = avatarCopy
            avatarVersionByKey[alias] = newDigest
        }

        if (matchingEntries.isNotEmpty()) {
            matchingEntries.forEach { entry ->
                val updatedPeer = entry.value.peer.copy(
                    avatar = entry.value.peer.avatar.copy(avatarBase64OrBytes = avatarCopy)
                )
                peerMap[entry.key] = entry.value.copy(peer = updatedPeer)
            }
            _discoveredPeers.value = peerMap.values.map { it.peer }
        }

        LayoverFileLogger.log(
            "Updated peer avatar cache from PROFILE_SYNC: peerId=$peerId, bytes=${avatarCopy.size}, " +
                "digest=$newDigest, matchedPeers=${matchingEntries.size}, aliases=${allAliases.size}"
        )
        return true
    }

    fun getCachedAvatarBytes(peerKey: String): ByteArray? {
        val candidates = (PeerAliasRegistry.resolveAliases(peerKey) + peerKey)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return candidates.firstNotNullOfOrNull { key ->
            cachedAvatarsByKey[key]
                ?: cachedAvatarsByKey.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
        }
    }

    fun updatePeerStatus(peerId: String, newStatus: ConnectionStatus) {
        val aliases = PeerAliasRegistry.resolveAliases(peerId) + peerId
        val matchingEntries = peerMap.entries.filter { entry ->
            aliases.any { key ->
                entry.key.equals(key, ignoreCase = true) ||
                    entry.value.peer.id.equals(key, ignoreCase = true) ||
                    entry.value.peer.handle.equals(key, ignoreCase = true) ||
                    entry.value.device.address.equals(key, ignoreCase = true) ||
                    (entry.value.peer.displayName.isNotBlank() && entry.value.peer.displayName.equals(key, ignoreCase = true))
            }
        }
        if (matchingEntries.isNotEmpty()) {
            var updatedAny = false
            matchingEntries.forEach { entry ->
                val updated = entry.value.peer.copy(status = newStatus)
                peerMap[entry.key] = entry.value.copy(peer = updated)
                updatedAny = true
            }
            if (updatedAny) {
                _discoveredPeers.value = peerMap.values.map { it.peer }
            }
        }
    }

    fun cleanup() {
        stopAdvertising()
        stopScanning()
        fetchedAvatarKeys.clear()
        inFlightAvatarKeys.clear()
        cachedAvatarsByKey.clear()
        avatarVersionByKey.clear()
        lastAvatarFetchTimeByKey.clear()
        pruneJob?.cancel()
    }
}
