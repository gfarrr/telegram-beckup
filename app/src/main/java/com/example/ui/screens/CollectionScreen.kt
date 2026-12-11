package com.example.ui.screens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlayCircleFilled
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Precision
import com.example.ServiceLocator
import com.example.backup.BackupAndRestoreOrchestrator
import com.example.backup.BackupMediaMetadataHelper
import com.example.backup.UniversalFileDescriptor
import com.example.backup.UniversalFileFormatResolver
import com.example.backup.UniversalFormatFamily
import com.example.data.db.BackupItemEntity
import com.example.data.db.CollectionBackupBadgeState
import com.example.data.db.collectionBadgeState
import com.example.data.db.effectiveGalleryTimestamp
import com.example.ui.CollectionTab
import com.example.ui.SortOption
import com.example.ui.components.LiquidGlassButton
import com.example.ui.components.LiquidGlassCard
import com.example.ui.components.LiquidOptionChip
import com.example.ui.components.LiquidStatusPill
import com.example.ui.theme.LocalLiquidGlassColors
import com.example.ui.theme.LocalLowEndRenderMode
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

// Warna indikator status:
// - Centang Hijau: Sudah di-backup (Tersedia di Lokal + Cloud)
// - Awan Centang Cyan/Teal: Hanya di Cloud (Sudah Backup, File Lokal Tidak Ada)
// - Jam Oranye: Sedang dalam proses
// - Awan Backup Biru: Belum di-backup (Hanya di Lokal)
private val BadgeGreenColor = Color(0xFF10B981)
private val BadgeCloudOnlyColor = Color(0xFF2DD4BF)
private val BadgeOrangeColor = Color(0xFFF59E0B)
private val BadgeBlueColor = Color(0xFF38BDF8)

private val TileShape16 = RoundedCornerShape(16.dp)
private val ThumbShape14 = RoundedCornerShape(14.dp)
private val BadgeCloudShape8 = RoundedCornerShape(8.dp)
private val TooltipShape12 = RoundedCornerShape(12.dp)
private val PillShape50 = RoundedCornerShape(50)
private val TileBottomScrimBrush = Brush.verticalGradient(
    colors = listOf(Color.Transparent, Color(0xCC040A14))
)
private val BadgeDarkBgColor = Color(0xD907101F)
private val MoreButtonBgColor = Color(0x88040A14)
private val CloudBadgeBgColor = Color(0xCC061326)

private val localVideoThumbSemaphore = Semaphore(2)
private val localCoverExtractSemaphore = Semaphore(2)
private val remoteCoverFetchSemaphore = Semaphore(2)

object CollectionCoverMemoryCache {
    private const val MAX_CACHE_KB = 16 * 1024 // 16 MiB batas maksimum memori sampul
    private const val MAX_ITEM_COUNT = 96
    @Volatile
    private var maxItemLimit = MAX_ITEM_COUNT

    private val cache = object : LruCache<String, ImageBitmap>(MAX_CACHE_KB) {
        override fun sizeOf(key: String, value: ImageBitmap): Int {
            val estimatedBytes = value.width.toLong().coerceAtLeast(1L) *
                value.height.toLong().coerceAtLeast(1L) * 2L
            return (estimatedBytes / 1024L).toInt().coerceAtLeast(1)
        }
    }

    fun configureForLowEnd(isLowEnd: Boolean) {
        val targetMaxItems = if (isLowEnd) 56 else MAX_ITEM_COUNT
        maxItemLimit = targetMaxItems
        if (isLowEnd && cache.size() > 8 * 1024) {
            cache.trimToSize(6 * 1024)
        }
    }

    fun get(key: String): ImageBitmap? = cache.get(key)

    fun put(key: String, bitmap: ImageBitmap) {
        if (cache.get(key) == null && cache.size() > 0 && cache.putCount() % 8 == 0) {
            if (cache.snapshot().size >= maxItemLimit) {
                cache.trimToSize((cache.size() * 3) / 4)
            }
        }
        cache.put(key, bitmap)
    }

    fun sizeKb(): Int = cache.size()

    fun itemCount(): Int = cache.snapshot().size

    fun trimMemory(level: Int) {
        when {
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE ||
                level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                cache.evictAll()
            }
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level == android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                level == android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> {
                cache.trimToSize(cache.size() / 2)
            }
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> {
                cache.trimToSize((cache.size() * 3) / 4)
            }
        }
    }

    fun clear() {
        cache.evictAll()
    }
}

/**
 * Mendekode bitmap gambar/sampul dengan downsampling ke ukuran thumbnail (~280px)
 * dan format RGB_565 untuk menghemat penggunaan RAM hingga 95% pada perangkat tua.
 */
fun decodeSampledBitmapFromPath(path: String, maxDim: Int = 280): ImageBitmap? {
    return runCatching {
        val boundsOptions = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeFile(path, boundsOptions)
        val origWidth = boundsOptions.outWidth
        val origHeight = boundsOptions.outHeight
        if (origWidth <= 0 || origHeight <= 0) return null

        var inSampleSize = 1
        val maxOriginal = maxOf(origWidth, origHeight)
        while (maxOriginal / (inSampleSize * 2) >= maxDim) {
            inSampleSize *= 2
        }

        val decodeOptions = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        BitmapFactory.decodeFile(path, decodeOptions)?.asImageBitmap()
    }.getOrNull()
}

/**
 * Mendekode thumbnail video lokal secara aman pada background thread dengan batas konkurensi Semaphore(3)
 * agar tidak membebani CPU/RAM saat menggulir cepat.
 * Mengembalikan Pair(bitmap, isLocalFileMissing).
 */
private suspend fun decodeLocalVideoThumbnail(
    context: Context,
    uriStr: String,
    maxDim: Int = 280
): Pair<Bitmap?, Boolean> = localVideoThumbSemaphore.withPermit {
    withContext(Dispatchers.IO) {
        val parsedUri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return@withContext (null to true)
        var resolvedLocalFile: File? = null
        if (parsedUri.scheme.equals("file", ignoreCase = true)) {
            val f = parsedUri.path?.let { File(it) }
            if (f == null || !f.exists() || f.length() <= 0L) {
                return@withContext (null to true)
            }
            resolvedLocalFile = f
        } else if (parsedUri.scheme.equals("content", ignoreCase = true)) {
            val exists = runCatching {
                context.contentResolver.openAssetFileDescriptor(parsedUri, "r")?.use { true }
                    ?: context.contentResolver.openInputStream(parsedUri)?.use { true }
                    ?: false
            }.getOrDefault(false)
            if (!exists) {
                return@withContext (null to true)
            }
        } else {
            return@withContext (null to true)
        }

        val bmp = BackupMediaMetadataHelper.extractVideoThumbnailBitmap(
            context = context,
            sourceUri = parsedUri,
            localFile = resolvedLocalFile,
            maxDim = maxDim
        )
        (bmp to false)
    }
}

private fun isItemCloudOnly(
    item: BackupItemEntity,
    missingLocalItemIds: Set<String>
): Boolean {
    if (item.collectionBadgeState != CollectionBackupBadgeState.SUDAH_BACKUP) return false
    return item.id in missingLocalItemIds ||
        item.sourceUri.startsWith("deleted_local://") ||
        item.sourceUri.isBlank()
}

internal enum class CollectionStatusFilter {
    ALL,
    BACKED_UP,
    CLOUD_ONLY,
    IN_PROGRESS,
    NOT_BACKED_UP
}

@Immutable
data class PreparedCollectionCell(
    val item: BackupItemEntity,
    val isCloudOnly: Boolean,
    val badgeState: CollectionBackupBadgeState,
    val formattedSize: String,
    val descriptor: UniversalFileDescriptor,
    val isPhoto: Boolean,
    val isVideo: Boolean,
    val isMusic: Boolean
)

@Immutable
sealed class CollectionRowItem(val key: String) {
    data class DateHeader(
        val dateText: String,
        val count: Int,
        val timestamp: Long
    ) : CollectionRowItem("header_$dateText")

    data class GridRow(
        val rowKey: String,
        val cells: List<PreparedCollectionCell>,
        val dateLabel: String
    ) : CollectionRowItem(rowKey)

    data class ListItem(
        val cell: PreparedCollectionCell,
        val formattedTime: String,
        val dateLabel: String
    ) : CollectionRowItem("list_${cell.item.id}")
}

@Immutable
internal data class CollectionScreenSnapshot(
    val displayedCount: Int = 0,
    val backedUpCount: Int = 0,
    val cloudOnlyCount: Int = 0,
    val inProgressCount: Int = 0,
    val notBackedUpCount: Int = 0,
    val rows: List<CollectionRowItem> = emptyList(),
    val visibleItems: List<BackupItemEntity> = emptyList()
)

internal fun buildCollectionSnapshot(
    items: List<BackupItemEntity>,
    missingLocalItemIds: Set<String>,
    selectedStatusFilter: CollectionStatusFilter,
    isGridView: Boolean
): CollectionScreenSnapshot {
    if (items.isEmpty()) {
        return CollectionScreenSnapshot()
    }
    var backedUp = 0
    var cloudOnlyCount = 0
    var inProgress = 0
    var notBackedUp = 0

    val locale = Locale.forLanguageTag("id-ID")
    val dateGroupFormatter = SimpleDateFormat("EEEE, dd MMMM yyyy", locale)
    val timeFormatter = SimpleDateFormat("HH:mm", locale)
    val cal = Calendar.getInstance()
    val tempDate = Date()
    val dayLabelCache = HashMap<Int, String>()
    val dateGroups = LinkedHashMap<String, MutableList<PreparedCollectionCell>>()
    val visibleItems = ArrayList<BackupItemEntity>(items.size)
    var filteredCount = 0

    for (item in items) {
        val badgeState = item.collectionBadgeState
        val cloudOnly = if (badgeState == CollectionBackupBadgeState.SUDAH_BACKUP) {
            item.id in missingLocalItemIds ||
                item.sourceUri.startsWith("deleted_local://") ||
                item.sourceUri.isBlank()
        } else {
            false
        }
        when (badgeState) {
            CollectionBackupBadgeState.SUDAH_BACKUP -> {
                backedUp++
                if (cloudOnly) cloudOnlyCount++
            }
            CollectionBackupBadgeState.PROSES_BACKUP -> inProgress++
            CollectionBackupBadgeState.BELUM_BACKUP -> notBackedUp++
        }

        val matchesFilter = when (selectedStatusFilter) {
            CollectionStatusFilter.ALL -> true
            CollectionStatusFilter.BACKED_UP -> badgeState == CollectionBackupBadgeState.SUDAH_BACKUP
            CollectionStatusFilter.CLOUD_ONLY -> cloudOnly
            CollectionStatusFilter.IN_PROGRESS -> badgeState == CollectionBackupBadgeState.PROSES_BACKUP
            CollectionStatusFilter.NOT_BACKED_UP -> badgeState == CollectionBackupBadgeState.BELUM_BACKUP
        }
        if (!matchesFilter) continue

        filteredCount++
        visibleItems.add(item)
        val descriptor = UniversalFileFormatResolver.resolve(item.displayName, item.mimeType)
        val isPhoto = item.category == "PHOTO" || descriptor.formatFamily == UniversalFormatFamily.PHOTO
        val isVideo = item.category == "VIDEO" || descriptor.formatFamily == UniversalFormatFamily.VIDEO
        val isMusic = item.category == "MUSIC" || descriptor.formatFamily == UniversalFormatFamily.AUDIO

        val prepared = PreparedCollectionCell(
            item = item,
            isCloudOnly = cloudOnly,
            badgeState = badgeState,
            formattedSize = BackupAndRestoreOrchestrator.formatBytes(item.sizeBytes),
            descriptor = descriptor,
            isPhoto = isPhoto,
            isVideo = isVideo,
            isMusic = isMusic
        )

        val ts = item.effectiveGalleryTimestamp
        cal.timeInMillis = ts
        val dayKey = cal.get(Calendar.YEAR) * 1000 + cal.get(Calendar.DAY_OF_YEAR)
        val dateHeader = dayLabelCache.getOrPut(dayKey) {
            tempDate.time = ts
            dateGroupFormatter.format(tempDate)
        }
        dateGroups.getOrPut(dateHeader) { ArrayList() }.add(prepared)
    }

    val result = ArrayList<CollectionRowItem>(filteredCount + dateGroups.size)
    dateGroups.forEach { (dateHeader, dayCells) ->
        val firstTs = dayCells.firstOrNull()?.item?.effectiveGalleryTimestamp ?: 0L
        result.add(CollectionRowItem.DateHeader(dateHeader, dayCells.size, firstTs))
        if (isGridView) {
            var idx = 0
            while (idx < dayCells.size) {
                val end = (idx + 3).coerceAtMost(dayCells.size)
                val rowCells = dayCells.subList(idx, end)
                result.add(
                    CollectionRowItem.GridRow(
                        rowKey = "row_${dateHeader}_${idx}_${rowCells[0].item.id}",
                        cells = rowCells,
                        dateLabel = dateHeader
                    )
                )
                idx = end
            }
        } else {
            for (cell in dayCells) {
                tempDate.time = cell.item.effectiveGalleryTimestamp
                result.add(
                    CollectionRowItem.ListItem(
                        cell = cell,
                        formattedTime = timeFormatter.format(tempDate),
                        dateLabel = dateHeader
                    )
                )
            }
        }
    }

    return CollectionScreenSnapshot(
        displayedCount = filteredCount,
        backedUpCount = backedUp,
        cloudOnlyCount = cloudOnlyCount,
        inProgressCount = inProgress,
        notBackedUpCount = notBackedUp,
        rows = result,
        visibleItems = visibleItems
    )
}

@Composable
fun CollectionScreen(
    items: List<BackupItemEntity>,
    missingLocalItemIds: Set<String> = emptySet(),
    selectedTab: CollectionTab,
    searchQuery: String,
    sortOption: SortOption,
    onSelectTab: (CollectionTab) -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onSortOptionChange: (SortOption) -> Unit,
    onItemClick: (BackupItemEntity) -> Unit,
    onRestoreClick: (BackupItemEntity) -> Unit,
    onBackupNowClick: (BackupItemEntity) -> Unit = {},
    onOpenExternalClick: (BackupItemEntity) -> Unit = {},
    onViewDetailClick: (BackupItemEntity) -> Unit = {},
    onDeleteClick: (BackupItemEntity) -> Unit = {},
    onPickFilesToBackup: () -> Unit,
    isMultiSelectMode: Boolean = false,
    selectedItemIds: Set<String> = emptySet(),
    onEnterMultiSelect: (BackupItemEntity) -> Unit = {},
    onToggleItemSelection: (BackupItemEntity) -> Unit = {},
    onSelectAllClick: (List<BackupItemEntity>) -> Unit = {},
    onExitMultiSelect: () -> Unit = {},
    onBatchDeleteClick: () -> Unit = {}
) {
    val context = LocalContext.current
    val glass = LocalLiquidGlassColors.current
    val lowEndMode = LocalLowEndRenderMode.current
    val orchestrator = remember(context) {
        ServiceLocator.getInstance(context.applicationContext).orchestrator
    }
    LaunchedEffect(lowEndMode) {
        CollectionCoverMemoryCache.configureForLowEnd(lowEndMode)
    }

    BackHandler(enabled = isMultiSelectMode) {
        onExitMultiSelect()
    }

    var sortMenuExpanded by remember { mutableStateOf(false) }
    var isGridView by remember { mutableStateOf(true) }
    var selectedStatusFilter by remember { mutableStateOf(CollectionStatusFilter.ALL) }

    var isPreparingInitialSnapshot by remember { mutableStateOf(items.size > 15) }
    var snapshot by remember {
        mutableStateOf(
            if (items.size <= 15) {
                buildCollectionSnapshot(items, missingLocalItemIds, selectedStatusFilter, isGridView)
            } else {
                CollectionScreenSnapshot()
            }
        )
    }

    LaunchedEffect(items, missingLocalItemIds, selectedStatusFilter, isGridView) {
        snapshot = if (items.size <= 15) {
            buildCollectionSnapshot(items, missingLocalItemIds, selectedStatusFilter, isGridView)
        } else {
            withContext(Dispatchers.Default) {
                buildCollectionSnapshot(items, missingLocalItemIds, selectedStatusFilter, isGridView)
            }
        }
        isPreparingInitialSnapshot = false
    }

    val backedUpCount = snapshot.backedUpCount
    val cloudOnlyCount = snapshot.cloudOnlyCount
    val inProgressCount = snapshot.inProgressCount
    val notBackedUpCount = snapshot.notBackedUpCount
    val flattenedRows = snapshot.rows

    val listState = rememberLazyListState()

    // Reset posisi scroll ke atas saat kategori atau filter status diubah
    LaunchedEffect(selectedTab, selectedStatusFilter) {
        listState.scrollToItem(0)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
            .testTag("collection_screen")
    ) {
        Spacer(modifier = Modifier.height(10.dp))

        // Header: Mode Pilih Banyak File (Multi-Select) vs Header Standar Galeri & Sortir
        if (isMultiSelectMode) {
            val visibleItems = snapshot.visibleItems
            val allVisibleSelected = visibleItems.isNotEmpty() && visibleItems.all { it.id in selectedItemIds }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(glass.dockSurface)
                    .border(1.dp, glass.accentCyan.copy(alpha = 0.50f), RoundedCornerShape(18.dp))
                    .padding(horizontal = 8.dp, vertical = 6.dp)
                    .testTag("collection_selection_action_bar"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    IconButton(
                        onClick = onExitMultiSelect,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("btn_cancel_multi_select")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Batalkan Pilih Banyak File",
                            tint = glass.textPrimary
                        )
                    }
                    Column(modifier = Modifier.padding(start = 4.dp)) {
                        Text(
                            text = "${selectedItemIds.size} dipilih",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = glass.accentCyan,
                            modifier = Modifier.testTag("text_selected_count")
                        )
                        Text(
                            text = "Ketuk item untuk memilih atau batal",
                            style = MaterialTheme.typography.labelSmall,
                            color = glass.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = { onSelectAllClick(visibleItems) },
                        enabled = visibleItems.isNotEmpty(),
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                if (allVisibleSelected) {
                                    glass.accentCyan.copy(alpha = if (glass.isDark) 0.22f else 0.14f)
                                } else {
                                    glass.fieldSurface
                                }
                            )
                            .border(
                                width = 1.dp,
                                color = if (allVisibleSelected) glass.accentCyan else glass.fieldBorder,
                                shape = RoundedCornerShape(14.dp)
                            )
                            .testTag("btn_select_all_collection")
                    ) {
                        Icon(
                            imageVector = Icons.Default.DoneAll,
                            contentDescription = if (allVisibleSelected) "Batal Pilih Semua" else "Pilih Semua yang Tampil",
                            tint = if (allVisibleSelected) glass.accentCyan else glass.textPrimary
                        )
                    }

                    LiquidGlassButton(
                        text = if (selectedItemIds.isNotEmpty()) "Hapus (${selectedItemIds.size})" else "Hapus",
                        icon = Icons.Default.Delete,
                        onClick = onBatchDeleteClick,
                        enabled = selectedItemIds.isNotEmpty(),
                        isPrimary = true,
                        testTag = "btn_batch_delete_collection"
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Galeri & Koleksi",
                        style = MaterialTheme.typography.headlineMedium,
                        color = glass.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "${snapshot.displayedCount} item • Ketuk untuk lihat langsung",
                        style = MaterialTheme.typography.bodySmall,
                        color = glass.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = { isGridView = !isGridView },
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(glass.fieldSurface)
                            .border(1.dp, glass.fieldBorder, RoundedCornerShape(14.dp))
                            .testTag("btn_toggle_gallery_layout")
                    ) {
                        Icon(
                            imageVector = if (isGridView) Icons.AutoMirrored.Filled.ViewList else Icons.Default.GridView,
                            contentDescription = if (isGridView) "Tampilan Daftar" else "Tampilan Grid Galeri",
                            tint = glass.accentCyan
                        )
                    }

                    Box {
                        LiquidGlassButton(
                            text = sortOption.label,
                            icon = Icons.AutoMirrored.Filled.Sort,
                            onClick = { sortMenuExpanded = true },
                            isPrimary = false,
                            testTag = "btn_sort_collection"
                        )
                        DropdownMenu(
                            expanded = sortMenuExpanded,
                            onDismissRequest = { sortMenuExpanded = false }
                        ) {
                            SortOption.entries.forEach { option ->
                                DropdownMenuItem(
                                    text = { Text(option.label) },
                                    onClick = {
                                        onSortOptionChange(option)
                                        sortMenuExpanded = false
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Search Bar
        OutlinedTextField(
            value = searchQuery,
            onValueChange = onSearchQueryChange,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("input_search_collection"),
            placeholder = {
                Text(
                    text = "Cari nama file, ekstensi, atau SHA-256...",
                    color = glass.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            leadingIcon = {
                Icon(Icons.Default.Search, contentDescription = "Cari", tint = glass.accentCyan)
            },
            trailingIcon = {
                if (searchQuery.isNotBlank()) {
                    IconButton(onClick = { onSearchQueryChange("") }) {
                        Icon(Icons.Default.Clear, contentDescription = "Hapus Pencarian", tint = glass.textSecondary)
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(18.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = glass.accentCyan,
                unfocusedBorderColor = glass.fieldBorder,
                focusedContainerColor = glass.fieldSurface,
                unfocusedContainerColor = glass.fieldSurface,
                focusedTextColor = glass.textPrimary,
                unfocusedTextColor = glass.textPrimary,
                cursorColor = glass.accentCyan
            )
        )

        Spacer(modifier = Modifier.height(10.dp))

        // Category Tabs: Semua, Foto, Video, File, Musik
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CollectionTab.entries.forEach { tab ->
                val selected = tab == selectedTab
                LiquidOptionChip(
                    label = tab.label,
                    selected = selected,
                    accentColor = glass.accentCyan,
                    onClick = { onSelectTab(tab) },
                    testTag = "tab_${tab.name.lowercase()}"
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Indikator & Filter Status Backup:
        // - Centang Hijau: Sudah di-backup (Lokal + Cloud / Semua Backup)
        // - Awan Centang Cyan: Hanya di Cloud (file lokal sudah tidak ada)
        // - Jam Oranye: Sedang proses
        // - Awan Biru: Belum di-backup
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .testTag("collection_status_filter_row"),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            StatusFilterChip(
                label = "Semua (${items.size})",
                icon = null,
                accentColor = glass.accentCyan,
                selected = selectedStatusFilter == CollectionStatusFilter.ALL,
                onClick = { selectedStatusFilter = CollectionStatusFilter.ALL },
                testTag = "filter_status_all"
            )
            StatusFilterChip(
                label = "Sudah Backup ($backedUpCount)",
                icon = Icons.Default.CheckCircle,
                accentColor = glass.statusSuccess,
                selected = selectedStatusFilter == CollectionStatusFilter.BACKED_UP,
                onClick = {
                    selectedStatusFilter = if (selectedStatusFilter == CollectionStatusFilter.BACKED_UP) {
                        CollectionStatusFilter.ALL
                    } else {
                        CollectionStatusFilter.BACKED_UP
                    }
                },
                testTag = "filter_status_backed_up"
            )
            StatusFilterChip(
                label = "Hanya Cloud ($cloudOnlyCount)",
                icon = Icons.Default.CloudDone,
                accentColor = glass.badgeCloudOnly,
                selected = selectedStatusFilter == CollectionStatusFilter.CLOUD_ONLY,
                onClick = {
                    selectedStatusFilter = if (selectedStatusFilter == CollectionStatusFilter.CLOUD_ONLY) {
                        CollectionStatusFilter.ALL
                    } else {
                        CollectionStatusFilter.CLOUD_ONLY
                    }
                },
                testTag = "filter_status_cloud_only"
            )
            StatusFilterChip(
                label = "Proses ($inProgressCount)",
                icon = Icons.Default.Schedule,
                accentColor = glass.statusWarning,
                selected = selectedStatusFilter == CollectionStatusFilter.IN_PROGRESS,
                onClick = {
                    selectedStatusFilter = if (selectedStatusFilter == CollectionStatusFilter.IN_PROGRESS) {
                        CollectionStatusFilter.ALL
                    } else {
                        CollectionStatusFilter.IN_PROGRESS
                    }
                },
                testTag = "filter_status_in_progress"
            )
            StatusFilterChip(
                label = "Belum Backup ($notBackedUpCount)",
                icon = Icons.Default.CloudUpload,
                accentColor = glass.badgeInfo,
                selected = selectedStatusFilter == CollectionStatusFilter.NOT_BACKED_UP,
                onClick = {
                    selectedStatusFilter = if (selectedStatusFilter == CollectionStatusFilter.NOT_BACKED_UP) {
                        CollectionStatusFilter.ALL
                    } else {
                        CollectionStatusFilter.NOT_BACKED_UP
                    }
                },
                testTag = "filter_status_not_backed_up"
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        if (flattenedRows.isEmpty() && isPreparingInitialSnapshot && items.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = 110.dp),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(color = glass.accentCyan)
            }
        } else if (flattenedRows.isEmpty()) {
            // Empty State
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = 110.dp),
                contentAlignment = Alignment.Center
            ) {
                LiquidGlassCard(
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.InsertDriveFile,
                            contentDescription = null,
                            tint = glass.accentCyan,
                            modifier = Modifier.size(48.dp)
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = if (searchQuery.isNotBlank() || selectedStatusFilter != CollectionStatusFilter.ALL) {
                                "Tidak Ada File yang Sesuai Filter"
                            } else {
                                "Belum Ada File di Kategori ${selectedTab.label}"
                            },
                            style = MaterialTheme.typography.titleLarge,
                            color = glass.textPrimary,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Semua foto, video, dan file di perangkat akan tampil di sini dari terbaru hingga terlama lengkap dengan tanda status backup.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = glass.textSecondary,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        LiquidGlassButton(
                            text = "Pilih / Tambah File Perangkat",
                            onClick = onPickFilesToBackup,
                            isPrimary = true
                        )
                    }
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("collection_list_container")
            ) {
                val showScrollbar = flattenedRows.size > 4

                Row(
                    modifier = Modifier.fillMaxSize(),
                    verticalAlignment = Alignment.Top
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        contentPadding = PaddingValues(bottom = 115.dp, end = if (showScrollbar) 6.dp else 0.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(
                            items = flattenedRows,
                            key = { it.key },
                            contentType = { row ->
                                when (row) {
                                    is CollectionRowItem.DateHeader -> 0
                                    is CollectionRowItem.GridRow -> 1
                                    is CollectionRowItem.ListItem -> 2
                                }
                            }
                        ) { row ->
                            when (row) {
                                is CollectionRowItem.DateHeader -> {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = 6.dp, bottom = 2.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = row.dateText,
                                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                            color = glass.accentCyan
                                        )
                                        Text(
                                            text = "${row.count} item",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = glass.textSecondary
                                        )
                                    }
                                }

                                is CollectionRowItem.GridRow -> {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        for (colIndex in 0 until 3) {
                                            val cell = row.cells.getOrNull(colIndex)
                                            if (cell != null) {
                                                val itemSelected = cell.item.id in selectedItemIds
                                                Box(modifier = Modifier.weight(1f)) {
                                                    GalleryGridTile(
                                                        cell = cell,
                                                        orchestrator = orchestrator,
                                                        lowEndMode = lowEndMode,
                                                        isMultiSelectMode = isMultiSelectMode,
                                                        isSelected = itemSelected,
                                                        onToggleSelection = onToggleItemSelection,
                                                        onEnterMultiSelect = onEnterMultiSelect,
                                                        onClick = onItemClick,
                                                        onRestoreClick = onRestoreClick,
                                                        onBackupNowClick = onBackupNowClick,
                                                        onOpenExternalClick = onOpenExternalClick,
                                                        onViewDetailClick = onViewDetailClick,
                                                        onDeleteClick = onDeleteClick
                                                    )
                                                }
                                            } else {
                                                Spacer(modifier = Modifier.weight(1f))
                                            }
                                        }
                                    }
                                }

                                is CollectionRowItem.ListItem -> {
                                    CollectionItemCard(
                                        cell = row.cell,
                                        formattedTime = row.formattedTime,
                                        orchestrator = orchestrator,
                                        lowEndMode = lowEndMode,
                                        isMultiSelectMode = isMultiSelectMode,
                                        isSelected = row.cell.item.id in selectedItemIds,
                                        onToggleSelection = onToggleItemSelection,
                                        onEnterMultiSelect = onEnterMultiSelect,
                                        onClick = onItemClick,
                                        onRestoreClick = onRestoreClick,
                                        onBackupNowClick = onBackupNowClick,
                                        onOpenExternalClick = onOpenExternalClick,
                                        onViewDetailClick = onViewDetailClick,
                                        onDeleteClick = onDeleteClick
                                    )
                                }
                            }
                        }
                    }

                    // Jalur Scrollbar & Tooltip Tanggal Diisolasi dengan graphicsLayer agar scroll TIDAK memicu relayout LazyColumn
                    if (showScrollbar) {
                        CollectionScrollbarTrack(
                            listState = listState,
                            totalCount = flattenedRows.size
                        )
                    }
                }

                if (showScrollbar) {
                    CollectionScrollbarTooltipOverlay(
                        listState = listState,
                        flattenedRows = flattenedRows,
                        lowEndMode = lowEndMode,
                        modifier = Modifier.align(Alignment.CenterEnd)
                    )
                }
            }
        }
    }
}

@Composable
private fun CollectionScrollbarTrack(
    listState: LazyListState,
    totalCount: Int
) {
    val glass = LocalLiquidGlassColors.current
    val coroutineScope = rememberCoroutineScope()
    val density = LocalDensity.current
    var isThumbDragging by remember { mutableStateOf(false) }
    var dragProgress by remember { mutableStateOf<Float?>(null) }

    val listScrollProgress by remember(totalCount) {
        derivedStateOf {
            (listState.firstVisibleItemIndex.toFloat() / (totalCount - 1).coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
        }
    }
    val effectiveProgress = dragProgress ?: listScrollProgress

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxHeight()
            .padding(bottom = 115.dp, top = 8.dp, start = 2.dp)
            .width(14.dp)
            .testTag("collection_scrollbar_track")
            .pointerInput(totalCount) {
                detectVerticalDragGestures(
                    onDragStart = {
                        isThumbDragging = true
                        val curIdx = listState.firstVisibleItemIndex
                        dragProgress = (curIdx.toFloat() / (totalCount - 1).coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                    },
                    onDragEnd = {
                        isThumbDragging = false
                        dragProgress = null
                    },
                    onDragCancel = {
                        isThumbDragging = false
                        dragProgress = null
                    },
                    onVerticalDrag = { change, dragAmount ->
                        change.consume()
                        val trackHeight = size.height.toFloat()
                        val thumbHeightPx = 42.dp.toPx()
                        val usableTrack = (trackHeight - thumbHeightPx).coerceAtLeast(1f)
                        val curIdx = listState.firstVisibleItemIndex
                        val fallbackP = (curIdx.toFloat() / (totalCount - 1).coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                        val prevP = dragProgress ?: fallbackP
                        val nextP = (prevP + dragAmount / usableTrack).coerceIn(0f, 1f)
                        dragProgress = nextP
                        val targetIndex = (nextP * (totalCount - 1)).toInt().coerceIn(0, totalCount - 1)
                        coroutineScope.launch {
                            listState.scrollToItem(targetIndex)
                        }
                    }
                )
            },
        contentAlignment = Alignment.TopEnd
    ) {
        val trackHeightPx = constraints.maxHeight.toFloat()
        val thumbHeightDp = 42.dp
        val thumbHeightPx = with(density) { thumbHeightDp.toPx() }
        val usableTrackPx = (trackHeightPx - thumbHeightPx).coerceAtLeast(1f)
        val thumbOffsetPx = effectiveProgress * usableTrackPx

        Box(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .width(3.dp)
                .fillMaxHeight()
                .background(glass.divider, RoundedCornerShape(2.dp))
        )

        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .graphicsLayer { translationY = thumbOffsetPx }
                .size(width = 7.dp, height = thumbHeightDp)
                .clip(RoundedCornerShape(4.dp))
                .background(
                    if (isThumbDragging) glass.accentCyan else glass.accentCyan.copy(alpha = 0.65f)
                )
                .testTag("collection_scrollbar_thumb")
        )
    }
}

@Composable
private fun CollectionScrollbarTooltipOverlay(
    listState: LazyListState,
    flattenedRows: List<CollectionRowItem>,
    lowEndMode: Boolean,
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlassColors.current
    val density = LocalDensity.current
    var isScrollActive by remember { mutableStateOf(false) }

    val isListScrolling by remember {
        derivedStateOf { listState.isScrollInProgress }
    }

    LaunchedEffect(isListScrolling) {
        if (isListScrolling) {
            isScrollActive = true
        } else {
            delay(1200L)
            isScrollActive = false
        }
    }

    val totalCount = flattenedRows.size
    val listScrollProgress by remember(totalCount) {
        derivedStateOf {
            (listState.firstVisibleItemIndex.toFloat() / (totalCount - 1).coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
        }
    }

    val currentVisibleDate by remember(flattenedRows) {
        derivedStateOf {
            val idx = listState.firstVisibleItemIndex.coerceIn(0, (flattenedRows.size - 1).coerceAtLeast(0))
            when (val row = flattenedRows.getOrNull(idx)) {
                is CollectionRowItem.DateHeader -> row.dateText
                is CollectionRowItem.GridRow -> row.dateLabel
                is CollectionRowItem.ListItem -> row.dateLabel
                null -> ""
            }
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxHeight()
            .padding(bottom = 115.dp, top = 8.dp, end = 20.dp),
        contentAlignment = Alignment.TopEnd
    ) {
        val trackHeightPx = constraints.maxHeight.toFloat()
        val thumbHeightPx = with(density) { 42.dp.toPx() }
        val maxTooltipTopPx = with(density) { (maxHeight - 40.dp).coerceAtLeast(0.dp).toPx() }
        val usableTrackPx = (trackHeightPx - thumbHeightPx).coerceAtLeast(1f)
        val thumbOffsetPx = (listScrollProgress * usableTrackPx).coerceAtMost(maxTooltipTopPx)

        val showTooltip = isScrollActive && currentVisibleDate.isNotBlank()
        if (lowEndMode) {
            if (showTooltip) {
                Box(
                    modifier = Modifier
                        .graphicsLayer { translationY = thumbOffsetPx }
                        .align(Alignment.TopEnd)
                        .clip(TooltipShape12)
                        .background(glass.dialogSurface)
                        .border(1.dp, glass.accentCyan.copy(alpha = 0.50f), TooltipShape12)
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                        .testTag("scrollbar_date_tooltip")
                ) {
                    Text(
                        text = currentVisibleDate,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = glass.accentCyan,
                        maxLines = 1
                    )
                }
            }
        } else {
            AnimatedVisibility(
                visible = showTooltip,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .graphicsLayer { translationY = thumbOffsetPx }
                    .align(Alignment.TopEnd)
            ) {
                Box(
                    modifier = Modifier
                        .clip(TooltipShape12)
                        .background(glass.dialogSurface)
                        .border(1.dp, glass.accentCyan.copy(alpha = 0.50f), TooltipShape12)
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                        .testTag("scrollbar_date_tooltip")
                ) {
                    Text(
                        text = currentVisibleDate,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = glass.accentCyan,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusFilterChip(
    label: String,
    icon: ImageVector?,
    accentColor: Color,
    selected: Boolean,
    onClick: () -> Unit,
    testTag: String
) {
    val glass = LocalLiquidGlassColors.current
    Row(
        modifier = Modifier
            .clip(PillShape50)
            .background(
                if (selected) {
                    accentColor.copy(alpha = if (glass.isDark) 0.20f else 0.13f)
                } else {
                    glass.fieldSurface
                }
            )
            .border(
                width = 1.dp,
                color = if (selected) accentColor.copy(alpha = 0.55f) else glass.fieldBorder,
                shape = PillShape50
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = accentColor,
                modifier = Modifier.size(15.dp)
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
            ),
            color = if (selected) accentColor else glass.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Lencana visual status backup pada item koleksi:
 * - SUDAH_BACKUP + lokal tersedia: Centang Hijau
 * - SUDAH_BACKUP + lokal terhapus (Hanya di Cloud): Awan Centang Cyan/Teal
 * - PROSES_BACKUP: Jam Oranye
 * - BELUM_BACKUP: Awan Backup Biru
 */
@Composable
fun BackupStatusCornerBadge(
    badgeState: CollectionBackupBadgeState,
    isCloudOnly: Boolean = false,
    modifier: Modifier = Modifier,
    testTag: String? = null
) {
    val (icon, badgeColor, contentDesc) = when (badgeState) {
        CollectionBackupBadgeState.SUDAH_BACKUP -> if (isCloudOnly) {
            Triple(
                Icons.Default.CloudDone,
                BadgeCloudOnlyColor,
                "Hanya di Cloud (Sudah di-backup, tidak ada di lokal)"
            )
        } else {
            Triple(
                Icons.Default.CheckCircle,
                BadgeGreenColor,
                "Sudah di-backup (Tersedia di lokal & cloud)"
            )
        }
        CollectionBackupBadgeState.PROSES_BACKUP -> Triple(
            Icons.Default.Schedule,
            BadgeOrangeColor,
            "Sedang proses backup (Jam Oranye)"
        )
        CollectionBackupBadgeState.BELUM_BACKUP -> Triple(
            Icons.Default.CloudUpload,
            BadgeBlueColor,
            "Belum di-backup (Hanya di lokal)"
        )
    }

    Box(
        modifier = modifier
            .size(26.dp)
            .clip(CircleShape)
            .background(BadgeDarkBgColor)
            .border(1.2.dp, badgeColor.copy(alpha = 0.85f), CircleShape)
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDesc,
            tint = badgeColor,
            modifier = Modifier.size(17.dp)
        )
    }
}

/**
 * Komponen Sampul Visual (Cover Thumbnail) cerdas untuk halaman Koleksi:
 * 1. Mempertahankan sampul foto/video (`collection_covers`) secara permanen meskipun file asli di perangkat telah dihapus.
 * 2. Untuk video lokal, memuat frame thumbnail secara asinkron dengan Semaphore(3) agar scroll tetap ringan (tanpa ANR).
 * 3. Untuk item foto Cloud-Only (<= 15 MB) yang belum punya sampul di disk, mengunduh sampul otomatis tanpa memblokir UI.
 */
@Composable
private fun CollectionVisualCoverOrIcon(
    item: BackupItemEntity,
    descriptor: UniversalFileDescriptor,
    isPhoto: Boolean,
    isVideo: Boolean,
    isMusic: Boolean,
    isCloudOnly: Boolean,
    isCompactCard: Boolean,
    orchestrator: BackupAndRestoreOrchestrator,
    lowEndMode: Boolean
) {
    val context = LocalContext.current
    val glass = LocalLiquidGlassColors.current
    val thumbDecodePx = if (lowEndMode) 192 else 256

    val isVisualMedia = isPhoto || isVideo || isMusic || descriptor.supportsVisualThumbnail
    val hasValidLocalScheme = item.sourceUri.startsWith("content://") || item.sourceUri.startsWith("file://")
    val canPreviewLocalUri = !isCloudOnly && (isPhoto || isVideo) && hasValidLocalScheme
    val canExtractLocalVisual = !isCloudOnly && isVisualMedia && hasValidLocalScheme
    val cacheKey = remember(item.id, item.sha256) {
        "${item.id}_${item.sha256}"
    }

    // Jangan pernah memanggil BitmapFactory.decodeFile atau ContentResolver di Main UI thread!
    var coverBitmap by remember(cacheKey) {
        mutableStateOf(CollectionCoverMemoryCache.get(cacheKey))
    }
    var localUriLoadFailed by remember(item.sourceUri, isCloudOnly) { mutableStateOf(false) }
    var isAutoFetchingPreview by remember(item.id, item.sourceUri, isCloudOnly) { mutableStateOf(false) }

    val imageRequest = remember(item.sourceUri, thumbDecodePx, isPhoto, canPreviewLocalUri, localUriLoadFailed) {
        if (isPhoto && canPreviewLocalUri && !localUriLoadFailed) {
            ImageRequest.Builder(context)
                .data(Uri.parse(item.sourceUri))
                .bitmapConfig(Bitmap.Config.RGB_565)
                .allowRgb565(true)
                .crossfade(false)
                .precision(Precision.INEXACT)
                .size(thumbDecodePx)
                .build()
        } else {
            null
        }
    }

    LaunchedEffect(item.id, item.sourceUri, item.status, item.sha256, isCloudOnly, localUriLoadFailed, lowEndMode) {
        if (!isVisualMedia) return@LaunchedEffect

        // Jika gambar lokal bisa dimuat langsung oleh Coil (AsyncImage), tidak perlu IO sampul tambahan
        if (isPhoto && canPreviewLocalUri && !localUriLoadFailed) {
            return@LaunchedEffect
        }

        // Jika sudah ada di cache RAM, tidak perlu membuka disk/decoder sama sekali
        if (coverBitmap != null) {
            return@LaunchedEffect
        }

        // Tahan sebentar saat fling cepat agar sel yang segera terlepas tidak membuka disk/MediaMetadataRetriever
        delay(if (lowEndMode) 48L else 20L)

        // 1. Cek sampul permanen di disk (collection_covers) terlebih dahulu untuk Foto, Vidio, dan Musik
        val decodedFromDisk = withContext(Dispatchers.IO) {
            val cachedCover = orchestrator.getExistingPersistentCoverFile(item)
            if (cachedCover != null && cachedCover.exists() && cachedCover.length() > 0L) {
                runCatching {
                    decodeSampledBitmapFromPath(cachedCover.absolutePath, maxDim = thumbDecodePx)
                }.getOrNull()
            } else {
                null
            }
        }
        if (decodedFromDisk != null) {
            CollectionCoverMemoryCache.put(cacheKey, decodedFromDisk)
            coverBitmap = decodedFromDisk
            return@LaunchedEffect
        }

        // 2. Untuk video lokal yang masih tersedia, dekode frame thumbnail secara asinkron berbatas Semaphore
        if (isVideo && canPreviewLocalUri && !localUriLoadFailed) {
            val (rawVideoThumb, localMissing) = decodeLocalVideoThumbnail(context, item.sourceUri, maxDim = thumbDecodePx)
            if (rawVideoThumb != null) {
                val imgBmp = rawVideoThumb.asImageBitmap()
                CollectionCoverMemoryCache.put(cacheKey, imgBmp)
                coverBitmap = imgBmp
                if (item.collectionBadgeState == CollectionBackupBadgeState.SUDAH_BACKUP || item.sha256.isNotBlank()) {
                    withContext(Dispatchers.IO) {
                        runCatching { orchestrator.persistDecodedCoverBitmapIfMissing(item, rawVideoThumb) }
                    }
                }
                return@LaunchedEffect
            }
            if (localMissing) {
                localUriLoadFailed = true
            }
        }

        // 3. Ekstrak & simpan sampul dari file lokal (termasuk artwork album Musik & fallback Foto)
        //    atau dari cache pratinjau lengkap (collection_preview) untuk item video/musik/foto > 15 MB yang pernah diputar
        val hasCompletedPreviewCache = withContext(Dispatchers.IO) {
            orchestrator.getValidCompletedPreviewCacheFile(item) != null
        }
        if (canExtractLocalVisual || hasCompletedPreviewCache) {
            val extractedCoverBitmap = localCoverExtractSemaphore.withPermit {
                withContext(Dispatchers.IO) {
                    val savedCover = runCatching {
                        orchestrator.captureAndPersistCoverFromLocalOrCache(item)
                    }.getOrNull()
                    if (savedCover != null && savedCover.exists() && savedCover.length() > 0L) {
                        runCatching {
                            decodeSampledBitmapFromPath(savedCover.absolutePath, maxDim = thumbDecodePx)
                        }.getOrNull()
                    } else {
                        null
                    }
                }
            }
            if (extractedCoverBitmap != null) {
                CollectionCoverMemoryCache.put(cacheKey, extractedCoverBitmap)
                coverBitmap = extractedCoverBitmap
                return@LaunchedEffect
            }
        }

        // 4. Auto-fetch sampul Telegram untuk foto atau video kecil single-part (<= 15 MB) jika file lokal tidak tersedia
        val localPresent = canPreviewLocalUri && !localUriLoadFailed
        val shouldAutoFetchCover = !localPresent &&
            item.collectionBadgeState == CollectionBackupBadgeState.SUDAH_BACKUP &&
            (isPhoto || isVideo) &&
            item.sizeBytes in 1L..(15L * 1024L * 1024L)

        if (!shouldAutoFetchCover) {
            return@LaunchedEffect
        }

        isAutoFetchingPreview = true
        val fetchedCoverBitmap = remoteCoverFetchSemaphore.withPermit {
            withContext(Dispatchers.IO) {
                val ensuredCover = runCatching {
                    orchestrator.ensureCollectionCoverAndPreview(item)
                }.getOrNull()
                if (ensuredCover != null && ensuredCover.exists() && ensuredCover.length() > 0L) {
                    runCatching {
                        decodeSampledBitmapFromPath(ensuredCover.absolutePath, maxDim = thumbDecodePx)
                    }.getOrNull()
                } else {
                    null
                }
            }
        }
        isAutoFetchingPreview = false

        if (fetchedCoverBitmap != null) {
            CollectionCoverMemoryCache.put(cacheKey, fetchedCoverBitmap)
            coverBitmap = fetchedCoverBitmap
        }
    }

    val activeBitmap = coverBitmap
    when {
        activeBitmap != null -> {
            Image(
                bitmap = activeBitmap,
                contentDescription = item.displayName,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("cover_image_${item.id}"),
                contentScale = ContentScale.Crop
            )
        }

        imageRequest != null -> {
            AsyncImage(
                model = imageRequest,
                contentDescription = item.displayName,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("cover_image_${item.id}"),
                contentScale = ContentScale.Crop,
                onError = { localUriLoadFailed = true }
            )
        }

        isVisualMedia && isAutoFetchingPreview -> {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(6.dp)
                    .testTag("auto_fetching_cover_${item.id}"),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(if (isCompactCard) 18.dp else 24.dp),
                    strokeWidth = 2.dp,
                    color = glass.accentCyan
                )
                if (!isCompactCard) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Memuat sampul...",
                        style = MaterialTheme.typography.labelSmall,
                        color = glass.textPrimary,
                        maxLines = 1
                    )
                }
            }
        }

        else -> {
            if (descriptor.formatFamily == UniversalFormatFamily.VIDEO) {
                // Untuk video tanpa thumbnail tersimpan, tampilkan label format di pojok tanpa ikon Play ganda
                // karena GalleryGridTile dan CollectionItemCard sudah menampilkan tombol Play di tengah.
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.linearGradient(
                                colors = listOf(Color(0xFF0F172A), Color(0xFF1E293B), Color(0xFF0C4A6E))
                            )
                        )
                        .padding(if (isCompactCard) 4.dp else 8.dp)
                ) {
                    Text(
                        text = descriptor.badgeText,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = glass.accentCyan,
                        maxLines = 1,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .clip(BadgeCloudShape8)
                            .background(BadgeDarkBgColor)
                            .padding(horizontal = 5.dp, vertical = 2.dp)
                    )
                }
            } else {
                val icon = when (descriptor.formatFamily) {
                    UniversalFormatFamily.PHOTO -> Icons.Default.Image
                    UniversalFormatFamily.VIDEO -> Icons.Default.PlayCircleFilled
                    UniversalFormatFamily.AUDIO -> Icons.Default.AudioFile
                    UniversalFormatFamily.DOCUMENT -> Icons.Default.Description
                    UniversalFormatFamily.ARCHIVE -> Icons.Default.FolderZip
                    UniversalFormatFamily.CODE_CONFIG -> Icons.Default.Code
                    UniversalFormatFamily.APP_PACKAGE -> Icons.Default.Android
                    UniversalFormatFamily.DATABASE -> Icons.Default.Storage
                    UniversalFormatFamily.UNKNOWN_BINARY -> Icons.AutoMirrored.Filled.InsertDriveFile
                }
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(if (isCompactCard) 4.dp else 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = descriptor.formatFamily.displayLabel,
                        tint = glass.accentCyan,
                        modifier = Modifier.size(if (isCompactCard) 22.dp else 30.dp)
                    )
                    Spacer(modifier = Modifier.height(if (isCompactCard) 2.dp else 4.dp))
                    Text(
                        text = descriptor.badgeText,
                        style = if (isCompactCard) {
                            MaterialTheme.typography.labelMedium
                        } else {
                            MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                        },
                        color = glass.textPrimary,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GalleryGridTile(
    cell: PreparedCollectionCell,
    orchestrator: BackupAndRestoreOrchestrator,
    lowEndMode: Boolean,
    isMultiSelectMode: Boolean = false,
    isSelected: Boolean = false,
    onToggleSelection: (BackupItemEntity) -> Unit = {},
    onEnterMultiSelect: (BackupItemEntity) -> Unit = {},
    onClick: (BackupItemEntity) -> Unit,
    onRestoreClick: (BackupItemEntity) -> Unit,
    onBackupNowClick: (BackupItemEntity) -> Unit,
    onOpenExternalClick: (BackupItemEntity) -> Unit,
    onViewDetailClick: (BackupItemEntity) -> Unit,
    onDeleteClick: (BackupItemEntity) -> Unit
) {
    val glass = LocalLiquidGlassColors.current
    val item = cell.item
    val isCloudOnly = cell.isCloudOnly
    val badgeState = cell.badgeState
    var optionsMenuExpanded by remember(item.id) { mutableStateOf(false) }

    val borderColor = if (isMultiSelectMode && isSelected) {
        glass.accentCyan
    } else {
        when (badgeState) {
            CollectionBackupBadgeState.SUDAH_BACKUP -> if (isCloudOnly) {
                BadgeCloudOnlyColor.copy(alpha = 0.55f)
            } else {
                BadgeGreenColor.copy(alpha = 0.45f)
            }
            CollectionBackupBadgeState.PROSES_BACKUP -> BadgeOrangeColor.copy(alpha = 0.55f)
            CollectionBackupBadgeState.BELUM_BACKUP -> glass.glassBorderTop
        }
    }
    val borderWidth = if (isMultiSelectMode && isSelected) 2.2.dp else 1.dp

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(TileShape16)
            .background(glass.glassSurfaceElevated)
            .border(width = borderWidth, color = borderColor, shape = TileShape16)
            .combinedClickable(
                onClick = {
                    if (isMultiSelectMode) {
                        onToggleSelection(item)
                    } else {
                        onClick(item)
                    }
                },
                onLongClick = {
                    if (isMultiSelectMode) {
                        onToggleSelection(item)
                    } else {
                        optionsMenuExpanded = true
                    }
                }
            )
            .testTag("catalog_item_${item.id}")
    ) {
        CollectionVisualCoverOrIcon(
            item = item,
            descriptor = cell.descriptor,
            isPhoto = cell.isPhoto,
            isVideo = cell.isVideo,
            isMusic = cell.isMusic,
            isCloudOnly = isCloudOnly,
            isCompactCard = false,
            orchestrator = orchestrator,
            lowEndMode = lowEndMode
        )

        if (isMultiSelectMode && isSelected) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(glass.accentCyan.copy(alpha = 0.16f))
            )
        }

        // Indikator Play di tengah untuk Video atau Musik
        if (cell.isVideo || cell.isMusic) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(MoreButtonBgColor),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (cell.isMusic) Icons.Default.AudioFile else Icons.Default.PlayArrow,
                    contentDescription = if (cell.isMusic) "Putar Musik" else "Putar Vidio",
                    tint = Color.White,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        // Gradien bawah untuk nama file & ukuran + tombol titik 3
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .background(TileBottomScrimBrush)
                .padding(start = 7.dp, end = 2.dp, top = 12.dp, bottom = 4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.displayName,
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = cell.formattedSize,
                        style = MaterialTheme.typography.labelSmall,
                        color = glass.textSecondary,
                        maxLines = 1
                    )
                }

                if (!isMultiSelectMode) {
                    Box(modifier = Modifier.padding(start = 2.dp, end = 2.dp)) {
                        IconButton(
                            onClick = { optionsMenuExpanded = true },
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(MoreButtonBgColor)
                                .testTag("btn_more_${item.id}")
                        ) {
                            Icon(
                                imageVector = Icons.Default.MoreVert,
                                contentDescription = "Opsi File",
                                tint = Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                        }

                        if (optionsMenuExpanded) {
                            CollectionItemDropdownMenu(
                                expanded = true,
                                onDismiss = { optionsMenuExpanded = false },
                                item = item,
                                isPhoto = cell.isPhoto,
                                isVideo = cell.isVideo,
                                isMusic = cell.isMusic,
                                badgeState = badgeState,
                                onOpenPrimary = { onClick(item) },
                                onEnterMultiSelectClick = { onEnterMultiSelect(item) },
                                onRestoreClick = { onRestoreClick(item) },
                                onBackupNowClick = { onBackupNowClick(item) },
                                onOpenExternalClick = { onOpenExternalClick(item) },
                                onViewDetailClick = { onViewDetailClick(item) },
                                onDeleteClick = { onDeleteClick(item) }
                            )
                        }
                    }
                }
            }
        }

        // Lencana eksplisit di pojok kiri atas jika file sudah tidak ada di perangkat lokal ("Hanya Cloud")
        if (isCloudOnly && !isMultiSelectMode) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(5.dp)
                    .clip(BadgeCloudShape8)
                    .background(CloudBadgeBgColor)
                    .border(1.dp, BadgeCloudOnlyColor.copy(alpha = 0.65f), BadgeCloudShape8)
                    .padding(horizontal = 5.dp, vertical = 2.dp)
                    .testTag("badge_cover_preserved_${item.id}"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.CloudDone,
                    contentDescription = "Hanya di Cloud",
                    tint = BadgeCloudOnlyColor,
                    modifier = Modifier.size(11.dp)
                )
                Text(
                    text = "Cloud",
                    style = MaterialTheme.typography.labelSmall,
                    color = BadgeCloudOnlyColor
                )
            }
        }

        if (isMultiSelectMode) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(if (isSelected) glass.accentCyan else BadgeDarkBgColor)
                    .border(
                        width = 1.5.dp,
                        color = if (isSelected) glass.accentCyan else Color.White.copy(alpha = 0.75f),
                        shape = CircleShape
                    )
                    .testTag("select_indicator_${item.id}"),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isSelected) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                    contentDescription = if (isSelected) "Terpilih" else "Belum dipilih",
                    tint = if (isSelected) Color(0xFF061224) else Color.White.copy(alpha = 0.85f),
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        // Lencana Status Backup di Pojok Kanan Atas:
        // Centang Hijau (Lokal + Cloud), Awan Cyan (Hanya Cloud), Jam Oranye (Proses), Awan Biru (Belum Backup)
        BackupStatusCornerBadge(
            badgeState = badgeState,
            isCloudOnly = isCloudOnly,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(6.dp),
            testTag = "badge_status_${item.id}"
        )
    }
}

@Composable
private fun CollectionItemCard(
    cell: PreparedCollectionCell,
    formattedTime: String,
    orchestrator: BackupAndRestoreOrchestrator,
    lowEndMode: Boolean,
    isMultiSelectMode: Boolean = false,
    isSelected: Boolean = false,
    onToggleSelection: (BackupItemEntity) -> Unit = {},
    onEnterMultiSelect: (BackupItemEntity) -> Unit = {},
    onClick: (BackupItemEntity) -> Unit,
    onRestoreClick: (BackupItemEntity) -> Unit,
    onBackupNowClick: (BackupItemEntity) -> Unit,
    onOpenExternalClick: (BackupItemEntity) -> Unit,
    onViewDetailClick: (BackupItemEntity) -> Unit,
    onDeleteClick: (BackupItemEntity) -> Unit
) {
    val glass = LocalLiquidGlassColors.current
    val item = cell.item
    val isCloudOnly = cell.isCloudOnly
    val badgeState = cell.badgeState
    val descriptor = cell.descriptor
    var optionsMenuExpanded by remember(item.id) { mutableStateOf(false) }

    Box {
        LiquidGlassCard(
            accentGlow = if (isMultiSelectMode && isSelected) glass.accentCyan else null,
            onClick = {
                if (isMultiSelectMode) {
                    onToggleSelection(item)
                } else {
                    onClick(item)
                }
            },
            onLongClick = {
                if (isMultiSelectMode) {
                    onToggleSelection(item)
                } else {
                    optionsMenuExpanded = true
                }
            },
            modifier = Modifier.testTag("catalog_item_${item.id}")
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isMultiSelectMode) {
                    Box(
                        modifier = Modifier
                            .padding(end = 10.dp)
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(if (isSelected) glass.accentCyan else glass.glassSurface)
                            .border(
                                width = 1.5.dp,
                                color = if (isSelected) glass.accentCyan else glass.textSecondary,
                                shape = CircleShape
                            )
                            .testTag("select_checkbox_${item.id}"),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (isSelected) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                            contentDescription = if (isSelected) "Terpilih" else "Belum dipilih",
                            tint = if (isSelected) Color(0xFF061224) else glass.textSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                // Thumbnail + Pojok Status Badge
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(ThumbShape14)
                        .background(glass.glassSurfaceElevated),
                    contentAlignment = Alignment.Center
                ) {
                    CollectionVisualCoverOrIcon(
                        item = item,
                        descriptor = descriptor,
                        isPhoto = cell.isPhoto,
                        isVideo = cell.isVideo,
                        isMusic = cell.isMusic,
                        isCloudOnly = isCloudOnly,
                        isCompactCard = true,
                        orchestrator = orchestrator,
                        lowEndMode = lowEndMode
                    )
                    if (cell.isVideo || cell.isMusic) {
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .clip(CircleShape)
                                .background(MoreButtonBgColor),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (cell.isMusic) Icons.Default.AudioFile else Icons.Default.PlayArrow,
                                contentDescription = if (cell.isMusic) "Putar Musik" else "Putar Vidio",
                                tint = Color.White,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }

                    BackupStatusCornerBadge(
                        badgeState = badgeState,
                        isCloudOnly = isCloudOnly,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(2.dp)
                            .size(22.dp),
                        testTag = "badge_status_${item.id}"
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        color = glass.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "${cell.formattedSize} • ${descriptor.badgeText} • $formattedTime",
                        style = MaterialTheme.typography.bodyMedium,
                        color = glass.textSecondary
                    )
                    Spacer(modifier = Modifier.height(5.dp))
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Pill Status Utama: Lokal + Cloud / Hanya di Cloud / Proses / Belum Backup
                        when (badgeState) {
                            CollectionBackupBadgeState.SUDAH_BACKUP -> {
                                if (isCloudOnly) {
                                    LiquidStatusPill(
                                        text = "Hanya di Cloud",
                                        color = glass.badgeCloudOnly,
                                        icon = Icons.Default.CloudDone
                                    )
                                } else {
                                    LiquidStatusPill(
                                        text = "Lokal + Cloud",
                                        color = glass.statusSuccess,
                                        icon = Icons.Default.CheckCircle
                                    )
                                }
                            }
                            CollectionBackupBadgeState.PROSES_BACKUP -> {
                                LiquidStatusPill(
                                    text = "Proses Backup",
                                    color = glass.statusWarning,
                                    icon = Icons.Default.Schedule
                                )
                            }
                            CollectionBackupBadgeState.BELUM_BACKUP -> {
                                LiquidStatusPill(
                                    text = "Lokal (Belum Backup)",
                                    color = glass.badgeInfo,
                                    icon = Icons.Default.CloudUpload
                                )
                            }
                        }

                        LiquidStatusPill(
                            text = when {
                                cell.isPhoto -> "Lihat Foto"
                                cell.isVideo -> "Putar Vidio"
                                cell.isMusic -> "Putar Musik"
                                else -> "Buka File"
                            },
                            color = glass.accentCyan,
                            icon = when {
                                cell.isPhoto -> Icons.Default.Visibility
                                cell.isVideo -> Icons.Default.PlayArrow
                                cell.isMusic -> Icons.Default.AudioFile
                                else -> Icons.AutoMirrored.Filled.OpenInNew
                            }
                        )
                    }
                }

                Spacer(modifier = Modifier.width(4.dp))

                // Tombol titik 3 (MoreVert) untuk opsi pengunduhan, backup sekarang, buka aplikasi pihak ke-3, rincian, dan hapus file
                if (!isMultiSelectMode) {
                    Box {
                        IconButton(
                            onClick = { optionsMenuExpanded = true },
                            modifier = Modifier.testTag("btn_more_${item.id}")
                        ) {
                            Icon(
                                imageVector = Icons.Default.MoreVert,
                                contentDescription = "Opsi Koleksi & Pengunduhan",
                                tint = glass.textPrimary
                            )
                        }

                        if (optionsMenuExpanded) {
                            CollectionItemDropdownMenu(
                                expanded = true,
                                onDismiss = { optionsMenuExpanded = false },
                                item = item,
                                isPhoto = cell.isPhoto,
                                isVideo = cell.isVideo,
                                isMusic = cell.isMusic,
                                badgeState = badgeState,
                                onOpenPrimary = { onClick(item) },
                                onEnterMultiSelectClick = { onEnterMultiSelect(item) },
                                onRestoreClick = { onRestoreClick(item) },
                                onBackupNowClick = { onBackupNowClick(item) },
                                onOpenExternalClick = { onOpenExternalClick(item) },
                                onViewDetailClick = { onViewDetailClick(item) },
                                onDeleteClick = { onDeleteClick(item) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CollectionItemDropdownMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    item: BackupItemEntity,
    isPhoto: Boolean,
    isVideo: Boolean,
    isMusic: Boolean,
    badgeState: CollectionBackupBadgeState,
    onOpenPrimary: () -> Unit,
    onEnterMultiSelectClick: () -> Unit = {},
    onRestoreClick: () -> Unit,
    onBackupNowClick: () -> Unit,
    onOpenExternalClick: () -> Unit,
    onViewDetailClick: () -> Unit,
    onDeleteClick: () -> Unit
) {
    val glass = LocalLiquidGlassColors.current
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss
    ) {
        DropdownMenuItem(
            text = {
                Text(
                    when {
                        isPhoto -> "Lihat Foto di Aplikasi"
                        isVideo -> "Putar Vidio di Aplikasi"
                        isMusic -> "Putar Musik di Aplikasi"
                        else -> "Buka dengan Aplikasi Pihak ke-3"
                    }
                )
            },
            leadingIcon = {
                Icon(
                    imageVector = when {
                        isPhoto -> Icons.Default.Visibility
                        isVideo -> Icons.Default.PlayCircleFilled
                        isMusic -> Icons.Default.AudioFile
                        else -> Icons.AutoMirrored.Filled.OpenInNew
                    },
                    contentDescription = null,
                    tint = glass.accentCyan
                )
            },
            onClick = {
                onDismiss()
                onOpenPrimary()
            },
            modifier = Modifier.testTag("menu_open_${item.id}")
        )

        DropdownMenuItem(
            text = { Text("Pilih Banyak File") },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Default.Checklist,
                    contentDescription = "Pilih Banyak File",
                    tint = glass.accentCyan
                )
            },
            onClick = {
                onDismiss()
                onEnterMultiSelectClick()
            },
            modifier = Modifier.testTag("menu_multi_select_${item.id}")
        )

        if (badgeState == CollectionBackupBadgeState.BELUM_BACKUP) {
            DropdownMenuItem(
                text = { Text("Cadangkan Sekarang ke Telegram") },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Default.CloudUpload,
                        contentDescription = null,
                        tint = glass.badgeInfo
                    )
                },
                onClick = {
                    onDismiss()
                    onBackupNowClick()
                },
                modifier = Modifier.testTag("menu_backup_now_${item.id}")
            )
        }

        if (badgeState == CollectionBackupBadgeState.SUDAH_BACKUP) {
            DropdownMenuItem(
                text = { Text("Unduh / Simpan File Asli ke Perangkat") },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Default.CloudDownload,
                        contentDescription = null,
                        tint = BadgeGreenColor
                    )
                },
                onClick = {
                    onDismiss()
                    onRestoreClick()
                },
                modifier = Modifier.testTag("btn_restore_${item.id}")
            )
        }

        if (isPhoto || isVideo || isMusic) {
            DropdownMenuItem(
                text = { Text("Buka dengan Aplikasi Pihak ke-3") },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                        contentDescription = null,
                        tint = glass.accentViolet
                    )
                },
                onClick = {
                    onDismiss()
                    onOpenExternalClick()
                },
                modifier = Modifier.testTag("menu_external_${item.id}")
            )
        }

        HorizontalDivider()

        DropdownMenuItem(
            text = { Text("Rincian Status & SHA-256") },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Default.Info,
                    contentDescription = null,
                    tint = glass.textSecondary
                )
            },
            onClick = {
                onDismiss()
                onViewDetailClick()
            },
            modifier = Modifier.testTag("menu_detail_${item.id}")
        )

        DropdownMenuItem(
            text = {
                Text(
                    text = "Hapus File...",
                    color = glass.statusError,
                    fontWeight = FontWeight.SemiBold
                )
            },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = "Hapus File",
                    tint = glass.statusError
                )
            },
            onClick = {
                onDismiss()
                onDeleteClick()
            },
            modifier = Modifier.testTag("menu_delete_${item.id}")
        )
    }
}
