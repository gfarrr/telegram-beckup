package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ListAlt
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FolderSpecial
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.SignalCellularAlt
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.backup.ActiveTransferProgress
import com.example.backup.BackupAndRestoreOrchestrator
import com.example.data.prefs.BackupSettingsState
import com.example.network.ActiveNetworkSnapshot
import com.example.ui.BotConnectionSummary
import com.example.ui.components.LiquidGlassButton
import com.example.ui.components.LiquidGlassCard
import com.example.ui.components.LiquidSectionHeader
import com.example.ui.components.LiquidStatusPill
import com.example.ui.theme.LocalLiquidGlassColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val HeaderBadgeShape16 = RoundedCornerShape(16.dp)
private val MetricIconShape11 = RoundedCornerShape(11.dp)
private val ProgressBarShape8 = RoundedCornerShape(8.dp)

@Composable
fun HomeDashboardScreen(
    backupBot: BotConnectionSummary,
    loggingBot: BotConnectionSummary,
    settings: BackupSettingsState,
    networkSnapshot: ActiveNetworkSnapshot,
    completedCount: Int,
    totalBackedUpBytes: Long,
    queuedCount: Int,
    activeCount: Int,
    lastBackupTimeMillis: Long?,
    activeTransfer: ActiveTransferProgress?,
    hasMediaPermissions: Boolean,
    isBatteryOptimized: Boolean,
    onToggleAutoBackup: (Boolean) -> Unit,
    onPickFilesForBackup: () -> Unit,
    onPickPhotosVideosForBackup: () -> Unit,
    onTriggerBackupNow: () -> Unit,
    onScanOldFiles: () -> Unit,
    onOpenBotConfig: (Boolean) -> Unit,
    onNavigateToCollection: () -> Unit,
    onNavigateToActivity: () -> Unit,
    onRequestPermissions: () -> Unit,
    onRequestBatteryUnrestricted: () -> Unit
) {
    val glass = LocalLiquidGlassColors.current
    val dateFormatter = remember {
        SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.forLanguageTag("id-ID"))
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("home_dashboard_list"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 114.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header Banner
        item {
            LiquidGlassCard(
                elevated = true,
                accentGlow = glass.accentCyan
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Telegram Auto Backup",
                            style = MaterialTheme.typography.headlineMedium,
                            color = glass.textPrimary
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Cadangan file terverifikasi SHA-256 langsung ke Bot Telegram pribadi Anda.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = glass.textSecondary
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    val badgeBrush = remember(glass.accentCyan, glass.accentViolet) {
                        Brush.linearGradient(listOf(glass.accentCyan, glass.accentViolet))
                    }
                    Box(
                        modifier = Modifier
                            .size(50.dp)
                            .clip(HeaderBadgeShape16)
                            .background(badgeBrush),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.CloudDone,
                            contentDescription = "Ikon Cloud Backup",
                            tint = glass.onAccent,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Active Network, Policy, & Upload Speed Strip (scrollable agar selalu rapi)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LiquidStatusPill(
                        text = networkSnapshot.transportLabel,
                        color = if (networkSnapshot.isConnected) glass.statusSuccess else glass.statusError,
                        icon = if (networkSnapshot.isWifi) Icons.Default.Wifi else Icons.Default.SignalCellularAlt
                    )
                    LiquidStatusPill(
                        text = "Mode: ${settings.networkPolicy.label}",
                        color = glass.accentCyan
                    )
                    LiquidStatusPill(
                        text = "Upload: ${settings.uploadSpeedMode.label}",
                        color = glass.accentViolet,
                        modifier = Modifier.testTag("home_pill_upload_speed")
                    )
                }
            }
        }

        // System Warnings (Permissions, Token, Battery Optimization)
        if (!hasMediaPermissions || backupBot.config == null || !backupBot.isHealthy || isBatteryOptimized) {
            item {
                LiquidGlassCard(
                    accentGlow = glass.statusWarning
                ) {
                    LiquidSectionHeader(
                        icon = Icons.Default.WarningAmber,
                        title = "Perhatian Konfigurasi & Izin",
                        subtitle = "Selesaikan item berikut agar backup latar belakang optimal",
                        iconTint = glass.statusWarning
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    val warnings = buildList<@Composable () -> Unit> {
                        if (backupBot.config == null || !backupBot.isHealthy) {
                            add {
                                WarningRowItem(
                                    icon = Icons.Default.SmartToy,
                                    text = if (backupBot.config == null) {
                                        "Backup Bot belum dikonfigurasi. Ketuk kartu Backup Bot di bawah untuk memasukkan Token & Pairing."
                                    } else {
                                        "Backup Bot memerlukan perhatian: ${backupBot.detailNote}"
                                    },
                                    actionLabel = "Atur Bot",
                                    onAction = { onOpenBotConfig(true) }
                                )
                            }
                        }
                        if (!hasMediaPermissions) {
                            add {
                                WarningRowItem(
                                    icon = Icons.Default.Security,
                                    text = "Izin akses Foto/Video belum diberikan untuk deteksi Auto Backup.",
                                    actionLabel = "Berikan Izin",
                                    onAction = onRequestPermissions
                                )
                            }
                        }
                        if (isBatteryOptimized) {
                            add {
                                WarningRowItem(
                                    icon = Icons.Default.BatteryAlert,
                                    text = "Pembatasan baterai aktif. Atur Baterai ke \"Tidak Dibatasi\" agar Auto Backup tidak dimatikan Android setelah beberapa jam.",
                                    actionLabel = "Atur Baterai",
                                    onAction = onRequestBatteryUnrestricted
                                )
                            }
                        }
                    }

                    warnings.forEachIndexed { idx, rowContent ->
                        if (idx > 0) {
                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 6.dp),
                                color = glass.divider
                            )
                        }
                        rowContent()
                    }
                }
            }
        }

        // Active File Transfer Progress Card (if uploading or restoring)
        item {
            AnimatedVisibility(visible = activeTransfer != null) {
                activeTransfer?.let { progress ->
                    val fraction = if (progress.totalBytes > 0) {
                        (progress.transferredBytes.toFloat() / progress.totalBytes.toFloat()).coerceIn(0f, 1f)
                    } else 0f
                    val transferAccent = if (progress.isRestore) glass.accentViolet else glass.accentCyan

                    LiquidGlassCard(
                        elevated = true,
                        accentGlow = transferAccent
                    ) {
                        LiquidSectionHeader(
                            icon = if (progress.isRestore) Icons.Default.Restore else Icons.Default.CloudSync,
                            title = if (progress.isRestore) "Memulihkan File..." else "Sedang Mengunggah...",
                            iconTint = transferAccent,
                            trailing = {
                                LiquidStatusPill(
                                    text = "Bagian ${progress.currentPart}/${progress.totalParts}",
                                    color = transferAccent
                                )
                            }
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = progress.displayName,
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = glass.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = "${progress.statusNote} • ${BackupAndRestoreOrchestrator.formatBytes(progress.transferredBytes)} / ${BackupAndRestoreOrchestrator.formatBytes(progress.totalBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = glass.textSecondary
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(ProgressBarShape8),
                            color = transferAccent,
                            trackColor = glass.fieldSurface
                        )
                    }
                }
            }
        }

        // Dual Bot Connection Cards (Backup Bot & Logging Bot) — symmetrical height
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Max),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                BotStatusMiniCard(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    title = "Backup Bot",
                    summary = backupBot,
                    testTag = "card_backup_bot",
                    onClick = { onOpenBotConfig(true) }
                )
                BotStatusMiniCard(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    title = "Logging Bot",
                    summary = loggingBot,
                    testTag = "card_logging_bot",
                    onClick = { onOpenBotConfig(false) }
                )
            }
        }

        // Auto Backup Master Switch + Primary Actions
        item {
            LiquidGlassCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Auto Backup Otomatis",
                            style = MaterialTheme.typography.titleLarge,
                            color = glass.textPrimary
                        )
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = if (settings.autoBackupEnabled) {
                                "Aktif memantau media baru (${settings.networkPolicy.label})"
                            } else {
                                "Nonaktif — aktifkan untuk deteksi media baru otomatis"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = glass.textSecondary
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Switch(
                        checked = settings.autoBackupEnabled,
                        onCheckedChange = onToggleAutoBackup,
                        modifier = Modifier.testTag("switch_auto_backup_home"),
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = glass.onAccent,
                            checkedTrackColor = glass.accentCyan,
                            uncheckedThumbColor = glass.textSecondary,
                            uncheckedTrackColor = glass.fieldSurface,
                            uncheckedBorderColor = glass.fieldBorder
                        )
                    )
                }

                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 14.dp),
                    color = glass.divider
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    LiquidGlassButton(
                        text = "Pilih File",
                        icon = Icons.Default.CloudUpload,
                        onClick = onPickFilesForBackup,
                        modifier = Modifier.weight(1f),
                        isPrimary = true,
                        testTag = "btn_pick_files"
                    )
                    LiquidGlassButton(
                        text = "Foto / Video",
                        icon = Icons.Default.PhotoLibrary,
                        onClick = onPickPhotosVideosForBackup,
                        modifier = Modifier.weight(1f),
                        isPrimary = false,
                        testTag = "btn_pick_media"
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    LiquidGlassButton(
                        text = "Backup Sekarang",
                        icon = Icons.Default.CloudSync,
                        onClick = onTriggerBackupNow,
                        modifier = Modifier.weight(1f),
                        isPrimary = false,
                        testTag = "btn_backup_now"
                    )
                    LiquidGlassButton(
                        text = "Pindai Lama",
                        icon = Icons.Default.History,
                        onClick = onScanOldFiles,
                        modifier = Modifier.weight(1f),
                        isPrimary = false,
                        testTag = "btn_scan_old_files"
                    )
                }
            }
        }

        // Real Metadata Statistics Grid (symmetrical equal-height tiles)
        item {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Max),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    StatMetricCard(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        icon = Icons.Default.CloudDone,
                        label = "Total File Tercadangkan",
                        value = "$completedCount File",
                        accentColor = glass.statusSuccess
                    )
                    StatMetricCard(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        icon = Icons.Default.Storage,
                        label = "Total Ukuran Backup",
                        value = BackupAndRestoreOrchestrator.formatBytes(totalBackedUpBytes),
                        accentColor = glass.accentCyan
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Max),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    StatMetricCard(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        icon = Icons.Default.CloudSync,
                        label = "Antrean / Diproses",
                        value = "$queuedCount Antre • $activeCount Aktif",
                        accentColor = glass.accentViolet
                    )
                    val formattedLastBackup = remember(lastBackupTimeMillis) {
                        if (lastBackupTimeMillis != null && lastBackupTimeMillis > 0L) {
                            dateFormatter.format(Date(lastBackupTimeMillis))
                        } else {
                            "Belum Ada"
                        }
                    }
                    StatMetricCard(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        icon = Icons.Default.History,
                        label = "Backup Berhasil Terakhir",
                        value = formattedLastBackup,
                        accentColor = glass.statusWarning
                    )
                }
            }
        }

        // Shortcut Cards to Collection, Restore, and Log & Monitoring
        item {
            LiquidGlassCard {
                LiquidSectionHeader(
                    icon = Icons.Default.Bolt,
                    title = "Pintasan Cepat",
                    subtitle = "Akses langsung galeri cloud dan pemantauan transfer",
                    iconTint = glass.accentViolet
                )
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    LiquidGlassButton(
                        text = "Koleksi & Restore",
                        icon = Icons.Default.FolderSpecial,
                        onClick = onNavigateToCollection,
                        modifier = Modifier.weight(1f),
                        isPrimary = false,
                        testTag = "shortcut_collection"
                    )
                    LiquidGlassButton(
                        text = "Log & Antrean",
                        icon = Icons.AutoMirrored.Filled.ListAlt,
                        onClick = onNavigateToActivity,
                        modifier = Modifier.weight(1f),
                        isPrimary = false,
                        testTag = "shortcut_activity"
                    )
                }
            }
        }
    }
}

@Composable
private fun BotStatusMiniCard(
    modifier: Modifier = Modifier,
    title: String,
    summary: BotConnectionSummary,
    testTag: String,
    onClick: () -> Unit
) {
    val glass = LocalLiquidGlassColors.current
    val badgeColor = when (summary.status) {
        com.example.security.BotConfigStatus.BERHASIL -> glass.statusSuccess
        com.example.security.BotConfigStatus.BELUM_DIVERIFIKASI -> glass.statusWarning
        com.example.security.BotConfigStatus.GAGAL -> glass.statusError
        com.example.security.BotConfigStatus.BELUM_DIKONFIGURASI -> glass.textSecondary
    }
    val statusIcon = when (summary.status) {
        com.example.security.BotConfigStatus.BERHASIL -> Icons.Default.CheckCircle
        com.example.security.BotConfigStatus.BELUM_DIVERIFIKASI -> Icons.Default.WarningAmber
        com.example.security.BotConfigStatus.GAGAL -> Icons.Default.ErrorOutline
        com.example.security.BotConfigStatus.BELUM_DIKONFIGURASI -> Icons.Default.ErrorOutline
    }

    LiquidGlassCard(
        modifier = modifier.testTag(testTag),
        contentPadding = 14.dp,
        accentGlow = badgeColor,
        onClick = onClick
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = glass.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Icon(
                imageVector = statusIcon,
                contentDescription = summary.statusBadge,
                tint = badgeColor,
                modifier = Modifier.size(18.dp)
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
        LiquidStatusPill(
            text = summary.statusBadge,
            color = badgeColor
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = summary.detailNote,
            style = MaterialTheme.typography.bodySmall,
            color = glass.textSecondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun StatMetricCard(
    modifier: Modifier = Modifier,
    icon: ImageVector,
    label: String,
    value: String,
    accentColor: Color
) {
    val glass = LocalLiquidGlassColors.current
    val iconBg = remember(accentColor, glass.isDark) {
        accentColor.copy(alpha = if (glass.isDark) 0.14f else 0.11f)
    }
    val iconBorder = remember(accentColor, glass.isDark) {
        accentColor.copy(alpha = if (glass.isDark) 0.30f else 0.24f)
    }
    LiquidGlassCard(
        modifier = modifier,
        contentPadding = 14.dp
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(MetricIconShape11)
                .background(iconBg)
                .border(1.dp, iconBorder, MetricIconShape11),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = accentColor,
                modifier = Modifier.size(18.dp)
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
            color = glass.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = glass.textSecondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun WarningRowItem(
    icon: ImageVector,
    text: String,
    actionLabel: String,
    onAction: () -> Unit
) {
    val glass = LocalLiquidGlassColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = glass.statusWarning,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = glass.textSecondary
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        LiquidGlassButton(
            text = actionLabel,
            onClick = onAction,
            isPrimary = false
        )
    }
}
