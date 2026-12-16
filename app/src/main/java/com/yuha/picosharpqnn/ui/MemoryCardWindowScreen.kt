package com.yuha.picosharpqnn.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.yuha.picosharpqnn.platform.SpatialApplication
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun MemoryCardWindowScreen() {
    val context = LocalContext.current
    val app = context.applicationContext as SpatialApplication
    val sceneState = app.sceneState
    val memoryRepo = app.memoryRepo
    val voiceManager = app.voiceManager

    val renderParams by sceneState.params.collectAsState()
    val memories by memoryRepo.memories.collectAsState()
    val voiceState by voiceManager.state.collectAsState()

    val photoName = renderParams.memoryTargetPhotoName
    val memory = memories[photoName]
    val voiceFile = memoryRepo.voiceFileFor(photoName)
    val isPlayingThis = voiceState.isPlaying && voiceState.playingPhotoName == photoName
    val isRecordingThis = voiceState.isRecording && voiceState.recordingPhotoName == photoName

    DisposableEffect(Unit) {
        onDispose {
            sceneState.setEditingNote(false)
            sceneState.setShowNoteCard(false)
        }
    }

    val cardBrush = Brush.verticalGradient(
        listOf(Color(0xE0141A29), Color(0xEB0B0F18))
    )

    if (photoName.isBlank()) {
        PicoTheme {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(24.dp))
                    .background(cardBrush)
                    .border(1.dp, Color(0x40E2E8F0), RoundedCornerShape(24.dp)),
                contentAlignment = Alignment.Center
            ) {
                Text(text = "先打开一张照片，即可记录时间、留言与语音", fontSize = 13.sp, color = Color(0xFFCBD5E1))
            }
        }
        return
    }

    var editDate by remember(photoName, memory?.dateLabel) {
        mutableStateOf(memory?.dateLabel ?: "")
    }
    var editNote by remember(photoName, memory?.note) {
        mutableStateOf(memory?.note ?: "")
    }
    val hasUnsavedChanges = editDate.trim() != (memory?.dateLabel ?: "").trim() ||
        editNote.trim() != (memory?.note ?: "").trim()
    val bars = remember { listOf(0.38f, 0.78f, 0.52f, 0.94f, 0.66f, 0.88f, 0.44f, 0.96f, 0.60f, 0.82f, 0.48f, 0.72f, 0.42f, 0.85f) }

    fun beginRecording() {
        if (voiceState.isPlaying) {
            voiceManager.stopPlayback()
        }
        val outFile = memoryRepo.allocateVoiceFile(photoName)
        val ok = voiceManager.startRecording(photoName, outFile)
        if (!ok) {
            sceneState.showToast("请先授予头显麦克风权限后再录音")
        }
    }

    PicoTheme {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(24.dp))
                .background(cardBrush)
                .border(1.dp, Color(0x40E2E8F0), RoundedCornerShape(24.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header: title + direct Save / Close
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "空间记忆",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Text(
                        text = "左下角留言 · 右下角时间",
                        fontSize = 10.sp,
                        color = Color(0xFF94A3B8)
                    )
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (hasUnsavedChanges) Color(0xFF38BDF8) else Color(0xFFF8FAFC))
                            .clickable {
                                memoryRepo.updateMemory(photoName, editDate, editNote, null)
                                sceneState.setEditingNote(false)
                                sceneState.showToast("已更新到模型")
                            }
                            .padding(horizontal = 15.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (hasUnsavedChanges) "保存更新" else "保存",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF0B1120)
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(Color(0x26FFFFFF))
                            .border(0.8.dp, Color(0x36FFFFFF), CircleShape)
                            .clickable {
                                sceneState.setEditingNote(false)
                                sceneState.setShowNoteCard(false)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        CloseVectorIcon(color = Color(0xFFCBD5E1), modifier = Modifier.size(11.dp))
                    }
                }
            }

            // Section 1: Date / Location
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "照片时间 / 地点",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFFFDE68A)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(Color(0x33FBBF24))
                                .border(0.8.dp, Color(0x55FCD34D), RoundedCornerShape(999.dp))
                                .clickable {
                                    val today = SimpleDateFormat("yyyy.MM.dd", Locale.US).format(Date())
                                    editDate = if (editDate.isBlank()) today else "$today · ${editDate.trim()}"
                                }
                                .padding(horizontal = 9.dp, vertical = 3.dp)
                        ) {
                            Text("今天", fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFFFEF3C7))
                        }
                        if (editDate.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Color(0x22FFFFFF))
                                    .clickable { editDate = "" }
                                    .padding(horizontal = 9.dp, vertical = 3.dp)
                            ) {
                                Text("清空", fontSize = 10.sp, color = Color(0xFF94A3B8))
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0x4A060A12))
                        .border(1.dp, Color(0x38FCD34D), RoundedCornerShape(14.dp))
                        .padding(horizontal = 13.dp, vertical = 10.dp)
                ) {
                    if (editDate.isEmpty()) {
                        Text(text = "例：2026.11 · 东京", fontSize = 12.sp, color = Color(0xFF64748B))
                    }
                    BasicTextField(
                        value = editDate,
                        onValueChange = { editDate = it },
                        singleLine = true,
                        textStyle = TextStyle(color = Color(0xFFFDE68A), fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                        cursorBrush = SolidColor(Color(0xFFFBBF24)),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            // Section 2: Photo Note
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "照片留言",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFFCBD5E1)
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${editNote.length} / 60",
                            fontSize = 10.sp,
                            color = if (editNote.length > 60) Color(0xFFFBBF24) else Color(0xFF64748B)
                        )
                        if (editNote.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Color(0x22FFFFFF))
                                    .clickable { editNote = "" }
                                    .padding(horizontal = 9.dp, vertical = 3.dp)
                            ) {
                                Text("清空", fontSize = 10.sp, color = Color(0xFF94A3B8))
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0x4A060A12))
                        .border(1.dp, Color(0x36FFFFFF), RoundedCornerShape(14.dp))
                        .padding(horizontal = 13.dp, vertical = 10.dp)
                ) {
                    if (editNote.isEmpty()) {
                        Text(text = "写一段留给此刻的立体记忆...", fontSize = 13.sp, color = Color(0xFF64748B))
                    }
                    BasicTextField(
                        value = editNote,
                        onValueChange = { editNote = it },
                        textStyle = TextStyle(color = Color(0xFFF8FAFC), fontSize = 14.sp, lineHeight = 21.sp),
                        cursorBrush = SolidColor(Color(0xFF38BDF8)),
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            // Section 3: Voice Memo (fixed bottom glass sub-card)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0x16FFFFFF))
                    .border(0.8.dp, Color(0x2AFFFFFF), RoundedCornerShape(16.dp))
                    .padding(10.dp)
            ) {
                if (isRecordingThis) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color(0x66EF4444))
                            .border(1.dp, Color(0x99FCA5A5), RoundedCornerShape(999.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(Color(0xFFFCA5A5))
                        )
                        Text(
                            text = "正在录音 ${formatMemoryDuration(voiceState.recordingElapsedMs)}",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                            modifier = Modifier.weight(1f)
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(Color(0xFFF8FAFC))
                                .clickable {
                                    val recorded = voiceManager.stopRecording()
                                    if (recorded != null) {
                                        memoryRepo.setVoiceFile(recorded.first, recorded.second, recorded.third)
                                    }
                                }
                                .padding(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text("完成录制", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF991B1B))
                        }
                    }
                } else if (voiceFile != null && memory != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color(0x1EFFFFFF))
                            .border(0.8.dp, Color(0x30FFFFFF), RoundedCornerShape(999.dp))
                            .padding(horizontal = 9.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(if (isPlayingThis) Color(0xAA0284C7) else Color(0x38FFFFFF))
                                .clickable {
                                    if (isPlayingThis) {
                                        voiceManager.stopPlayback()
                                    } else {
                                        voiceManager.play(photoName, voiceFile)
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            PlayPauseVectorIcon(
                                isPlaying = isPlayingThis,
                                color = Color.White,
                                modifier = Modifier.size(11.dp)
                            )
                        }

                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .clickable {
                                    if (isPlayingThis) voiceManager.stopPlayback() else voiceManager.play(photoName, voiceFile)
                                },
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            bars.forEachIndexed { idx, amp ->
                                val frac = idx.toFloat() / bars.size.toFloat()
                                val active = isPlayingThis && frac <= voiceState.playProgress
                                Box(
                                    modifier = Modifier
                                        .width(3.dp)
                                        .height((6 + amp * 13).dp)
                                        .clip(CircleShape)
                                        .background(if (active) Color(0xFF38BDF8) else Color(0x66FFFFFF))
                                )
                            }
                        }

                        Text(
                            text = formatMemoryDuration(memory.voiceDurationMs),
                            fontSize = 11.sp,
                            color = Color(0xFFE2E8F0)
                        )

                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(Color(0x2EFFFFFF))
                                .clickable { beginRecording() }
                                .padding(horizontal = 9.dp, vertical = 4.dp)
                        ) {
                            Text("重录", fontSize = 10.sp, color = Color(0xFFBAE6FD), fontWeight = FontWeight.SemiBold)
                        }

                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .background(Color(0x44EF4444))
                                .clickable {
                                    voiceManager.stopPlayback()
                                    memoryRepo.deleteVoice(photoName)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            CloseVectorIcon(color = Color(0xFFFCA5A5), modifier = Modifier.size(10.dp))
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color(0x2838BDF8))
                            .border(1.dp, Color(0x4D7DD3FC), RoundedCornerShape(999.dp))
                            .clickable { beginRecording() }
                            .padding(horizontal = 14.dp, vertical = 9.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        MicVectorIcon(color = Color(0xFFBAE6FD), modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "录制语音备忘 · 打开后第2秒自动播",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFFE0F2FE)
                        )
                    }
                }
            }
        }
    }
}

private fun formatMemoryDuration(ms: Long): String {
    val sec = (ms / 1000L).coerceAtLeast(0L)
    return String.format(Locale.US, "%d:%02d", sec / 60L, sec % 60L)
}
