package com.walkman.tv.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Diamond
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.SurroundSound
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.height
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.walkman.tv.ui.components.FolderBrowser
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.walkman.tv.data.model.Quality
import com.walkman.tv.ui.appContainer
import com.walkman.tv.ui.components.TvFocusable
import com.walkman.tv.ui.components.TvPill
import com.walkman.tv.ui.theme.AppColors
import kotlinx.coroutines.launch

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val settings by appContainer.settingsStore.settings.collectAsState()

    // In-app File browser for the download folder (TVs often lack a SAF picker). Writing needs
    // WRITE_EXTERNAL_STORAGE on API ≤ 29, or All-files access on 30+.
    var showDownloadBrowser by remember { mutableStateOf(false) }
    var dlPermHint by remember { mutableStateOf(false) }
    val dlPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> if (granted) showDownloadBrowser = true else dlPermHint = true }

    fun openDownloadPicker() {
        if (hasStorageWriteAccess(context)) {
            showDownloadBrowser = true
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            dlPermHint = true
            runCatching {
                context.startActivity(
                    android.content.Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:${context.packageName}"),
                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.onFailure {
                runCatching {
                    context.startActivity(
                        android.content.Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            }
        } else {
            dlPermLauncher.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    Column(
        modifier = modifier.fillMaxSize().padding(top = 8.dp).verticalScroll(rememberScrollState()).padding(bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Section("播放音質") {
            // 8 tiers including extended (hires/atmos/master) — wrap so they fit on any TV width.
            // Each pill carries a small icon to make the tier intent scannable in one glance.
            androidx.compose.foundation.layout.FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Quality.orderedHighToLow.reversed().forEach { q ->
                    TvPill(
                        onClick = { scope.launch { appContainer.settingsStore.update { it.copy(preferredQuality = q) } } },
                        selected = settings.preferredQuality == q,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            androidx.tv.material3.Icon(
                                imageVector = qualityIcon(q),
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(q.displayName, fontSize = 13.sp)
                        }
                    }
                }
            }
        }

        Section("全域音源") {
            // This shared source set controls platform visibility across the app, not only discovery.
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                com.walkman.tv.data.model.SourceID.homePageOrder.forEach { src ->
                    val active = src in settings.homeSources
                    TvPill(
                        onClick = {
                            scope.launch {
                                appContainer.settingsStore.update { s ->
                                    val next = if (active) s.homeSources - src else s.homeSources + src
                                    // Keep at least one online source enabled so search and discovery remain usable.
                                    s.copy(homeSources = if (next.isEmpty()) s.homeSources else next)
                                }
                            }
                        },
                        selected = active,
                    ) {
                        Text(src.displayName, fontSize = 13.sp)
                    }
                }
            }
        }

        Section("歌詞翻譯") {
            ToggleRow("顯示歌詞翻譯（外語歌曲有翻譯時，會顯示在每句歌詞下方）", settings.showLyricTranslation) {
                scope.launch { appContainer.settingsStore.update { it.copy(showLyricTranslation = !it.showLyricTranslation) } }
            }
        }

        Section("歌詞大小") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                com.walkman.tv.data.store.LyricSize.entries.forEach { size ->
                    TvPill(
                        onClick = { scope.launch { appContainer.settingsStore.update { it.copy(lyricSize = size) } } },
                        selected = settings.lyricSize == size,
                    ) {
                        Text(size.label, fontSize = 13.sp)
                    }
                }
            }
        }

        Section("黑膠唱片顏色") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                com.walkman.tv.data.store.VinylColor.entries.forEach { color ->
                    TvPill(
                        onClick = { scope.launch { appContainer.settingsStore.update { it.copy(vinylColor = color) } } },
                        selected = settings.vinylColor == color,
                    ) {
                        Text(color.label, fontSize = 13.sp)
                    }
                }
            }
        }

        Section("播放畫面") {
            ToggleRow("自動隱藏播放控制項", settings.autoHidePlayerControls) {
                scope.launch { appContainer.settingsStore.update { it.copy(autoHidePlayerControls = !it.autoHidePlayerControls) } }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "開啟後，播放畫面閒置 5 秒會自動隱藏進度列與播放按鈕；按方向鍵或確認鍵即可重新顯示。",
                color = AppColors.TextMuted,
                fontSize = 11.sp,
            )
        }

        Section("下載資料夾") {
            val roots = remember { appContainer.downloadStore.availableRoots() }
            val treeUriStr = settings.customDownloadTreeUri
            val usingTree = treeUriStr != null
            // A folder picked via the in-app browser is a customDownloadDir that isn't one of the
            // app-scoped volume roots.
            val usingCustomFolder = settings.customDownloadDir != null &&
                roots.none { it.dir.absolutePath == settings.customDownloadDir }
            // Current volume = configured path, or the first volume (default) when unset. Only
            // highlighted when a SAF folder is NOT in use.
            val currentPath = settings.customDownloadDir
                ?: roots.firstOrNull()?.dir?.absolutePath
            androidx.compose.foundation.layout.FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                roots.forEachIndexed { index, opt ->
                    val path = opt.dir.absolutePath
                    TvPill(
                        onClick = {
                            scope.launch {
                                appContainer.settingsStore.update {
                                    // Picking a volume clears any SAF folder. Store null for the
                                    // default (first) volume so it keeps following the system default.
                                    it.copy(
                                        customDownloadDir = if (index == 0) null else path,
                                        customDownloadTreeUri = null,
                                    )
                                }
                            }
                        },
                        selected = !usingTree && path == currentPath,
                    ) {
                        Text(opt.label, fontSize = 13.sp)
                    }
                }
                // Pick any folder via the in-app browser (incl. USB/SD) — no SAF needed.
                TvPill(
                    onClick = { openDownloadPicker() },
                    selected = usingTree || usingCustomFolder,
                ) {
                    Text("選擇其他資料夾…", fontSize = 13.sp)
                }
            }
            if (dlPermHint) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "需要儲存空間寫入權限：請在系統設定中允許「隨便聽」存取檔案（或授予儲存空間權限），返回後再點選擇。",
                    color = AppColors.Warning,
                    fontSize = 11.sp,
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                when {
                    usingTree -> "已選擇資料夾：" + (
                        treeUriStr?.let { runCatching { appContainer.downloadStore.treeDisplayName(Uri.parse(it)) }.getOrNull() }
                            ?: "自訂資料夾"
                        )
                    usingCustomFolder -> "已選擇資料夾：" + (settings.customDownloadDir ?: "")
                    else -> currentPath ?: "（應用程式預設音樂資料夾）"
                },
                color = AppColors.TextMuted,
                fontSize = 11.sp,
            )
            Text(
                if (usingTree || usingCustomFolder) {
                    "下載內容會儲存至你選擇的資料夾（可透過檔案管理員或其他應用程式瀏覽）。變更資料夾只會影響後續下載。"
                } else {
                    "儲存磁碟區目錄位於應用程式專屬空間（解除安裝時會一併清除，且不易在檔案管理員中檢視）；若要儲存至可見位置，請點選「選擇其他資料夾」。變更僅影響後續下載，已下載的歌曲仍可正常播放。"
                },
                color = AppColors.TextMuted,
                fontSize = 11.sp,
            )
        }

        Section("同時下載數量") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                (1..6).forEach { n ->
                    TvPill(
                        onClick = { scope.launch { appContainer.settingsStore.update { it.copy(maxConcurrentDownloads = n) } } },
                        selected = settings.maxConcurrentDownloads == n,
                    ) {
                        Text("$n", fontSize = 13.sp)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "同時下載的歌曲數量上限（批次下載時會依序排隊；數量越多速度可能越快，但也會占用更多頻寬）。預設為 3。",
                color = AppColors.TextMuted,
                fontSize = 11.sp,
            )
        }

        Section("音源自動探索") {
            Text(
                "不再提供手動貼上 API、匯入指令碼或上傳音源檔案的操作；系統依已啟用的平台自動嘗試可用播放來源。",
                color = AppColors.TextMuted,
                fontSize = 12.sp,
            )
            Text(
                "酷我、網易雲、酷狗、QQ 音樂的免匯入解析與實際播放驗證仍在補齊中；未通過播放驗證的來源不會標示為可用。",
                color = AppColors.TextMuted,
                fontSize = 11.sp,
            )
        }
    }

    if (showDownloadBrowser) {
        FolderBrowser(
            onPick = { dir ->
                dlPermHint = false
                showDownloadBrowser = false
                scope.launch {
                    appContainer.settingsStore.update {
                        it.copy(customDownloadDir = dir.absolutePath, customDownloadTreeUri = null)
                    }
                }
            },
            onCancel = { showDownloadBrowser = false },
        )
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, color = AppColors.AccentGreen, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        content()
    }
}

@Composable
private fun ToggleRow(label: String, on: Boolean, onToggle: () -> Unit) {
    TvFocusable(onClick = onToggle, modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = AppColors.TextPrimary, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Text(if (on) "開啟" else "關閉", color = if (on) AppColors.AccentGreen else AppColors.TextMuted, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }
    }
}

/** Per-tier Material icon — small visual cue alongside the displayName in the picker.
 *  Matches iOS's per-tier symbol convention (spec §4) using Material's closest analogues. */
private fun qualityIcon(q: Quality): androidx.compose.ui.graphics.vector.ImageVector = when (q) {
    Quality.K128 -> Icons.Filled.MusicNote
    Quality.K320 -> Icons.Filled.GraphicEq
    Quality.FLAC -> Icons.Filled.HighQuality
    Quality.FLAC24, Quality.HIRES -> Icons.Filled.AutoAwesome
    Quality.ATMOS, Quality.ATMOS_PLUS -> Icons.Filled.SurroundSound
    Quality.MASTER -> Icons.Filled.Diamond
}



private fun hasStorageWriteAccess(ctx: android.content.Context): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        ContextCompat.checkSelfPermission(
            ctx,
            android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }
