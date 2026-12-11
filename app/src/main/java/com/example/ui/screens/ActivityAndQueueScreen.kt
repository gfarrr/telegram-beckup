package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PauseCircleOutline
import androidx.compose.material.icons.filled.PlayCircleOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import android.content.Intent
import android.provider.Settings
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MonitorHeart
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.platform.LocalContext
import com.example.backup.ActiveTransferProgress
import com.example.backup.BackupAndRestoreOrchestrator
import com.example.backup.MediaDetectionAndScanner
import com.example.data.db.ActivityLogEntity
import com.example.data.db.BackupItemEntity
import com.example.data.db.JobStatus
import com.example.data.db.SystemDiagnosticEntity
import com.example.data.db.SystemMonitoringStatus
import com.example.data.db.TransferCanonicalStatus
import com.example.data.db.TransferOperationType
import com.example.data.db.canonicalTransferStatus
import com.example.data.db.transferOperationType
import com.example.data.prefs.UploadSpeedMode
import com.example.security.SecureTokenStore
import com.example.ui.components.LiquidGlassButton
import com.example.ui.components.LiquidGlassCard
import com.example.ui.components.LiquidOptionChip
import com.example.ui.components.LiquidSectionHeader
import com.example.ui.components.LiquidSegmentOption
import com.example.ui.components.LiquidSegmentedBar
import com.example.ui.components.LiquidStatusPill
import com.example.ui.theme.LocalLiquidGlassColors
import com.example.worker.BackupForegroundService
import com.example.worker.SystemDiagnosticTracker
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class TransferActivitySectionFilter(val label: String, val tagSuffix: String) {
    ALL("Semua", "all"),
    ACTIVE_UPLOAD("Upload Aktif", "upload"),
    ACTIVE_DOWNLOAD_RESTORE("Download & Restore Aktif", "download"),
    WAITING_QUEUE("Antrean Menunggu", "waiting"),
    COMPLETED("Selesai", "completed"),
    FAILED("Gagal", "failed")
}

private val TRANSIENT_TRANSFER_STATUSES = setOf(
    TransferCanonicalStatus.UPLOADING,
    TransferCanonicalStatus.VERIFYING,
    TransferCanonicalStatus.DOWNLOADING,
    TransferCanonicalStatus.ASSEMBLING
)
private val ACTIVE_UPLOAD_VERIFY_STATUSES = setOf(
    TransferCanonicalStatus.UPLOADING,
    TransferCanonicalStatus.VERIFYING
)
private val PAUSABLE_CANONICAL_STATUSES = setOf(
    TransferCanonicalStatus.UPLOADING,
    TransferCanonicalStatus.WAITING
)
private val RETRYABLE_JOB_STATUSES = setOf(
    JobStatus.FAILED_RETRYABLE,
    JobStatus.FAILED_PERMANENT,
    JobStatus.FAILED,
    JobStatus.RETRY_WAIT,
    JobStatus.WAITING_NETWORK,
    JobStatus.PARTIAL,
    JobStatus.CANCELED
)
private val InsetStripShape16 = RoundedCornerShape(16.dp)
private val IconBoxShape10 = RoundedCornerShape(10.dp)
private val DiagBoxShape12 = RoundedCornerShape(12.dp)
private val ProgressShape6 = RoundedCornerShape(6.dp)

private data class Tuple5Buckets(
    val uploads: List<BackupItemEntity>,
    val downloads: List<BackupItemEntity>,
    val waiting: List<BackupItemEntity>,
    val completed: List<BackupItemEntity>,
    val failed: List<BackupItemEntity>
)

@Composable
fun ActivityAndQueueScreen(
    allItems: List<BackupItemEntity>,
    logs: List<ActivityLogEntity>,
    uploadSpeedMode: UploadSpeedMode = UploadSpeedMode.SEDANG,
    maxConcurrentUploads: Int = 1,
    activeTransfersMap: Map<String, ActiveTransferProgress> = emptyMap(),
    systemStatus: SystemMonitoringStatus = SystemMonitoringStatus.MONITORING_CONFIGURED,
    systemDiagnostics: List<SystemDiagnosticEntity> = emptyList(),
    onRetryJob: (String) -> Unit,
    onPauseJob: (String) -> Unit = {},
    onResumeJob: (String) -> Unit = {},
    onCancelJob: (String) -> Unit,
    onFlushLogsToTelegram: () -> Unit,
    onClearLogs: () -> Unit,
    onClearDiagnostics: () -> Unit = {},
    onClearActivityHistory: (onlyFailed: Boolean) -> Unit = {},
    onDismissActivityItem: (BackupItemEntity) -> Unit = {},
    onItemClick: (BackupItemEntity) -> Unit
) {
    val context = LocalContext.current
    val glass = LocalLiquidGlassColors.current
    var selectedSubTab by remember { mutableIntStateOf(0) } // 0 = Aktivitas Transfer, 1 = Log Aktivitas & Telegram, 2 = Diagnostik 24/7
    var selectedSectionFilter by remember { mutableStateOf(TransferActivitySectionFilter.ALL) }
    val dateFormat = remember { SimpleDateFormat("dd MMM HH:mm:ss", Locale.forLanguageTag("id-ID")) }

    val displayItems = remember(allItems) {
        allItems
            .distinctBy { item ->
                if (item.allowDuplicateOverride) {
                    item.id
                } else if (item.sha256.isNotBlank() && item.sizeBytes > 0L) {
                    "${item.sha256}:${item.sizeBytes}"
                } else if (item.sourceUri.isNotBlank()) {
                    item.sourceUri
                } else {
                    item.id
                }
            }
    }

    val activeStatusSignature = remember(activeTransfersMap) {
        if (activeTransfersMap.isEmpty()) {
            emptyMap()
        } else {
            activeTransfersMap.entries.associate { (id, prog) ->
                id to (prog.operationType to prog.canonicalStatus)
            }
        }
    }

    // Klasifikasikan item ke 5 kategori pemantauan transfer nyata dalam 1 pass O(N) tanpa alokasi berulang
    val transferBuckets = remember(displayItems, activeStatusSignature) {
        val uploads = ArrayList<BackupItemEntity>()
        val downloads = ArrayList<BackupItemEntity>()
        val waiting = ArrayList<BackupItemEntity>()
        val completed = ArrayList<BackupItemEntity>()
        val failed = ArrayList<BackupItemEntity>()
        for (item in displayItems) {
            val live = activeStatusSignature[item.id]
            if (live != null) {
                val (op, status) = live
                if (op == TransferOperationType.UPLOAD &&
                    (status == TransferCanonicalStatus.UPLOADING || status == TransferCanonicalStatus.VERIFYING)
                ) {
                    uploads.add(item)
                } else if ((op == TransferOperationType.DOWNLOAD || op == TransferOperationType.RESTORE) &&
                    (status == TransferCanonicalStatus.DOWNLOADING ||
                        status == TransferCanonicalStatus.ASSEMBLING ||
                        status == TransferCanonicalStatus.VERIFYING)
                ) {
                    downloads.add(item)
                }
            } else {
                when (item.canonicalTransferStatus) {
                    TransferCanonicalStatus.WAITING,
                    TransferCanonicalStatus.PAUSED,
                    TransferCanonicalStatus.UPLOADING,
                    TransferCanonicalStatus.VERIFYING,
                    TransferCanonicalStatus.DOWNLOADING,
                    TransferCanonicalStatus.ASSEMBLING -> waiting.add(item)
                    TransferCanonicalStatus.COMPLETED -> completed.add(item)
                    TransferCanonicalStatus.FAILED -> failed.add(item)
                }
            }
        }
        Tuple5Buckets(uploads, downloads, waiting, completed, failed)
    }

    val activeUploadItems = transferBuckets.uploads
    val activeDownloadRestoreItems = transferBuckets.downloads
    val waitingQueueItems = transferBuckets.waiting
    val completedItems = transferBuckets.completed
    val failedItems = transferBuckets.failed

    val filteredTransferItems = remember(
        selectedSectionFilter,
        transferBuckets
    ) {
        when (selectedSectionFilter) {
            TransferActivitySectionFilter.ALL -> {
                // Urutkan prioritas tampilan: Aktif (Upload / Download & Restore) -> Menunggu/Jeda -> Gagal -> Selesai
                buildList(
                    activeUploadItems.size + activeDownloadRestoreItems.size +
                        waitingQueueItems.size + failedItems.size + completedItems.size
                ) {
                    addAll(activeUploadItems)
                    addAll(activeDownloadRestoreItems)
                    addAll(waitingQueueItems)
                    addAll(failedItems)
                    addAll(completedItems)
                }
            }
            TransferActivitySectionFilter.ACTIVE_UPLOAD -> activeUploadItems
            TransferActivitySectionFilter.ACTIVE_DOWNLOAD_RESTORE -> activeDownloadRestoreItems
            TransferActivitySectionFilter.WAITING_QUEUE -> waitingQueueItems
            TransferActivitySectionFilter.COMPLETED -> completedItems
            TransferActivitySectionFilter.FAILED -> failedItems
        }
    }

    val totalMeasuredSpeedBps = remember(activeTransfersMap) {
        activeTransfersMap.values
            .mapNotNull { it.measuredSpeedBytesPerSec }
            .takeIf { it.isNotEmpty() }
            ?.sum()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
            .testTag("activity_queue_screen")
    ) {
        Spacer(modifier = Modifier.height(12.dp))

        Text(
            text = "Aktivitas Transfer",
            style = MaterialTheme.typography.headlineMedium,
            color = glass.textPrimary
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = "Pantau upload, download, restore, antrean, log Telegram, dan diagnostik 24/7.",
            style = MaterialTheme.typography.bodySmall,
            color = glass.textSecondary
        )

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LiquidStatusPill(
                text = "Concurrency: ${maxConcurrentUploads.coerceIn(1, 5)} File",
                color = glass.accentCyan,
                modifier = Modifier.testTag("queue_pill_concurrency")
            )
            LiquidStatusPill(
                text = "Kecepatan: ${uploadSpeedMode.label}",
                color = glass.accentViolet,
                modifier = Modifier.testTag("queue_pill_upload_speed")
            )
            val activeTotal = activeUploadItems.size + activeDownloadRestoreItems.size
            LiquidStatusPill(
                text = if (activeTotal > 0) {
                    "Aktif: ${activeUploadItems.size} Upload • ${activeDownloadRestoreItems.size} Unduh/Restore"
                } else {
                    "Antrean Tunggu: ${waitingQueueItems.size}"
                },
                color = if (activeTotal > 0) glass.statusSuccess else glass.statusWarning,
                modifier = Modifier.testTag("queue_pill_status")
            )
            val formattedTotalSpeed = BackupAndRestoreOrchestrator.formatSpeedBytesPerSec(totalMeasuredSpeedBps)
            if (formattedTotalSpeed != null) {
                LiquidStatusPill(
                    text = formattedTotalSpeed,
                    color = glass.statusSuccess,
                    icon = Icons.Default.Speed,
                    modifier = Modifier.testTag("queue_pill_measured_speed")
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Segmented Sub-Tab (rapi tanpa teks meluber)
        val subTabOptions = remember(displayItems.size, logs.size, systemDiagnostics.size) {
            listOf(
                LiquidSegmentOption("Aktivitas (${displayItems.size})", "activity_subtab_0"),
                LiquidSegmentOption("Log (${logs.size})", "activity_subtab_1"),
                LiquidSegmentOption("Diagnostik (${systemDiagnostics.size})", "activity_subtab_2")
            )
        }
        LiquidSegmentedBar(
            options = subTabOptions,
            selectedIndex = selectedSubTab,
            onSelect = { selectedSubTab = it }
        )

        Spacer(modifier = Modifier.height(10.dp))

        if (selectedSubTab == 0) {
            // Filter Kategori Aktivitas Transfer (Upload Aktif, Download/Restore Aktif, Menunggu, Selesai, Gagal)
            val countsByFilter = remember(
                displayItems.size,
                activeUploadItems.size,
                activeDownloadRestoreItems.size,
                waitingQueueItems.size,
                completedItems.size,
                failedItems.size
            ) {
                mapOf(
                    TransferActivitySectionFilter.ALL to displayItems.size,
                    TransferActivitySectionFilter.ACTIVE_UPLOAD to activeUploadItems.size,
                    TransferActivitySectionFilter.ACTIVE_DOWNLOAD_RESTORE to activeDownloadRestoreItems.size,
                    TransferActivitySectionFilter.WAITING_QUEUE to waitingQueueItems.size,
                    TransferActivitySectionFilter.COMPLETED to completedItems.size,
                    TransferActivitySectionFilter.FAILED to failedItems.size
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TransferActivitySectionFilter.entries.forEach { sectionFilter ->
                    val isSelected = selectedSectionFilter == sectionFilter
                    val count = countsByFilter[sectionFilter] ?: 0
                    val filterAccent = when (sectionFilter) {
                        TransferActivitySectionFilter.FAILED -> glass.statusError
                        TransferActivitySectionFilter.COMPLETED -> glass.statusSuccess
                        TransferActivitySectionFilter.WAITING_QUEUE -> glass.statusWarning
                        else -> glass.accentCyan
                    }
                    LiquidOptionChip(
                        label = "${sectionFilter.label} ($count)",
                        selected = isSelected,
                        accentColor = filterAccent,
                        onClick = { selectedSectionFilter = sectionFilter },
                        testTag = "transfer_filter_${sectionFilter.tagSuffix}"
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            val canClearCurrentFilter = when (selectedSectionFilter) {
                TransferActivitySectionFilter.ALL -> completedItems.isNotEmpty() || failedItems.isNotEmpty()
                TransferActivitySectionFilter.COMPLETED -> completedItems.isNotEmpty()
                TransferActivitySectionFilter.FAILED -> failedItems.isNotEmpty()
                else -> false
            }
            if (canClearCurrentFilter) {
                val isFailedFilter = selectedSectionFilter == TransferActivitySectionFilter.FAILED
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(InsetStripShape16)
                        .background(glass.fieldSurface)
                        .border(1.dp, glass.fieldBorder, InsetStripShape16)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isFailedFilter) {
                                "${failedItems.size} transfer gagal dapat dibersihkan"
                            } else {
                                "${completedItems.size} selesai • ${failedItems.size} gagal"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = glass.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "Koleksi cloud & transfer aktif tetap aman",
                            style = MaterialTheme.typography.labelSmall,
                            color = glass.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    LiquidGlassButton(
                        text = if (isFailedFilter) "Bersihkan Gagal" else "Bersihkan Riwayat",
                        icon = Icons.Default.DeleteSweep,
                        onClick = { onClearActivityHistory(isFailedFilter) },
                        isPrimary = false,
                        testTag = "btn_clear_activity_history"
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
            }

            if (filteredTransferItems.isEmpty()) {
                LiquidGlassCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Belum Ada Pekerjaan pada Kategori '${selectedSectionFilter.label}'",
                        style = MaterialTheme.typography.titleMedium,
                        color = glass.textPrimary
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Setiap proses upload aktif, download/restore aktif, antrean menunggu, pekerjaan selesai, maupun pekerjaan gagal akan ditampilkan secara akurat di sini.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = glass.textSecondary
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 115.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(filteredTransferItems, key = { it.id }) { item ->
                        val formattedUpdated = remember(item.id, item.updatedAt) {
                            dateFormat.format(Date(item.updatedAt))
                        }
                        QueueJobCard(
                            item = item,
                            liveProgress = activeTransfersMap[item.id],
                            formattedUpdated = formattedUpdated,
                            onRetryJob = onRetryJob,
                            onPauseJob = onPauseJob,
                            onResumeJob = onResumeJob,
                            onCancelJob = onCancelJob,
                            onDismissItem = onDismissActivityItem,
                            onItemClick = onItemClick
                        )
                    }
                }
            }
        } else if (selectedSubTab == 1) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                LiquidGlassButton(
                    text = "Kirim Log ke Telegram",
                    icon = Icons.AutoMirrored.Filled.Send,
                    onClick = onFlushLogsToTelegram,
                    modifier = Modifier.weight(1f),
                    isPrimary = true,
                    testTag = "btn_flush_logs"
                )
                LiquidGlassButton(
                    text = "Bersihkan",
                    icon = Icons.Default.DeleteSweep,
                    onClick = onClearLogs,
                    enabled = logs.isNotEmpty(),
                    isPrimary = false,
                    testTag = "btn_clear_logs"
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            if (logs.isEmpty()) {
                LiquidGlassCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Log Aktivitas Kosong",
                        style = MaterialTheme.typography.titleMedium,
                        color = glass.textPrimary
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Semua event backup, restore, perubahan jaringan, dan verifikasi bot akan tercatat di sini dengan redaksi token otomatis.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = glass.textSecondary
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 115.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(logs, key = { it.id }) { log ->
                        val formattedTime = remember(log.id, log.createdAt) {
                            dateFormat.format(Date(log.createdAt))
                        }
                        LogEntryCard(
                            log = log,
                            formattedTime = formattedTime
                        )
                    }
                }
            }
        } else {
            // Diagnostik 24/7 & Background Reliability
            SystemDiagnosticsTabContent(
                systemStatus = systemStatus,
                systemDiagnostics = systemDiagnostics,
                dateFormat = dateFormat,
                onClearDiagnostics = onClearDiagnostics
            )
        }
    }
}

@Composable
private fun SystemDiagnosticsTabContent(
    systemStatus: SystemMonitoringStatus,
    systemDiagnostics: List<SystemDiagnosticEntity>,
    dateFormat: SimpleDateFormat,
    onClearDiagnostics: () -> Unit
) {
    val context = LocalContext.current
    val glass = LocalLiquidGlassColors.current

    val statusColor = when (systemStatus) {
        SystemMonitoringStatus.MONITORING_ACTIVE -> glass.statusSuccess
        SystemMonitoringStatus.UPLOAD_ACTIVE -> glass.accentCyan
        SystemMonitoringStatus.QUEUE_PENDING -> glass.statusWarning
        SystemMonitoringStatus.RECONCILIATION_PENDING -> glass.accentCyan
        SystemMonitoringStatus.MONITORING_CONFIGURED -> glass.textSecondary
        SystemMonitoringStatus.NETWORK_UNAVAILABLE -> glass.statusWarning
        SystemMonitoringStatus.PERMISSION_REQUIRED -> glass.statusError
        SystemMonitoringStatus.SCHEDULING_FAILED -> glass.statusError
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("system_diagnostics_screen"),
        contentPadding = PaddingValues(bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 0. Tombol Aksi Diagnostik di Atas agar langsung terlihat tanpa scroll panjang
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                LiquidGlassButton(
                    text = "Ekspor Laporan",
                    icon = Icons.AutoMirrored.Filled.Send,
                    onClick = {
                        runCatching {
                            val reportText = SystemDiagnosticTracker.buildForensicDiagnosticReport(
                                context = context,
                                persistedDiagnostics = systemDiagnostics
                            )
                            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT, "Telegram Auto Backup — Forensic Diagnostic Report")
                                putExtra(Intent.EXTRA_TEXT, reportText)
                            }
                            context.startActivity(Intent.createChooser(sendIntent, "Ekspor Laporan Forensik"))
                        }
                    },
                    modifier = Modifier.weight(1f),
                    isPrimary = false,
                    testTag = "btn_export_diagnostics_report"
                )
                LiquidGlassButton(
                    text = "Bersihkan Riwayat",
                    icon = Icons.Default.DeleteSweep,
                    onClick = onClearDiagnostics,
                    isPrimary = false,
                    testTag = "btn_clear_diagnostics"
                )
            }
        }

        // 1. Status Pemantauan Sistem Card
        item {
            LiquidGlassCard(modifier = Modifier.fillMaxWidth()) {
                LiquidSectionHeader(
                    icon = Icons.Default.MonitorHeart,
                    title = "Status Pemantauan Sistem",
                    subtitle = "Indikator pemantauan latar belakang real-time",
                    iconTint = statusColor,
                    trailing = {
                        LiquidStatusPill(
                            text = systemStatus.displayName,
                            color = statusColor,
                            icon = if (systemStatus == SystemMonitoringStatus.MONITORING_ACTIVE) Icons.Default.CheckCircle else Icons.Default.Info,
                            modifier = Modifier.testTag("diagnostic_system_status")
                        )
                    }
                )

                Spacer(modifier = Modifier.height(10.dp))

                Text(
                    text = systemStatus.description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = glass.textPrimary
                )

                Spacer(modifier = Modifier.height(10.dp))

                // Telemetry Quick Stats
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val isFgs = BackupForegroundService.isServiceCurrentlyForeground
                    LiquidStatusPill(
                        text = if (isFgs) "Service: Foreground Aktif" else "Service: Standby (Worker)",
                        color = if (isFgs) glass.statusSuccess else glass.textSecondary,
                        icon = Icons.Default.PowerSettingsNew,
                        modifier = Modifier.testTag("diag_pill_fgs")
                    )
                    val isObs = MediaDetectionAndScanner.isObserverRegistered
                    LiquidStatusPill(
                        text = if (isObs) "Observer: Terdaftar" else "Observer: Standby",
                        color = if (isObs) glass.statusSuccess else glass.statusWarning,
                        icon = Icons.Default.Sync,
                        modifier = Modifier.testTag("diag_pill_observer")
                    )
                    LiquidStatusPill(
                        text = "File Ditemukan: ${SystemDiagnosticTracker.totalFilesDiscovered}",
                        color = glass.accentCyan,
                        modifier = Modifier.testTag("diag_pill_discovered")
                    )
                    LiquidStatusPill(
                        text = "Masuk Antrean: ${SystemDiagnosticTracker.totalFilesEnqueued}",
                        color = glass.accentViolet,
                        modifier = Modifier.testTag("diag_pill_enqueued")
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                val lastObsEvent = SystemDiagnosticTracker.lastObserverEventTimestamp
                val lastReconcile = SystemDiagnosticTracker.lastReconciliationTimestamp
                val lastFailure = SystemDiagnosticTracker.lastFailureReason

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(DiagBoxShape12)
                        .background(glass.fieldSurface)
                        .border(1.dp, glass.fieldBorder, DiagBoxShape12)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val lastObsText = remember(lastObsEvent) {
                        if (lastObsEvent > 0L) dateFormat.format(Date(lastObsEvent)) else "Belum Ada"
                    }
                    val lastReconcileText = remember(lastReconcile) {
                        if (lastReconcile > 0L) dateFormat.format(Date(lastReconcile)) else "Belum Ada"
                    }
                    Text(
                        text = "• Event Terakhir Observer: $lastObsText",
                        style = MaterialTheme.typography.labelSmall,
                        color = glass.textSecondary
                    )
                    Text(
                        text = "• Rekonsiliasi Terakhir: $lastReconcileText",
                        style = MaterialTheme.typography.labelSmall,
                        color = glass.textSecondary
                    )
                    Text(
                        text = "• Kegagalan Terakhir: ${lastFailure ?: "Nihil (Sistem Normal)"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (lastFailure != null) glass.statusError else glass.statusSuccess
                    )
                }
            }
        }

        // 2. Panduan Background 24/7 (Vivo Y20 / Funtouch OS 11) Card
        item {
            LiquidGlassCard(modifier = Modifier.fillMaxWidth()) {
                LiquidSectionHeader(
                    icon = Icons.Default.Build,
                    title = "Panduan 24/7 (Optimasi Daya)",
                    iconTint = glass.accentCyan
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Agar Auto Backup tetap berjalan nonstop saat layar mati di Vivo Y20 / Android 11, terapkan 4 langkah optimasi daya ini:",
                    style = MaterialTheme.typography.bodySmall,
                    color = glass.textSecondary
                )
                Spacer(modifier = Modifier.height(8.dp))

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "1. Mulai Otomatis: Buka Pengaturan > Aplikasi > Pengelola Mulai Otomatis > Aktifkan Telegram Backup.",
                        style = MaterialTheme.typography.labelMedium,
                        color = glass.textPrimary
                    )
                    Text(
                        text = "2. Konsumsi Daya Tinggi: Buka Pengaturan > Baterai > Manajemen Konsumsi Daya Latar Belakang > Izinkan Konsumsi Daya Tinggi.",
                        style = MaterialTheme.typography.labelMedium,
                        color = glass.textPrimary
                    )
                    Text(
                        text = "3. Bebas Optimasi Baterai: Matikan optimasi baterai agar sistem tidak membekukan worker.",
                        style = MaterialTheme.typography.labelMedium,
                        color = glass.textPrimary
                    )
                    Text(
                        text = "4. Kunci Aplikasi di Recent Apps: Buka menu Recent Apps, tarik kartu aplikasi ke bawah lalu klik ikon Gembok.",
                        style = MaterialTheme.typography.labelMedium,
                        color = glass.textPrimary
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                LiquidGlassButton(
                    text = "Buka Pengaturan Baterai Sistem",
                    icon = Icons.Default.PowerSettingsNew,
                    onClick = {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    isPrimary = false,
                    testTag = "btn_open_battery_settings"
                )
            }
        }

        // 3. Header Riwayat Event
        item {
            Text(
                text = "Riwayat Diagnostik Latar Belakang (${systemDiagnostics.size})",
                style = MaterialTheme.typography.titleSmall,
                color = glass.textPrimary
            )
        }

        // 4. Daftar Event Diagnostik
        if (systemDiagnostics.isEmpty()) {
            item {
                LiquidGlassCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Belum Ada Event Diagnostik",
                        style = MaterialTheme.typography.titleMedium,
                        color = glass.textPrimary
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Diagnostik 24/7 hanya mencatat kejadian penting seperti error/peringatan, penyebab proses dihentikan OS, tekanan memori, dan ringkasan scan bermakna—aman tanpa membocorkan token.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = glass.textSecondary
                    )
                }
            }
        } else {
            items(systemDiagnostics, key = { it.id }) { diag ->
                val formattedTime = remember(diag.id, diag.timestampMillis) {
                    dateFormat.format(Date(diag.timestampMillis))
                }
                DiagnosticItemCard(
                    diag = diag,
                    formattedTime = formattedTime
                )
            }
        }
    }
}

@Composable
private fun DiagnosticItemCard(
    diag: SystemDiagnosticEntity,
    formattedTime: String
) {
    val glass = LocalLiquidGlassColors.current
    val isFailure = diag.eventType.contains("FAILED") || diag.status.contains("FAIL") || diag.exceptionClass != null
    val isSuccess = diag.eventType.contains("STARTED") || diag.eventType.contains("COMPLETED") || diag.eventType == "FILE_ENQUEUED"

    val icon = when {
        isFailure -> Icons.Default.ErrorOutline
        diag.eventType.contains("OBSERVER") -> Icons.Default.Sync
        diag.eventType.contains("FILE") -> Icons.Default.CloudUpload
        else -> Icons.Default.Info
    }

    val iconColor = when {
        isFailure -> glass.statusError
        isSuccess -> glass.statusSuccess
        else -> glass.accentCyan
    }

    LiquidGlassCard(modifier = Modifier.testTag("diagnostic_item_${diag.eventType}")) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconColor,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = diag.eventType,
                    style = MaterialTheme.typography.titleSmall,
                    color = glass.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            LiquidStatusPill(
                text = diag.status,
                color = iconColor
            )
        }

        Spacer(modifier = Modifier.height(4.dp))

        Text(
            text = diag.details,
            style = MaterialTheme.typography.bodySmall,
            color = glass.textSecondary
        )

        if (diag.exceptionClass != null) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "Pengecualian: ${diag.exceptionClass}",
                style = MaterialTheme.typography.labelSmall,
                color = glass.statusError
            )
        }

        Spacer(modifier = Modifier.height(4.dp))

        Text(
            text = "[${diag.componentName}] • $formattedTime",
            style = MaterialTheme.typography.labelSmall,
            color = glass.textSecondary.copy(alpha = 0.7f)
        )
    }
}

@Composable
private fun QueueJobCard(
    item: BackupItemEntity,
    liveProgress: ActiveTransferProgress?,
    formattedUpdated: String,
    onRetryJob: (String) -> Unit,
    onPauseJob: (String) -> Unit,
    onResumeJob: (String) -> Unit,
    onCancelJob: (String) -> Unit,
    onDismissItem: (BackupItemEntity) -> Unit = {},
    onItemClick: (BackupItemEntity) -> Unit
) {
    val glass = LocalLiquidGlassColors.current
    val jobStatus = remember(item.status) {
        runCatching { JobStatus.valueOf(item.status) }.getOrDefault(JobStatus.QUEUED)
    }
    val itemCanonical = item.canonicalTransferStatus
    val canonicalStatus = if (liveProgress != null) {
        liveProgress.canonicalStatus
    } else if (itemCanonical in TRANSIENT_TRANSFER_STATUSES) {
        TransferCanonicalStatus.WAITING
    } else {
        itemCanonical
    }
    val operationType = liveProgress?.operationType ?: item.transferOperationType

    val statusColor: Color = when (canonicalStatus) {
        TransferCanonicalStatus.COMPLETED -> glass.statusSuccess
        TransferCanonicalStatus.UPLOADING,
        TransferCanonicalStatus.DOWNLOADING,
        TransferCanonicalStatus.ASSEMBLING,
        TransferCanonicalStatus.VERIFYING -> glass.accentCyan
        TransferCanonicalStatus.WAITING,
        TransferCanonicalStatus.PAUSED -> glass.statusWarning
        TransferCanonicalStatus.FAILED -> glass.statusError
    }

    val operationIcon = when (operationType) {
        TransferOperationType.UPLOAD -> Icons.Default.CloudUpload
        TransferOperationType.DOWNLOAD -> Icons.Default.CloudDownload
        TransferOperationType.RESTORE -> Icons.Default.Restore
    }

    // Sumber progres nyata: utamakan liveProgress saat proses transfer aktif, fallback ke byte tersimpan di DB
    val processedBytes = (liveProgress?.transferredBytes ?: item.uploadedBytes).coerceAtLeast(0L)
    val totalBytes = if (liveProgress != null && liveProgress.totalBytes > 0L) {
        liveProgress.totalBytes
    } else {
        item.sizeBytes
    }
    val hasKnownTotalSize = totalBytes > 0L
    val accuratePercent: Int? = if (hasKnownTotalSize) {
        if (canonicalStatus == TransferCanonicalStatus.COMPLETED) {
            100
        } else {
            ((processedBytes.coerceIn(0L, totalBytes) * 100L) / totalBytes).toInt().coerceIn(0, 100)
        }
    } else {
        null
    }

    val measuredSpeedLabel = BackupAndRestoreOrchestrator.formatSpeedBytesPerSec(liveProgress?.measuredSpeedBytesPerSec)

    val canPause = canonicalStatus in PAUSABLE_CANONICAL_STATUSES && jobStatus != JobStatus.PAUSED
    val canResume = canonicalStatus == TransferCanonicalStatus.PAUSED || jobStatus == JobStatus.PAUSED
    val canRetry = jobStatus in RETRYABLE_JOB_STATUSES
    val canCancel = !jobStatus.isTerminal
    val canDismiss = liveProgress == null &&
        (canonicalStatus == TransferCanonicalStatus.COMPLETED || canonicalStatus == TransferCanonicalStatus.FAILED)

    LiquidGlassCard(
        contentPadding = 14.dp,
        onClick = { onItemClick(item) }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(IconBoxShape10)
                        .background(statusColor.copy(alpha = if (glass.isDark) 0.14f else 0.11f))
                        .border(1.dp, statusColor.copy(alpha = 0.28f), IconBoxShape10),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = operationIcon,
                        contentDescription = operationType.displayLabel,
                        tint = statusColor,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = item.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    color = glass.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            LiquidStatusPill(
                text = canonicalStatus.name,
                color = statusColor,
                modifier = Modifier.testTag("badge_canonical_status_${item.id}")
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Baris metadata: Jenis Operasi • Status • Ukuran File (jika diketahui) • Bagian
        val currentPart = liveProgress?.currentPart ?: item.uploadedParts
        val totalParts = (liveProgress?.totalParts ?: item.totalParts).coerceAtLeast(1)
        val sizeSummaryText = if (hasKnownTotalSize) {
            "${BackupAndRestoreOrchestrator.formatBytes(processedBytes)} / ${BackupAndRestoreOrchestrator.formatBytes(totalBytes)}"
        } else {
            "${BackupAndRestoreOrchestrator.formatBytes(processedBytes)} diproses (Ukuran total tidak diketahui)"
        }
        val percentBadgeText = accuratePercent?.let { " • $it%" } ?: ""
        val speedBadgeText = measuredSpeedLabel?.let { " • $it" } ?: ""

        Text(
            text = "Operasi: ${operationType.displayLabel} (${canonicalStatus.displayLabel}) • $sizeSummaryText$percentBadgeText$speedBadgeText",
            style = MaterialTheme.typography.bodySmall,
            color = glass.textSecondary
        )

        Spacer(modifier = Modifier.height(2.dp))

        Text(
            text = "Bagian $currentPart/$totalParts • Diperbarui: $formattedUpdated",
            style = MaterialTheme.typography.labelSmall,
            color = glass.textSecondary.copy(alpha = 0.85f)
        )

        val noteText = if (!liveProgress?.statusNote.isNullOrBlank()) {
            liveProgress?.statusNote.orEmpty()
        } else if (itemCanonical in ACTIVE_UPLOAD_VERIFY_STATUSES) {
            "Menunggu giliran antrean transfer..."
        } else {
            null
        }

        if (!noteText.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(5.dp))
            Text(
                text = noteText,
                style = MaterialTheme.typography.bodySmall,
                color = glass.accentCyan
            )
        }

        if (!jobStatus.isTerminal) {
            Spacer(modifier = Modifier.height(8.dp))
            if (hasKnownTotalSize && accuratePercent != null) {
                val progressFraction = (processedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { progressFraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(ProgressShape6),
                    color = statusColor,
                    trackColor = glass.fieldSurface
                )
            } else if (canonicalStatus in TRANSIENT_TRANSFER_STATUSES) {
                // Jika total ukuran tidak diketahui, tampilkan indikator progres tanpa persentase simulasi
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(ProgressShape6),
                    color = statusColor,
                    trackColor = glass.fieldSurface
                )
            }
        }

        val rawErr = liveProgress?.safeErrorMessage ?: item.lastError
        val safeErr = remember(item.id, rawErr) {
            rawErr?.takeIf { it.isNotBlank() }?.let { SecureTokenStore.redactSecrets(it) }
        }
        if (!safeErr.isNullOrBlank()) {
            val errTint = if (canonicalStatus == TransferCanonicalStatus.FAILED) glass.statusError else glass.statusWarning
            Spacer(modifier = Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(DiagBoxShape12)
                    .background(errTint.copy(alpha = if (glass.isDark) 0.11f else 0.08f))
                    .border(1.dp, errTint.copy(alpha = 0.28f), DiagBoxShape12)
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Text(
                    text = safeErr,
                    style = MaterialTheme.typography.bodySmall,
                    color = errTint
                )
            }
        }

        if (canPause || canResume || canRetry || canCancel || canDismiss) {
            HorizontalDivider(
                modifier = Modifier.padding(top = 10.dp, bottom = 2.dp),
                color = glass.divider
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (canPause) {
                    IconButton(onClick = { onPauseJob(item.id) }, modifier = Modifier.testTag("btn_pause_${item.id}")) {
                        Icon(Icons.Default.PauseCircleOutline, contentDescription = "Jeda", tint = glass.statusWarning)
                    }
                }
                if (canResume) {
                    IconButton(onClick = { onResumeJob(item.id) }, modifier = Modifier.testTag("btn_resume_${item.id}")) {
                        Icon(Icons.Default.PlayCircleOutline, contentDescription = "Lanjutkan", tint = glass.statusSuccess)
                    }
                }
                if (canRetry) {
                    IconButton(onClick = { onRetryJob(item.id) }, modifier = Modifier.testTag("btn_retry_${item.id}")) {
                        Icon(Icons.Default.Refresh, contentDescription = "Coba Lagi", tint = glass.accentCyan)
                    }
                }
                if (canCancel) {
                    IconButton(onClick = { onCancelJob(item.id) }, modifier = Modifier.testTag("btn_cancel_${item.id}")) {
                        Icon(Icons.Default.Cancel, contentDescription = "Batalkan", tint = glass.statusError)
                    }
                }
                if (canDismiss) {
                    IconButton(onClick = { onDismissItem(item) }, modifier = Modifier.testTag("btn_dismiss_${item.id}")) {
                        Icon(Icons.Default.DeleteSweep, contentDescription = "Hapus dari Aktivitas", tint = glass.textSecondary)
                    }
                }
            }
        }
    }
}

@Composable
private fun LogEntryCard(
    log: ActivityLogEntity,
    formattedTime: String
) {
    val glass = LocalLiquidGlassColors.current
    val levelColor = when (log.level) {
        "SUCCESS" -> glass.statusSuccess
        "WARN" -> glass.statusWarning
        "ERROR" -> glass.statusError
        else -> glass.accentCyan
    }
    val levelIcon = when (log.level) {
        "SUCCESS" -> Icons.Default.CheckCircle
        "WARN" -> Icons.Default.WarningAmber
        "ERROR" -> Icons.Default.ErrorOutline
        else -> Icons.Default.Info
    }
    val redactedMessage = remember(log.id, log.message) {
        SecureTokenStore.redactSecrets(log.message)
    }

    LiquidGlassCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                Icon(
                    imageVector = levelIcon,
                    contentDescription = log.level,
                    tint = levelColor,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = log.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = glass.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            LiquidStatusPill(
                text = if (log.forwardedToTelegram) "Terkirim ke Log Bot" else "Lokal",
                color = if (log.forwardedToTelegram) glass.statusSuccess else glass.textSecondary,
                icon = if (log.forwardedToTelegram) Icons.Default.CheckCircle else Icons.Default.Schedule
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = redactedMessage,
            style = MaterialTheme.typography.bodyMedium,
            color = glass.textSecondary
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "[${log.category}] • $formattedTime",
            style = MaterialTheme.typography.labelMedium,
            color = glass.textSecondary.copy(alpha = 0.75f)
        )
    }
}
