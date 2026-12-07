package com.intj.layover

import android.content.SharedPreferences
import androidx.compose.ui.geometry.Offset
import com.intj.layover.backup.LayoverBackupManager
import com.intj.layover.ble.LayoverAppRuntime
import com.intj.layover.model.ChatMessage
import com.intj.layover.model.ConnectionStatus
import com.intj.layover.model.GenderOption
import com.intj.layover.model.LayoverUiState
import com.intj.layover.model.NearbyPeer
import com.intj.layover.model.PeerPresence
import com.intj.layover.model.UserProfile
import com.intj.layover.ui.screens.BACKGROUND_MAX_LONG_EDGE_PX
import com.intj.layover.ui.screens.BACKGROUND_MAX_SHORT_EDGE_PX
import com.intj.layover.ui.screens.clampBackgroundPanOffset
import com.intj.layover.ui.screens.computeBackgroundOutputSize
import com.intj.layover.ui.screens.computeBackgroundViewportGeometry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CustomBackgroundTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun computeBackgroundViewportGeometry_coversViewportAtZeroNinetyAndFortyFiveDegrees() {
        // Portrait viewport (1080 x 2400) with landscape image (2400 x 1080)
        val atZero = computeBackgroundViewportGeometry(
            srcWidth = 2400f,
            srcHeight = 1080f,
            viewportWidth = 1080f,
            viewportHeight = 2400f,
            zoom = 1f,
            rotationDegrees = 0f
        )
        assertEquals(2400f / 1080f, atZero.coverScale, 0.001f)
        assertTrue(atZero.scaledWidth >= 1080f)
        assertEquals(2400f, atZero.scaledHeight, 0.5f)

        // Rotating 90 degrees aligns 2400x1080 perfectly to 1080x2400 with coverScale == 1f
        val atNinety = computeBackgroundViewportGeometry(
            srcWidth = 2400f,
            srcHeight = 1080f,
            viewportWidth = 1080f,
            viewportHeight = 2400f,
            zoom = 1f,
            rotationDegrees = 90f
        )
        assertEquals(1f, atNinety.coverScale, 0.001f)
        assertEquals(2400f, atNinety.scaledWidth, 0.5f)
        assertEquals(1080f, atNinety.scaledHeight, 0.5f)

        // At 45 degrees, rotated image still covers all 4 viewport corners
        val atFortyFive = computeBackgroundViewportGeometry(
            srcWidth = 1080f,
            srcHeight = 2400f,
            viewportWidth = 1080f,
            viewportHeight = 2400f,
            zoom = 1f,
            rotationDegrees = 45f
        )
        assertTrue(atFortyFive.scaledWidth >= atFortyFive.requiredLocalWidth - 0.1f)
        assertTrue(atFortyFive.scaledHeight >= atFortyFive.requiredLocalHeight - 0.1f)

        // Zoom clamps cleanly to [1f, 5f]
        val clampedHigh = computeBackgroundViewportGeometry(
            srcWidth = 1080f,
            srcHeight = 2400f,
            viewportWidth = 1080f,
            viewportHeight = 2400f,
            zoom = 12f,
            rotationDegrees = 0f
        )
        assertEquals(1080f * 5f, clampedHigh.scaledWidth, 0.5f)
    }

    @Test
    fun clampBackgroundPanOffset_restrictsPanWithinImageBoundsAtZeroAndNinetyDegrees() {
        // Exact match at zoom = 1f -> zero pan allowed
        val zeroSlack = clampBackgroundPanOffset(
            rawPan = Offset(250f, -400f),
            srcWidth = 1080f,
            srcHeight = 2400f,
            viewportWidth = 1080f,
            viewportHeight = 2400f,
            zoom = 1f,
            rotationDegrees = 0f
        )
        assertEquals(0f, zeroSlack.x, 0.01f)
        assertEquals(0f, zeroSlack.y, 0.01f)

        // At zoom = 2f on 1080x2400 -> scaled is 2160x4800, max pan is (540, 1200)
        val zoomedClamp = clampBackgroundPanOffset(
            rawPan = Offset(900f, -2000f),
            srcWidth = 1080f,
            srcHeight = 2400f,
            viewportWidth = 1080f,
            viewportHeight = 2400f,
            zoom = 2f,
            rotationDegrees = 0f
        )
        assertEquals(540f, zoomedClamp.x, 0.1f)
        assertEquals(-1200f, zoomedClamp.y, 0.1f)

        // Landscape 2400x1080 rotated 90 deg on 1080x2400 viewport at zoom = 2f -> max screen pan (540, 1200)
        val rotatedClamp = clampBackgroundPanOffset(
            rawPan = Offset(-999f, 1999f),
            srcWidth = 2400f,
            srcHeight = 1080f,
            viewportWidth = 1080f,
            viewportHeight = 2400f,
            zoom = 2f,
            rotationDegrees = 90f
        )
        assertEquals(-540f, rotatedClamp.x, 0.5f)
        assertEquals(1200f, rotatedClamp.y, 0.5f)
    }

    @Test
    fun computeBackgroundOutputSize_preservesAspectRatioAndCapsEdges() {
        // High-DPI tall phone (1440 x 3120) -> capped to 1080 short edge
        val highDpi = computeBackgroundOutputSize(1440, 3120)
        assertEquals(BACKGROUND_MAX_SHORT_EDGE_PX, highDpi.first)
        assertEquals(2340, highDpi.second)
        assertTrue(highDpi.second <= BACKGROUND_MAX_LONG_EDGE_PX)

        // Standard 1080 x 2400 -> unchanged
        val standard = computeBackgroundOutputSize(1080, 2400)
        assertEquals(1080 to 2400, standard)

        // Smaller screen (720 x 1280) -> never upscaled
        val small = computeBackgroundOutputSize(720, 1280)
        assertEquals(720 to 1280, small)

        // Ultra-tall screen (1080 x 3000) -> capped by long edge (2400)
        val ultraTall = computeBackgroundOutputSize(1080, 3000)
        assertEquals(864, ultraTall.first)
        assertEquals(BACKGROUND_MAX_LONG_EDGE_PX, ultraTall.second)
    }

    @Test
    fun customBackgroundPersistence_writeHydrateReplaceAndClear_roundTripsCleanly() {
        val fakeFilesDir = tempFolder.newFolder("files")
        val initialBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 4)

        // Before saving -> target file does not exist and hydration returns null
        val targetPath = LayoverAppRuntime.customBackgroundFile(fakeFilesDir)
        assertFalse(targetPath.exists())
        assertEquals("layover_background", targetPath.parentFile?.name)
        assertEquals("app_background.jpg", targetPath.name)
        assertEquals(
            null to 0L,
            LayoverAppRuntime.resolveHydratedCustomBackground(targetPath.absolutePath, 1234L)
        )

        // Save creates parent dir and writes bytes
        val saved = LayoverAppRuntime.writeCustomBackgroundBytes(fakeFilesDir, initialBytes)
        assertNotNull(saved)
        assertEquals(targetPath.absolutePath, saved!!.absolutePath)
        assertTrue(saved.exists())
        assertArrayEquals(initialBytes, saved.readBytes())

        // Hydration succeeds when file exists
        val hydrated = LayoverAppRuntime.resolveHydratedCustomBackground(saved.absolutePath, 999_001L)
        assertEquals(saved.absolutePath, hydrated.first)
        assertEquals(999_001L, hydrated.second)

        // Replacing overwrites cleanly
        val replacedBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 9, 8, 7, 6, 5)
        val replaced = LayoverAppRuntime.writeCustomBackgroundBytes(fakeFilesDir, replacedBytes)
        assertNotNull(replaced)
        assertArrayEquals(replacedBytes, replaced!!.readBytes())

        // Clearing deletes the file and subsequent hydration resets to null
        assertTrue(LayoverAppRuntime.deleteCustomBackgroundFile(fakeFilesDir))
        assertFalse(saved.exists())
        val afterClear = LayoverAppRuntime.resolveHydratedCustomBackground(saved.absolutePath, 999_002L)
        assertNull(afterClear.first)
        assertEquals(0L, afterClear.second)
    }

    @Test
    fun logoutCleanup_clearsCustomBackgroundMediaPrefsAndResetsUiState() {
        val fakeFilesDir = tempFolder.newFolder("logout_files")
        val fakeCacheDir = tempFolder.newFolder("logout_cache")

        // Populate custom background, avatars, chat photos, DP cache, and temp cache files
        val bgFile = LayoverAppRuntime.writeCustomBackgroundBytes(fakeFilesDir, byteArrayOf(1, 2, 3, 4))!!
        val peerAvatarFile = File(File(fakeFilesDir, "layover_avatars").apply { mkdirs() }, "alex_99.jpg").apply {
            writeBytes(byteArrayOf(5, 6, 7))
        }
        val chatPhotoFile = File(File(fakeFilesDir, LayoverBackupManager.PHOTOS_DIR_NAME).apply { mkdirs() }, "ph_abc.jpg").apply {
            writeBytes(byteArrayOf(8, 9, 10))
        }
        val dpCacheFile = File(File(fakeFilesDir, "layover_dp_cache").apply { mkdirs() }, "self_cropped_full_dp_v2.jpg").apply {
            writeBytes(byteArrayOf(11, 12, 13))
        }
        val tempCacheFile = File(fakeCacheDir, "tmp_upload.jpg").apply {
            writeBytes(byteArrayOf(14, 15))
        }

        assertTrue(bgFile.exists())
        assertTrue(peerAvatarFile.exists())
        assertTrue(chatPhotoFile.exists())
        assertTrue(dpCacheFile.exists())
        assertTrue(tempCacheFile.exists())

        // 1. Wipe all local media directories & caches
        LayoverAppRuntime.wipeLocalUserStorageDirectories(fakeFilesDir, fakeCacheDir)
        assertFalse(bgFile.exists())
        assertFalse(peerAvatarFile.exists())
        assertFalse(chatPhotoFile.exists())
        assertFalse(dpCacheFile.exists())
        assertFalse(tempCacheFile.exists())
        assertEquals(
            null to 0L,
            LayoverAppRuntime.resolveHydratedCustomBackground(bgFile.absolutePath, 555L)
        )

        // 2. Clear SharedPreferences while preserving device_id and setting username_set = false
        val fakePrefs = InMemorySharedPreferences().apply {
            edit()
                .putString("device_id", "dev_keep1234")
                .putBoolean("username_set", true)
                .putString("display_name", "Balaji")
                .putInt("age", 27)
                .putString(LayoverAppRuntime.KEY_CUSTOM_BACKGROUND_PATH, bgFile.absolutePath)
                .putLong(LayoverAppRuntime.KEY_CUSTOM_BACKGROUND_UPDATED_AT, 555L)
                .putString(LayoverBackupManager.KEY_BACKUP_KEY_B64, "SECRET_KEY")
                .putStringSet("blocked_peer_ids", setOf("dev_blocked"))
                .commit()
        }
        LayoverAppRuntime.clearUserSharedPreferences(fakePrefs, preservedDeviceId = "dev_keep1234")
        assertEquals("dev_keep1234", fakePrefs.getString("device_id", null))
        assertFalse(fakePrefs.getBoolean("username_set", true))
        assertNull(fakePrefs.getString("display_name", null))
        assertNull(fakePrefs.getString(LayoverAppRuntime.KEY_CUSTOM_BACKGROUND_PATH, null))
        assertEquals(0L, fakePrefs.getLong(LayoverAppRuntime.KEY_CUSTOM_BACKGROUND_UPDATED_AT, 0L))
        assertNull(fakePrefs.getString(LayoverBackupManager.KEY_BACKUP_KEY_B64, null))
        assertTrue(fakePrefs.getStringSet("blocked_peer_ids", null).orEmpty().isEmpty())

        // 3. Reset in-memory LayoverUiState completely
        val populatedState = LayoverUiState(
            userProfile = UserProfile(
                displayName = "Balaji",
                handle = "dev_keep1234",
                gender = GenderOption.FEMALE,
                age = 27,
                avatarBytes = byteArrayOf(1, 2, 3),
                compactTransferAvatarBytes = byteArrayOf(1, 2),
                fullResAvatarFilePath = dpCacheFile.absolutePath,
                fullResAvatarSha256 = "abc123",
                isVisibleToNearby = true,
                onlineKey = "Balaji_07",
                onlinePublicKey = "PUB_KEY"
            ),
            nearbyPeers = listOf(NearbyPeer(id = "dev_peer1", displayName = "Alex", status = ConnectionStatus.ACCEPTED)),
            peerPresence = mapOf("dev_peer1" to PeerPresence(isOnline = true, lastSeenMillis = 1000L)),
            chatMessages = mapOf(
                "dev_peer1" to listOf(
                    ChatMessage(id = "m1", senderId = "dev_peer1", text = "Hi", isOutgoing = false)
                )
            ),
            unreadCountsByPeerId = mapOf("dev_peer1" to 2),
            blockedPeerIds = setOf("dev_blocked"),
            mutedPeerIds = setOf("dev_muted"),
            isScanning = true,
            searchQuery = "alex",
            isSearchActive = true,
            customBackgroundPath = bgFile.absolutePath,
            customBackgroundVersion = 555L,
            lastBackupAtMillis = 999_999L
        )

        val resetState = LayoverAppRuntime.buildLoggedOutUiState(populatedState, localDeviceId = "dev_keep1234")
        assertNull(resetState.customBackgroundPath)
        assertEquals(0L, resetState.customBackgroundVersion)
        assertEquals("", resetState.userProfile.displayName)
        assertEquals("dev_keep1234", resetState.userProfile.handle)
        assertNull(resetState.userProfile.age)
        assertNull(resetState.userProfile.avatarBytes)
        assertNull(resetState.userProfile.compactTransferAvatarBytes)
        assertNull(resetState.userProfile.fullResAvatarFilePath)
        assertNull(resetState.userProfile.onlineKey)
        assertNull(resetState.userProfile.onlinePublicKey)
        assertFalse(resetState.userProfile.isVisibleToNearby)
        assertTrue(resetState.nearbyPeers.isEmpty())
        assertTrue(resetState.peerPresence.isEmpty())
        assertTrue(resetState.chatMessages.isEmpty())
        assertTrue(resetState.unreadCountsByPeerId.isEmpty())
        assertTrue(resetState.blockedPeerIds.isEmpty())
        assertTrue(resetState.mutedPeerIds.isEmpty())
        assertFalse(resetState.isScanning)
        assertEquals("", resetState.searchQuery)
        assertFalse(resetState.isSearchActive)
        assertNull(resetState.lastBackupAtMillis)
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private var clearRequested = false
            private val pending = LinkedHashMap<String, Any?>()
            private val removed = LinkedHashSet<String>()

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removed.add(key) }
            override fun clear() = apply { clearRequested = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearRequested) data.clear()
                removed.forEach { data.remove(it) }
                pending.forEach { (k, v) ->
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }
}
