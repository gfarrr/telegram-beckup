package com.example.data.prefs

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "gfar_backup_preferences")
private val Context.workerInternalDataStore by preferencesDataStore(name = "gfar_worker_internal_state")

enum class NetworkPolicyMode(val label: String, val description: String) {
    WIFI_ONLY("Wi-Fi saja", "Hanya mencadangkan saat terhubung ke Wi-Fi (tanpa kuota seluler)"),
    CELLULAR_ONLY("Data seluler saja", "Hanya mencadangkan saat menggunakan jaringan data seluler"),
    WIFI_AND_CELLULAR("Wi-Fi + data seluler", "Menggunakan jaringan aktif apa pun yang tersedia")
}

/**
 * Konfigurasi terpusat Kecepatan Upload untuk seluruh jalur antrean upload (manual maupun Auto Backup).
 * Terintegrasi dengan pengaturan jumlah upload bersamaan (1..5 file) dan tetap mematuhi
 * batas rate limit Telegram Bot API (termasuk HTTP 429 retry_after serta retry bertahap).
 */
enum class UploadSpeedMode(
    val label: String,
    val badgeLabel: String,
    val description: String,
    val interChunkDelayMs: Long,
    val interItemDelayMs: Long,
    val baseRetryDelaySeconds: Long,
    val retryAfterSafetyBufferSeconds: Long,
    val slotStaggerDelayMs: Long = 0L,
    val ioBufferSizeBytes: Int = 256 * 1024,
    val streamPacingDelayMs: Long = 0L,
    val maxRetryAttempts: Int = 5,
    val maxConcurrentUploads: Int = 5
) {
    LAMBAT(
        label = "Lambat",
        badgeLabel = "Lambat (Hemat Bandwidth)",
        description = "Pembatasan laju request dan throttling stream (buffer 128 KB, jeda 1,2 dtk antar bagian, 1,5 dtk antar file) khusus untuk menghemat bandwidth pada koneksi terbatas.",
        interChunkDelayMs = 1_200L,
        interItemDelayMs = 1_500L,
        baseRetryDelaySeconds = 15L,
        retryAfterSafetyBufferSeconds = 3L,
        slotStaggerDelayMs = 300L,
        ioBufferSizeBytes = 128 * 1024,
        streamPacingDelayMs = 4L
    ),
    SEDANG(
        label = "Sedang",
        badgeLabel = "Sedang (Default)",
        description = "Konfigurasi seimbang tanpa pembatasan stream (buffer 512 KB, jeda ringan 50 ms antar bagian, 80 ms antar file) agar tetap kencang namun ramah rate limit.",
        interChunkDelayMs = 50L,
        interItemDelayMs = 80L,
        baseRetryDelaySeconds = 8L,
        retryAfterSafetyBufferSeconds = 2L,
        slotStaggerDelayMs = 0L,
        ioBufferSizeBytes = 512 * 1024,
        streamPacingDelayMs = 0L
    ),
    CEPAT(
        label = "Cepat",
        badgeLabel = "Cepat (Optimal)",
        description = "Kecepatan penuh tanpa jeda maupun pembatasan stream (buffer turbo 1 MB, paralel penuh) dengan tetap mematuhi rate limit HTTP 429 Telegram.",
        interChunkDelayMs = 0L,
        interItemDelayMs = 0L,
        baseRetryDelaySeconds = 4L,
        retryAfterSafetyBufferSeconds = 1L,
        slotStaggerDelayMs = 0L,
        ioBufferSizeBytes = 1024 * 1024,
        streamPacingDelayMs = 0L
    );

    /**
     * Menghitung durasi tunggu retry bertahap (exponential backoff) atau berdasarkan nilai
     * retry_after dari respons HTTP 429 Telegram Bot API.
     */
    fun computeRetryDelaySeconds(retryCount: Int, retryAfterHeaderSeconds: Int? = null): Long {
        if (retryAfterHeaderSeconds != null && retryAfterHeaderSeconds > 0) {
            return (retryAfterHeaderSeconds.toLong() + retryAfterSafetyBufferSeconds).coerceIn(1L, 3600L)
        }
        val safeAttempt = retryCount.coerceIn(0, 4)
        return ((1L shl safeAttempt) * baseRetryDelaySeconds).coerceIn(baseRetryDelaySeconds, 300L)
    }

    /**
     * Menentukan jumlah upload bersamaan efektif berdasarkan pilihan pengguna (1..5)
     * serta kondisi perangkat (memori bebas) dan kualitas koneksi.
     */
    fun resolveEffectiveConcurrency(
        userConfiguredConcurrency: Int,
        isLowMemory: Boolean = false,
        isSlowConnection: Boolean = false
    ): Int {
        val clamped = userConfiguredConcurrency.coerceIn(1, 5)
        if (isLowMemory) return 1
        if (isSlowConnection) {
            return when (this) {
                LAMBAT -> 1
                SEDANG -> clamped.coerceAtMost(2)
                CEPAT -> clamped.coerceAtMost(3)
            }
        }
        return clamped
    }
}

/**
 * Opsi penghapusan cache pratinjau otomatis sesuai pengaturan pengguna:
 * "Off", "5 menit", "15 menit", "30 menit", "1 jam", "5 jam", "24 jam".
 */
enum class AutoClearCacheInterval(val label: String, val intervalMillis: Long) {
    OFF("Off", 0L),
    MIN_5("5 menit", 5 * 60_000L),
    MIN_15("15 menit", 15 * 60_000L),
    MIN_30("30 menit", 30 * 60_000L),
    HOUR_1("1 jam", 60 * 60_000L),
    HOUR_5("5 jam", 5 * 3_600_000L),
    HOUR_24("24 jam", 24 * 3_600_000L)
}

data class MediaStoreVolumeCheckpoint(
    val volumeName: String,
    val mediaStoreVersion: String = "",
    val lastGenerationAdded: Long = 0L,
    val lastGenerationModified: Long = 0L,
    val lastDateAddedSec: Long = 0L,
    val lastDateModifiedSec: Long = 0L,
    val lastMaxMediaId: Long = 0L,
    val initialBaselineEstablished: Boolean = false,
    val updatedAtMillis: Long = 0L
) {
    fun serialize(): String {
        val safeVersion = mediaStoreVersion.replace("|", "_")
        return listOf(
            volumeName.replace("|", "_"),
            safeVersion,
            lastGenerationAdded.toString(),
            lastGenerationModified.toString(),
            lastDateAddedSec.toString(),
            lastDateModifiedSec.toString(),
            lastMaxMediaId.toString(),
            if (initialBaselineEstablished) "1" else "0",
            updatedAtMillis.toString()
        ).joinToString("|")
    }

    companion object {
        fun deserialize(volumeName: String, raw: String?): MediaStoreVolumeCheckpoint {
            if (raw.isNullOrBlank()) return MediaStoreVolumeCheckpoint(volumeName = volumeName)
            val parts = raw.split("|")
            if (parts.size < 9) return MediaStoreVolumeCheckpoint(volumeName = volumeName)
            return MediaStoreVolumeCheckpoint(
                volumeName = parts[0].ifBlank { volumeName },
                mediaStoreVersion = parts[1],
                lastGenerationAdded = parts[2].toLongOrNull() ?: 0L,
                lastGenerationModified = parts[3].toLongOrNull() ?: 0L,
                lastDateAddedSec = parts[4].toLongOrNull() ?: 0L,
                lastDateModifiedSec = parts[5].toLongOrNull() ?: 0L,
                lastMaxMediaId = parts[6].toLongOrNull() ?: 0L,
                initialBaselineEstablished = parts[7] == "1",
                updatedAtMillis = parts[8].toLongOrNull() ?: 0L
            )
        }
    }
}

@Immutable
data class BackupSettingsState(
    val autoBackupEnabled: Boolean = true,
    val backupPhotos: Boolean = true,
    val backupVideos: Boolean = true,
    val backupDocuments: Boolean = true,
    val networkPolicy: NetworkPolicyMode = NetworkPolicyMode.WIFI_AND_CELLULAR,
    val uploadSpeedMode: UploadSpeedMode = UploadSpeedMode.SEDANG,
    val maxConcurrentUploads: Int = 1,
    val deferLargeFilesOnCellular: Boolean = false,
    val requireCharging: Boolean = false,
    val pauseOnLowBattery: Boolean = false,
    val forwardLogsToTelegram: Boolean = true,
    val chunkSizeMiB: Int = 15,
    val darkThemeMode: String = "DARK", // DARK, LIGHT, SYSTEM
    val themeColorPreset: String = "AURORA", // AURORA, EMERALD_GOLD, ROSE_VIOLET, SUNSET_AMBER, FOREST_TEAL, OCEAN_BLUE
    val autoClearCacheInterval: AutoClearCacheInterval = AutoClearCacheInterval.OFF,
    val lastCacheClearedAt: Long = 0L,
    val lastCatalogSnapshotAt: Long = 0L,
    val lastReconciliationAt: Long = 0L,
    val deletedHiddenUris: Set<String> = emptySet(),
    val deletedLocalOnlyUris: Set<String> = emptySet(),
    val activityHistoryClearedAtMillis: Long = 0L,
    val dismissedActivityItemKeys: Set<String> = emptySet()
)

class AppPreferencesRepository(private val context: Context) {

    @Volatile
    private var latestCachedSnapshot: BackupSettingsState = BackupSettingsState()

    private val hasHydratedSnapshot = java.util.concurrent.atomic.AtomicBoolean(false)

    private val cachedVolumeCheckpoints = java.util.concurrent.ConcurrentHashMap<String, MediaStoreVolumeCheckpoint>()

    private object Keys {
        val AUTO_BACKUP_ENABLED = booleanPreferencesKey("auto_backup_enabled_v3")
        val BACKUP_PHOTOS = booleanPreferencesKey("backup_photos_v3")
        val BACKUP_VIDEOS = booleanPreferencesKey("backup_videos_v3")
        val BACKUP_DOCUMENTS = booleanPreferencesKey("backup_documents_v3")
        val NETWORK_POLICY = stringPreferencesKey("network_policy_v3")
        val UPLOAD_SPEED_MODE = stringPreferencesKey("upload_speed_mode")
        val MAX_CONCURRENT_UPLOADS = intPreferencesKey("max_concurrent_uploads")
        val DEFER_LARGE_ON_CELLULAR = booleanPreferencesKey("defer_large_on_cellular_v3")
        val REQUIRE_CHARGING = booleanPreferencesKey("require_charging_v3")
        val PAUSE_ON_LOW_BATTERY = booleanPreferencesKey("pause_on_low_battery_v3")
        val FORWARD_LOGS_TO_TELEGRAM = booleanPreferencesKey("forward_logs_to_telegram")
        val CHUNK_SIZE_MIB = intPreferencesKey("chunk_size_mib")
        val DARK_THEME_MODE = stringPreferencesKey("dark_theme_mode")
        val THEME_COLOR_PRESET = stringPreferencesKey("theme_color_preset")
        val AUTO_CLEAR_CACHE_INTERVAL = stringPreferencesKey("auto_clear_cache_interval")
        val LAST_CACHE_CLEARED_AT = longPreferencesKey("last_cache_cleared_at")
        val LAST_CATALOG_SNAPSHOT_AT = longPreferencesKey("last_catalog_snapshot_at")
        val LAST_RECONCILIATION_AT = longPreferencesKey("last_reconciliation_at")
        val DELETED_HIDDEN_URIS = stringSetPreferencesKey("deleted_hidden_uris")
        val DELETED_LOCAL_ONLY_URIS = stringSetPreferencesKey("deleted_local_only_uris")
        val ACTIVITY_HISTORY_CLEARED_AT = longPreferencesKey("activity_history_cleared_at")
        val DISMISSED_ACTIVITY_ITEM_KEYS = stringSetPreferencesKey("dismissed_activity_item_keys")
        val PERSISTED_PENDING_MEDIA_URIS = stringSetPreferencesKey("persisted_pending_media_uris_v3")
        val PERSISTED_DIRTY_MEDIA_EVENT = booleanPreferencesKey("persisted_dirty_media_event_v4")
        val PERSISTED_DIRTY_SAF_TREES = stringSetPreferencesKey("persisted_dirty_saf_trees_v4")

        fun mediaStoreCheckpointKey(volumeName: String) =
            stringPreferencesKey("mediastore_checkpoint_v3_${volumeName.lowercase()}")
    }

    private fun mapPreferences(prefs: androidx.datastore.preferences.core.Preferences): BackupSettingsState {
        val modeName = prefs[Keys.NETWORK_POLICY] ?: NetworkPolicyMode.WIFI_AND_CELLULAR.name
        val networkMode = runCatching { NetworkPolicyMode.valueOf(modeName) }
            .getOrDefault(NetworkPolicyMode.WIFI_AND_CELLULAR)

        val speedName = prefs[Keys.UPLOAD_SPEED_MODE] ?: UploadSpeedMode.SEDANG.name
        val speedMode = runCatching { UploadSpeedMode.valueOf(speedName) }
            .getOrDefault(UploadSpeedMode.SEDANG)

        val cacheIntervalName = prefs[Keys.AUTO_CLEAR_CACHE_INTERVAL] ?: AutoClearCacheInterval.OFF.name
        val cacheInterval = runCatching { AutoClearCacheInterval.valueOf(cacheIntervalName) }
            .getOrDefault(AutoClearCacheInterval.OFF)

        return BackupSettingsState(
            autoBackupEnabled = prefs[Keys.AUTO_BACKUP_ENABLED] ?: true,
            backupPhotos = prefs[Keys.BACKUP_PHOTOS] ?: true,
            backupVideos = prefs[Keys.BACKUP_VIDEOS] ?: true,
            backupDocuments = prefs[Keys.BACKUP_DOCUMENTS] ?: true,
            networkPolicy = networkMode,
            uploadSpeedMode = speedMode,
            maxConcurrentUploads = (prefs[Keys.MAX_CONCURRENT_UPLOADS] ?: 1).coerceIn(1, 5),
            deferLargeFilesOnCellular = prefs[Keys.DEFER_LARGE_ON_CELLULAR] ?: false,
            requireCharging = prefs[Keys.REQUIRE_CHARGING] ?: false,
            pauseOnLowBattery = prefs[Keys.PAUSE_ON_LOW_BATTERY] ?: false,
            forwardLogsToTelegram = prefs[Keys.FORWARD_LOGS_TO_TELEGRAM] ?: true,
            chunkSizeMiB = (prefs[Keys.CHUNK_SIZE_MIB] ?: 15).coerceIn(5, 19),
            darkThemeMode = prefs[Keys.DARK_THEME_MODE] ?: "DARK",
            themeColorPreset = prefs[Keys.THEME_COLOR_PRESET] ?: "AURORA",
            autoClearCacheInterval = cacheInterval,
            lastCacheClearedAt = prefs[Keys.LAST_CACHE_CLEARED_AT] ?: 0L,
            lastCatalogSnapshotAt = prefs[Keys.LAST_CATALOG_SNAPSHOT_AT] ?: 0L,
            lastReconciliationAt = prefs[Keys.LAST_RECONCILIATION_AT] ?: 0L,
            deletedHiddenUris = prefs[Keys.DELETED_HIDDEN_URIS] ?: emptySet(),
            deletedLocalOnlyUris = prefs[Keys.DELETED_LOCAL_ONLY_URIS] ?: emptySet(),
            activityHistoryClearedAtMillis = prefs[Keys.ACTIVITY_HISTORY_CLEARED_AT] ?: 0L,
            dismissedActivityItemKeys = prefs[Keys.DISMISSED_ACTIVITY_ITEM_KEYS] ?: emptySet()
        )
    }

    val settingsFlow: Flow<BackupSettingsState> = context.dataStore.data
        .map { prefs ->
            mapPreferences(prefs).also {
                latestCachedSnapshot = it
                hasHydratedSnapshot.set(true)
            }
        }
        .distinctUntilChanged()

    fun getCachedSnapshot(): BackupSettingsState = latestCachedSnapshot

    fun getOrHydrateCachedSnapshot(): BackupSettingsState {
        if (hasHydratedSnapshot.get() ||
            android.os.Build.FINGERPRINT.equals("robolectric", ignoreCase = true) ||
            android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        ) {
            return latestCachedSnapshot
        }
        return runCatching {
            kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                getSnapshot()
            }
        }.getOrDefault(latestCachedSnapshot)
    }

    suspend fun getSnapshot(): BackupSettingsState = settingsFlow.first().also {
        latestCachedSnapshot = it
        hasHydratedSnapshot.set(true)
    }

    suspend fun setAutoBackupEnabled(enabled: Boolean) {
        latestCachedSnapshot = latestCachedSnapshot.copy(autoBackupEnabled = enabled)
        context.dataStore.edit { prefs ->
            prefs[Keys.AUTO_BACKUP_ENABLED] = enabled
            latestCachedSnapshot = mapPreferences(prefs)
        }
    }

    suspend fun setCategoryEnabled(photos: Boolean? = null, videos: Boolean? = null, documents: Boolean? = null) {
        context.dataStore.edit { prefs ->
            photos?.let { prefs[Keys.BACKUP_PHOTOS] = it }
            videos?.let { prefs[Keys.BACKUP_VIDEOS] = it }
            documents?.let { prefs[Keys.BACKUP_DOCUMENTS] = it }
            latestCachedSnapshot = mapPreferences(prefs)
        }
    }

    suspend fun setNetworkPolicy(mode: NetworkPolicyMode) {
        latestCachedSnapshot = latestCachedSnapshot.copy(networkPolicy = mode)
        context.dataStore.edit { prefs ->
            prefs[Keys.NETWORK_POLICY] = mode.name
            latestCachedSnapshot = mapPreferences(prefs)
        }
    }

    suspend fun setUploadSpeedMode(mode: UploadSpeedMode) {
        latestCachedSnapshot = latestCachedSnapshot.copy(uploadSpeedMode = mode)
        context.dataStore.edit { prefs ->
            prefs[Keys.UPLOAD_SPEED_MODE] = mode.name
            latestCachedSnapshot = mapPreferences(prefs)
        }
    }

    suspend fun setMaxConcurrentUploads(concurrency: Int) {
        val clamped = concurrency.coerceIn(1, 5)
        latestCachedSnapshot = latestCachedSnapshot.copy(maxConcurrentUploads = clamped)
        context.dataStore.edit { prefs ->
            prefs[Keys.MAX_CONCURRENT_UPLOADS] = clamped
            latestCachedSnapshot = mapPreferences(prefs)
        }
    }

    suspend fun setConstraints(
        deferLargeOnCellular: Boolean? = null,
        requireCharging: Boolean? = null,
        pauseOnLowBattery: Boolean? = null
    ) {
        context.dataStore.edit { prefs ->
            deferLargeOnCellular?.let { prefs[Keys.DEFER_LARGE_ON_CELLULAR] = it }
            requireCharging?.let { prefs[Keys.REQUIRE_CHARGING] = it }
            pauseOnLowBattery?.let { prefs[Keys.PAUSE_ON_LOW_BATTERY] = it }
            latestCachedSnapshot = mapPreferences(prefs)
        }
    }

    suspend fun setForwardLogsToTelegram(enabled: Boolean) {
        latestCachedSnapshot = latestCachedSnapshot.copy(forwardLogsToTelegram = enabled)
        context.dataStore.edit { prefs ->
            prefs[Keys.FORWARD_LOGS_TO_TELEGRAM] = enabled
            latestCachedSnapshot = mapPreferences(prefs)
        }
    }

    suspend fun setChunkSizeMiB(sizeMiB: Int) {
        val clamped = sizeMiB.coerceIn(5, 19)
        latestCachedSnapshot = latestCachedSnapshot.copy(chunkSizeMiB = clamped)
        context.dataStore.edit { prefs ->
            prefs[Keys.CHUNK_SIZE_MIB] = clamped
            latestCachedSnapshot = mapPreferences(prefs)
        }
    }

    suspend fun setDarkThemeMode(mode: String) {
        latestCachedSnapshot = latestCachedSnapshot.copy(darkThemeMode = mode)
        context.dataStore.edit { prefs ->
            prefs[Keys.DARK_THEME_MODE] = mode
            latestCachedSnapshot = mapPreferences(prefs)
        }
    }

    suspend fun setThemeColorPreset(preset: String) {
        latestCachedSnapshot = latestCachedSnapshot.copy(themeColorPreset = preset)
        context.dataStore.edit { prefs ->
            prefs[Keys.THEME_COLOR_PRESET] = preset
            latestCachedSnapshot = mapPreferences(prefs)
        }
    }

    suspend fun setAutoClearCacheInterval(interval: AutoClearCacheInterval) {
        latestCachedSnapshot = latestCachedSnapshot.copy(autoClearCacheInterval = interval)
        context.dataStore.edit { prefs ->
            prefs[Keys.AUTO_CLEAR_CACHE_INTERVAL] = interval.name
            latestCachedSnapshot = mapPreferences(prefs)
        }
    }

    suspend fun recordCacheClearedTime(timestamp: Long = System.currentTimeMillis()) {
        latestCachedSnapshot = latestCachedSnapshot.copy(lastCacheClearedAt = timestamp)
        context.dataStore.edit { prefs ->
            prefs[Keys.LAST_CACHE_CLEARED_AT] = timestamp
            latestCachedSnapshot = mapPreferences(prefs)
        }
    }

    suspend fun recordCatalogSnapshotTime(timestamp: Long = System.currentTimeMillis()) {
        latestCachedSnapshot = latestCachedSnapshot.copy(lastCatalogSnapshotAt = timestamp)
        context.dataStore.edit { prefs ->
            prefs[Keys.LAST_CATALOG_SNAPSHOT_AT] = timestamp
            latestCachedSnapshot = mapPreferences(prefs)
        }
    }

    suspend fun recordReconciliationTime(timestamp: Long = System.currentTimeMillis()) {
        latestCachedSnapshot = latestCachedSnapshot.copy(lastReconciliationAt = timestamp)
        context.dataStore.edit { prefs ->
            prefs[Keys.LAST_RECONCILIATION_AT] = timestamp
            latestCachedSnapshot = mapPreferences(prefs)
        }
    }

    suspend fun markUriDeletedFromCollection(uriString: String) {
        if (uriString.isBlank()) return
        markUrisDeletedFromCollection(listOf(uriString))
    }

    suspend fun markUrisDeletedFromCollection(uriStrings: Collection<String>) {
        val cleanUris = uriStrings.filter { it.isNotBlank() }
        if (cleanUris.isEmpty()) return
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.DELETED_HIDDEN_URIS] ?: emptySet()
            prefs[Keys.DELETED_HIDDEN_URIS] = current + cleanUris
            latestCachedSnapshot = mapPreferences(prefs)
        }
    }

    suspend fun unmarkUriDeletedFromCollection(uriString: String) {
        if (uriString.isBlank()) return
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.DELETED_HIDDEN_URIS] ?: emptySet()
            if (uriString in current) {
                prefs[Keys.DELETED_HIDDEN_URIS] = current - uriString
            }
            val localOnly = prefs[Keys.DELETED_LOCAL_ONLY_URIS] ?: emptySet()
            if (uriString in localOnly) {
                prefs[Keys.DELETED_LOCAL_ONLY_URIS] = localOnly - uriString
            }
            latestCachedSnapshot = mapPreferences(prefs)
        }
    }

    suspend fun markUriLocalFileDeletedKeepCover(uriString: String) {
        if (uriString.isBlank()) return
        markUrisLocalFileDeletedKeepCover(listOf(uriString))
    }

    suspend fun markUrisLocalFileDeletedKeepCover(uriStrings: Collection<String>) {
        val cleanUris = uriStrings.filter { it.isNotBlank() }
        if (cleanUris.isEmpty()) return
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.DELETED_LOCAL_ONLY_URIS] ?: emptySet()
            prefs[Keys.DELETED_LOCAL_ONLY_URIS] = current + cleanUris
            latestCachedSnapshot = mapPreferences(prefs)
        }
    }

    suspend fun recordActivityHistoryCleared(clearedAtMillis: Long = System.currentTimeMillis()) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.ACTIVITY_HISTORY_CLEARED_AT] ?: 0L
            prefs[Keys.ACTIVITY_HISTORY_CLEARED_AT] = maxOf(current, clearedAtMillis)
            prefs.remove(Keys.DISMISSED_ACTIVITY_ITEM_KEYS)
            latestCachedSnapshot = mapPreferences(prefs)
        }
    }

    suspend fun dismissActivityItemKeys(itemKeys: Collection<String>) {
        val clean = itemKeys.filter { it.isNotBlank() }
        if (clean.isEmpty()) return
        context.dataStore.edit { prefs ->
            val merged = ((prefs[Keys.DISMISSED_ACTIVITY_ITEM_KEYS] ?: emptySet()) + clean)
            val bounded = if (merged.size > 300) merged.toList().takeLast(300).toSet() else merged
            prefs[Keys.DISMISSED_ACTIVITY_ITEM_KEYS] = bounded
            latestCachedSnapshot = mapPreferences(prefs)
        }
    }

    suspend fun getMediaStoreCheckpoint(volumeName: String = "external_primary"): MediaStoreVolumeCheckpoint {
        val normVolume = volumeName.ifBlank { "external_primary" }.lowercase()
        cachedVolumeCheckpoints[normVolume]?.let { return it }
        val prefs = context.workerInternalDataStore.data.first()
        val key = Keys.mediaStoreCheckpointKey(normVolume)
        val raw = prefs[key] ?: context.dataStore.data.first()[key]
        val decoded = MediaStoreVolumeCheckpoint.deserialize(normVolume, raw)
        cachedVolumeCheckpoints[normVolume] = decoded
        return decoded
    }

    suspend fun saveMediaStoreCheckpoint(checkpoint: MediaStoreVolumeCheckpoint) {
        val normVolume = checkpoint.volumeName.ifBlank { "external_primary" }.lowercase()
        val normalized = checkpoint.copy(volumeName = normVolume)
        cachedVolumeCheckpoints[normVolume] = normalized
        val key = Keys.mediaStoreCheckpointKey(normVolume)
        context.workerInternalDataStore.edit { prefs ->
            prefs[key] = normalized.serialize()
        }
    }

    suspend fun resetMediaStoreCheckpoint(volumeName: String = "external_primary") {
        val normVolume = volumeName.ifBlank { "external_primary" }.lowercase()
        val empty = MediaStoreVolumeCheckpoint(volumeName = normVolume)
        cachedVolumeCheckpoints[normVolume] = empty
        val key = Keys.mediaStoreCheckpointKey(normVolume)
        context.workerInternalDataStore.edit { prefs ->
            prefs.remove(key)
        }
    }

    suspend fun getPersistedPendingMediaUris(): Set<String> {
        val prefs = context.workerInternalDataStore.data.first()
        return prefs[Keys.PERSISTED_PENDING_MEDIA_URIS] ?: emptySet()
    }

    suspend fun updatePersistedPendingMediaUris(uris: Set<String>) {
        val bounded = if (uris.size > 500) uris.take(500).toSet() else uris
        context.workerInternalDataStore.edit { prefs ->
            if (bounded.isEmpty()) {
                prefs.remove(Keys.PERSISTED_PENDING_MEDIA_URIS)
            } else {
                prefs[Keys.PERSISTED_PENDING_MEDIA_URIS] = bounded
            }
        }
    }

    suspend fun getPersistedDirtyMediaEvent(): Boolean {
        val prefs = context.workerInternalDataStore.data.first()
        return prefs[Keys.PERSISTED_DIRTY_MEDIA_EVENT] ?: false
    }

    suspend fun setPersistedDirtyMediaEvent(dirty: Boolean) {
        context.workerInternalDataStore.edit { prefs ->
            if (!dirty) {
                prefs.remove(Keys.PERSISTED_DIRTY_MEDIA_EVENT)
            } else {
                prefs[Keys.PERSISTED_DIRTY_MEDIA_EVENT] = true
            }
        }
    }

    suspend fun getPersistedDirtySafTrees(): Set<String> {
        val prefs = context.workerInternalDataStore.data.first()
        return prefs[Keys.PERSISTED_DIRTY_SAF_TREES] ?: emptySet()
    }

    suspend fun updatePersistedDirtySafTrees(trees: Set<String>) {
        val bounded = if (trees.size > 200) trees.take(200).toSet() else trees
        context.workerInternalDataStore.edit { prefs ->
            if (bounded.isEmpty()) {
                prefs.remove(Keys.PERSISTED_DIRTY_SAF_TREES)
            } else {
                prefs[Keys.PERSISTED_DIRTY_SAF_TREES] = bounded
            }
        }
    }
}
