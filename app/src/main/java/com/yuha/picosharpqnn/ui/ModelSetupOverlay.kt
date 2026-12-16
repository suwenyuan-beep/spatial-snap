package com.yuha.picosharpqnn.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Text
import com.yuha.picosharpqnn.qnn.ModelCompileState
import com.yuha.picosharpqnn.qnn.ModelDownloadChannel
import com.yuha.picosharpqnn.qnn.ModelDownloadState
import java.util.Locale

@Composable
fun ModelSetupDialogOverlay(
    readyDlcCount: Int,
    cachedBinCount: Int,
    missingFiles: List<String>,
    downloadState: ModelDownloadState,
    compileState: ModelCompileState = ModelCompileState(),
    mandatoryMode: Boolean = false,
    onSelectChannel: (ModelDownloadChannel) -> Unit,
    onRescan: () -> Unit,
    onRequestOneClickDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onStartCompile: () -> Unit = {},
    onDismiss: () -> Unit,
    onShowToast: (String) -> Unit
) {
    val context = LocalContext.current
    val currentView = LocalView.current
    val keepAwake = downloadState.isDownloading || compileState.isCompiling
    DisposableEffect(currentView, keepAwake) {
        val prev = currentView.keepScreenOn
        if (keepAwake) {
            currentView.keepScreenOn = true
        }
        onDispose {
            currentView.keepScreenOn = prev
        }
    }
    val channel = downloadState.channel
    val isPrecompiledChannel = channel.isPrecompiledBin
    val isFullyReady = cachedBinCount >= 5 && !compileState.isCompiling
    val isReady = readyDlcCount >= 5 || isFullyReady
    val manualChannel = if (isPrecompiledChannel) ModelDownloadChannel.DOMESTIC_MIRROR else channel
    var showManualImport by remember { mutableStateOf(false) }

    val stepBadgeText = when {
        isFullyReady -> "已就绪"
        compileState.isCompiling -> "步骤 2/2 · 编译中 (${compileState.completedCount}/5)"
        isReady -> "步骤 2/2 · 待首次编译 ($cachedBinCount/5)"
        downloadState.isDownloading && isPrecompiledChannel -> "免编译下载中 (${downloadState.currentFileIndex}/5)"
        downloadState.isDownloading -> "步骤 1/2 · 下载中 ($readyDlcCount/5)"
        isPrecompiledChannel -> "魔搭免编译 · 下完即用"
        else -> "步骤 1/2 · 待下载 ($readyDlcCount/5)"
    }

    val compileProgress by animateFloatAsState(
        targetValue = if (isFullyReady) 1f else compileState.progress.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 300, easing = LinearEasing),
        label = "model_compile_progress"
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(26.dp))
            .background(if (mandatoryMode) Color(0x00000000) else Color(0x5A07080C))
            .then(
                if (!mandatoryMode) {
                    Modifier.clickable {
                        if (!downloadState.isDownloading && !compileState.isCompiling) {
                            onDismiss()
                        }
                    }
                } else {
                    Modifier
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .width(560.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0xC81D2430), Color(0xBA141922))
                    )
                )
                .border(1.dp, SpatialGlassBorderColor, RoundedCornerShape(24.dp))
                .padding(horizontal = 24.dp, vertical = 22.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "初始化 3D 高斯引擎",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (isFullyReady) Color(0x3610B981) else Color(0x3638BDF8))
                            .border(
                                0.8.dp,
                                if (isFullyReady) Color(0x8834D399) else Color(0x887DD3FC),
                                RoundedCornerShape(999.dp)
                            )
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = stepBadgeText,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isFullyReady) Color(0xFF6EE7B7) else Color(0xFFBAE6FD)
                        )
                    }
                }

                if (!mandatoryMode || isFullyReady) {
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minWidth = 84.dp, minHeight = 40.dp)
                            .clickable {
                                if (!downloadState.isDownloading && !compileState.isCompiling) {
                                    onDismiss()
                                }
                            },
                        contentAlignment = Alignment.CenterEnd
                    ) {
                        Box(
                            modifier = Modifier
                                .height(34.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(Color(0x38FFFFFF))
                                .border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(999.dp))
                                .padding(horizontal = 16.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (isFullyReady) "进入相册" else "关闭",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White
                            )
                        }
                    }
                }
            }

            Text(
                text = if (isPrecompiledChannel) {
                    "推荐直接使用「魔搭主力」一键下载预编译引擎（约 705 MB），下载完成即可免编译直接进入相册；仅魔搭通道支持免编译。"
                } else {
                    "当前所选渠道下载原始模型（约 629 MB），下载完成后还需约 11~12 分钟首次本机编译；如需免编译请切回「魔搭主力」。"
                },
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
                color = Color(0xFFD5D0C8)
            )

            // STEP 1: One-click download 5 models (primary focus!)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (isReady) Color(0x2210B981) else Color(0x2A0284C7))
                    .border(
                        1.dp,
                        if (isReady) Color(0x6634D399) else Color(0x8838BDF8),
                        RoundedCornerShape(16.dp)
                    )
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isPrecompiledChannel) {
                            "第 1 步 · 魔搭免编译引擎直下（5 个文件，约 705 MB）"
                        } else {
                            "第 1 步 · 下载 3D 重建模型（5 个文件，约 629 MB）"
                        },
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Text(
                        text = when {
                            isFullyReady -> "已完成 5/5"
                            isPrecompiledChannel -> "$cachedBinCount/5"
                            isReady -> "已完成 5/5"
                            else -> "$readyDlcCount/5"
                        },
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (isReady) Color(0xFF6EE7B7) else Color(0xFF7DD3FC)
                    )
                }

                // Compact 3-channel selector
                if (!isReady) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ModelDownloadChannel.entries.forEach { option ->
                            val selected = option == channel
                            val accentBg = if (option.isPrecompiledBin) Color(0x4510B981) else Color(0x4038BDF8)
                            val accentBorder = if (option.isPrecompiledBin) Color(0xFF6EE7B7) else Color(0xFF7DD3FC)
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (selected) accentBg else Color(0x1CFFFFFF))
                                    .border(
                                        width = if (selected) 1.dp else 0.8.dp,
                                        color = if (selected) accentBorder else Color(0x30FFFFFF),
                                        shape = RoundedCornerShape(10.dp)
                                    )
                                    .clickable(enabled = !downloadState.isDownloading) {
                                        onSelectChannel(option)
                                    }
                                    .padding(horizontal = 6.dp, vertical = 7.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = option.label,
                                    fontSize = 10.5.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (selected) Color.White else Color(0xFFD6CFC7),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                if (downloadState.isDownloading) {
                    val smoothProgress by animateFloatAsState(
                        targetValue = downloadState.progress.coerceIn(0f, 1f),
                        animationSpec = tween(durationMillis = 260, easing = LinearEasing),
                        label = "model_download_progress"
                    )
                    val pct = (downloadState.progress * 100f).toInt().coerceIn(0, 100)
                    val dlMb = downloadState.downloadedBytes / (1024f * 1024f)
                    val totalMb = downloadState.totalBytes.coerceAtLeast(1L) / (1024f * 1024f)
                    val speedMb = downloadState.speedBytesPerSec / (1024f * 1024f)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = downloadState.statusText,
                            fontSize = 10.5.sp,
                            color = Color(0xFFE0F2FE),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = String.format(
                                Locale.US,
                                "%.1f / %.1f MB · %.2f MB/s · %d%%",
                                dlMb,
                                totalMb,
                                speedMb,
                                pct
                            ),
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFFBAE6FD),
                            maxLines = 1
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(9.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color(0x36FFFFFF))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(smoothProgress.coerceIn(0.01f, 1f))
                                .clip(RoundedCornerShape(999.dp))
                                .background(Color(0xFF38BDF8))
                        )
                    }
                    Text(
                        text = if (isPrecompiledChannel) {
                            "正在从魔搭高速下载免编译引擎（约 705 MB），下载完成即可直接使用、无需编译；支持摘下头盔静置等待及断点续传。"
                        } else {
                            "模型约 629 MB，下载可能需要几分钟；支持摘下头盔静置等待及断点续传（下载完需本机编译约 11~12 分钟）。"
                        },
                        fontSize = 10.sp,
                        lineHeight = 14.sp,
                        color = Color(0xFFBAE6FD)
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(Color(0xCCDC2626))
                                .clickable { onCancelDownload() }
                                .padding(horizontal = 14.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = "取消下载",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        }
                    }
                } else if (isReady) {
                    Text(
                        text = "全部 5 个模型文件已就绪，自动进入第 2 步硬件编译。",
                        fontSize = 11.sp,
                        color = Color(0xFF86EFAC)
                    )
                } else {
                    downloadState.errorMessage?.let { err ->
                        Text(
                            text = err,
                            fontSize = 10.5.sp,
                            lineHeight = 14.sp,
                            color = Color(0xFFFCA5A5)
                        )
                    }
                    Text(
                        text = if (isPrecompiledChannel) {
                            "仅「魔搭主力」支持免编译极速直下（约 705 MB），下完直接进相册；支持断点续传与摘下头盔静置等待。"
                        } else {
                            "当前渠道下载原始 .dlc（约 629 MB），下载完还需约 11~12 分钟首次本机编译；仅「魔搭主力」支持免编译直下。"
                        },
                        fontSize = 10.sp,
                        lineHeight = 14.sp,
                        color = if (isPrecompiledChannel) Color(0xFF86EFAC) else Color(0xFFFDE68A)
                    )
                    // Primary full-width glowing CTA button
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(
                                Brush.horizontalGradient(
                                    if (isPrecompiledChannel) {
                                        listOf(Color(0xFF059669), Color(0xFF10B981))
                                    } else {
                                        listOf(Color(0xFF0EA5E9), Color(0xFF38BDF8))
                                    }
                                )
                            )
                            .border(
                                1.dp,
                                if (isPrecompiledChannel) Color(0xCC6EE7B7) else Color(0xCCBAE6FD),
                                RoundedCornerShape(999.dp)
                            )
                            .clickable { onRequestOneClickDownload() },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (isPrecompiledChannel) {
                                "一键下载免编译引擎（魔搭 · 约 705 MB）"
                            } else {
                                "一键下载 3D 高斯模型（约 629 MB · 需编译）"
                            },
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                    }
                }
            }

            // STEP 2: Always visible first-time HTP hardware compilation
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(
                        when {
                            isFullyReady -> Color(0x2210B981)
                            isReady -> Color(0x2AF59E0B)
                            else -> Color(0x18FFFFFF)
                        }
                    )
                    .border(
                        1.dp,
                        when {
                            isFullyReady -> Color(0x6634D399)
                            isReady -> Color(0x88FBBF24)
                            else -> Color(0x30FFFFFF)
                        },
                        RoundedCornerShape(16.dp)
                    )
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isPrecompiledChannel && !isReady && !compileState.isCompiling) {
                            "第 2 步 · 首次芯片引擎编译（魔搭渠道免编译）"
                        } else {
                            "第 2 步 · 首次芯片引擎编译（约 11~12 分钟）"
                        },
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (isReady || isFullyReady) Color.White else Color(0xFFD6CFC7)
                    )
                    Text(
                        text = when {
                            isFullyReady -> "已完成 5/5"
                            isPrecompiledChannel && !isReady && !compileState.isCompiling -> "自动跳过"
                            else -> "$cachedBinCount/5"
                        },
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = when {
                            isFullyReady || (isPrecompiledChannel && !isReady && !compileState.isCompiling) -> Color(0xFF6EE7B7)
                            isReady -> Color(0xFFFCD34D)
                            else -> Color(0xFF9CA3AF)
                        }
                    )
                }

                if (isFullyReady) {
                    Text(
                        text = "全部 5 个 3D 引擎模块已就绪，后续每张照片只需数秒即可生成 3D 高斯。",
                        fontSize = 11.sp,
                        color = Color(0xFF86EFAC)
                    )
                } else if (!isReady) {
                    Text(
                        text = if (isPrecompiledChannel) {
                            "已选择「魔搭主力」免编译引擎：第 1 步下载完成后将直接跳过本步骤并进入主界面（仅魔搭直下免编译；其他渠道或手动导入仍需编译约 11~12 分钟）。"
                        } else {
                            "完成第 1 步下载后将自动开始本机芯片编译（仅首次需要，约 11~12 分钟）；支持摘下头盔静置等待，或将窗口留在空间里去做别的事（不要关闭应用），完成后自动进入主界面。"
                        },
                        fontSize = 10.5.sp,
                        lineHeight = 15.sp,
                        color = if (isPrecompiledChannel) Color(0xFF86EFAC) else Color(0xFFB8B2AA)
                    )
                } else if (compileState.isCompiling) {
                    Text(
                        text = compileState.statusText.ifBlank {
                            "正在为当前头显芯片编译 3D 引擎（约 11~12 分钟），支持摘下头盔静置等待（不要关闭应用）..."
                        },
                        fontSize = 10.5.sp,
                        color = Color(0xFFFEF3C7),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "支持摘下头盔静置等待，或将窗口留在空间里去做别的事（不要关闭应用），编译完成后自动进入主界面。",
                        fontSize = 10.sp,
                        color = Color(0xFFFDE68A)
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(9.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color(0x36FFFFFF))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(compileProgress.coerceIn(0.04f, 1f))
                                .clip(RoundedCornerShape(999.dp))
                                .background(Color(0xFFFBBF24))
                        )
                    }
                } else {
                    compileState.errorMessage?.let { err ->
                        Text(
                            text = err,
                            fontSize = 10.5.sp,
                            color = Color(0xFFFCA5A5)
                        )
                    }
                    Text(
                        text = "已编译 $cachedBinCount/5 个模块 · 首次编译约 11~12 分钟（仅首次需要），支持摘下头盔静置等待，或将窗口留在空间里去做别的事（不要关闭应用），完成后自动进入主界面。",
                        fontSize = 10.5.sp,
                        lineHeight = 15.sp,
                        color = Color(0xFFFDE68A)
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(42.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color(0xFFF59E0B))
                            .border(1.dp, Color(0xFFFDE68A), RoundedCornerShape(999.dp))
                            .clickable { onStartCompile() },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "立即开始首次编译（$cachedBinCount/5）",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF141210)
                        )
                    }
                }
            }

            // Collapsible advanced manual import (permission-free app-private folder)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0x16FFFFFF))
                    .border(0.8.dp, Color(0x26FFFFFF), RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showManualImport = !showManualImport },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "高级选项：手动下载与本地文件导入",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFFD6CFC7)
                    )
                    Text(
                        text = if (showManualImport) "收起 ▴" else "展开 ▾",
                        fontSize = 11.sp,
                        color = Color(0xFF93C5FD)
                    )
                }

                if (showManualImport) {
                    Text(
                        text = if (missingFiles.isEmpty()) {
                            "全部 5 个模型文件（pe/ie/rest_a/rest_b/rest_c.dlc）已检测到。"
                        } else {
                            "缺少 ${missingFiles.size} 个：${missingFiles.joinToString("、")}"
                        },
                        fontSize = 10.sp,
                        color = if (missingFiles.isEmpty()) Color(0xFF86EFAC) else Color(0xFFFCD34D)
                    )
                    Text(
                        text = "手动导入为原始 .dlc 模型，导入后需本机首次编译约 11~12 分钟（免编译仅限上方头盔内魔搭一键直下）。请在 Download 目录下新建子文件夹（如 Download/SpatialModels），放入 5 个 .dlc 后点击「选择文件夹导入」。",
                        fontSize = 10.sp,
                        lineHeight = 14.sp,
                        color = Color(0xFFCBC3BA)
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xAA0C0D12))
                            .border(0.8.dp, Color(0x33FFFFFF), RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = manualChannel.webPageUrl,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Color(0xFF93C5FD),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        SmallPillButton(
                            text = "复制链接",
                            modifier = Modifier.weight(1f),
                            accent = false,
                            onClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                clipboard?.setPrimaryClip(ClipData.newPlainText("sharp_model_url", manualChannel.webPageUrl))
                                onShowToast("已复制 ${manualChannel.shortLabel} 下载链接")
                            }
                        )
                        SmallPillButton(
                            text = "浏览器打开",
                            modifier = Modifier.weight(1f),
                            accent = false,
                            onClick = {
                                val opened = runCatching {
                                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(manualChannel.webPageUrl)).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(intent)
                                }.isSuccess
                                if (!opened) {
                                    onShowToast("未检测到可用浏览器，请点击「复制链接」在电脑打开")
                                }
                            }
                        )
                        SmallPillButton(
                            text = "选择文件夹导入",
                            modifier = Modifier.weight(1.25f),
                            accent = true,
                            onClick = { onRescan() }
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun ModelDownloadComplianceDialog(
    channel: ModelDownloadChannel,
    onCancel: () -> Unit,
    onConfirm: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(26.dp))
            .background(Color(0xC206070B))
            .clickable { onCancel() },
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .width(420.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(Color(0xF71A1918))
                .border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(22.dp))
                .clickable { /* consume click */ }
                .padding(horizontal = 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "外部模型下载与许可确认",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White
            )
            Text(
                text = if (channel.isPrecompiledBin) {
                    "1. 本应用安装包本身不含任何模型权重，将通过国内魔搭通道直接拉取本机预编译引擎。\n" +
                        "2. 所获取的模型文件基于上游 Apple ML-SHARP 研究权重转换，受 Apple Machine Learning Research Model License 约束，仅限个人学习、实验与非商业研究用途。\n" +
                        "3. 预编译引擎总计约 705 MB，下载完成后无需本机编译即可直接进入主界面使用。"
                } else {
                    "1. 本应用安装包本身不含任何模型权重，下载请求将直接连向第三方公开社区：${channel.shortLabel}。\n" +
                        "2. 所获取的模型文件基于上游 Apple ML-SHARP 研究权重转换，受 Apple Machine Learning Research Model License 约束，仅限个人学习、实验与非商业研究用途。\n" +
                        "3. 原始模型总计约 629 MB，将保存至本机应用目录，下载完成后将自动进行约 11~12 分钟的首次芯片编译。"
                },
                fontSize = 11.sp,
                lineHeight = 17.sp,
                color = Color(0xFFDED8D0)
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color(0x26FFFFFF))
                        .border(0.8.dp, Color(0x38FFFFFF), RoundedCornerShape(999.dp))
                        .clickable { onCancel() }
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Text(text = "取消", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                }
                Spacer(modifier = Modifier.width(10.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color(0xFF0284C7))
                        .border(0.8.dp, Color(0xFF7DD3FC), RoundedCornerShape(999.dp))
                        .clickable { onConfirm() }
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Text(text = "我已知晓，开始下载", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White)
                }
            }
        }
    }
}

@Composable
private fun SmallPillButton(
    text: String,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (accent) Color(0xF0FFFFFF) else Color(0x28FFFFFF))
            .border(0.8.dp, if (accent) Color.White else Color(0x40FFFFFF), RoundedCornerShape(999.dp))
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (accent) Color(0xFF141210) else Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
