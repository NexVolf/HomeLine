package com.localcall.app.ui.settings

import android.content.Intent
import android.media.MediaPlayer
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.localcall.app.model.SavedRecordingItem
import com.localcall.app.net.CallAudioRecorder
import com.localcall.app.ui.components.IosDivider
import com.localcall.app.ui.components.formatCallTimestamp
import com.localcall.app.ui.components.formatDuration
import com.localcall.app.ui.theme.LocalCallColors
import kotlinx.coroutines.delay
import java.io.File
import java.util.Locale

@Composable
fun RecordingsScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    var items by remember { mutableStateOf(CallAudioRecorder.listRecordings(context)) }
    var playingFileName by remember { mutableStateOf<String?>(null) }
    var isPaused by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var renameTarget by remember { mutableStateOf<SavedRecordingItem?>(null) }
    var deleteTarget by remember { mutableStateOf<SavedRecordingItem?>(null) }

    val mediaPlayerHolder = remember { arrayOfNulls<MediaPlayer>(1) }

    fun stopPlayback() {
        runCatching { mediaPlayerHolder[0]?.stop() }
        runCatching { mediaPlayerHolder[0]?.release() }
        mediaPlayerHolder[0] = null
        playingFileName = null
        isPaused = false
        progress = 0f
    }

    fun togglePlay(item: SavedRecordingItem) {
        if (playingFileName == item.fileName) {
            val mp = mediaPlayerHolder[0]
            if (mp != null) {
                if (mp.isPlaying) {
                    runCatching { mp.pause() }
                    isPaused = true
                } else {
                    runCatching { mp.start() }
                    isPaused = false
                }
            }
            return
        }

        stopPlayback()
        val mp = MediaPlayer()
        runCatching {
            mp.setDataSource(item.filePath)
            mp.setOnCompletionListener {
                playingFileName = null
                isPaused = false
                progress = 0f
                runCatching { mp.release() }
                if (mediaPlayerHolder[0] === mp) mediaPlayerHolder[0] = null
            }
            mp.prepare()
            mp.start()
            mediaPlayerHolder[0] = mp
            playingFileName = item.fileName
            isPaused = false
        }.onFailure {
            runCatching { mp.release() }
            stopPlayback()
        }
    }

    LaunchedEffect(playingFileName, isPaused) {
        while (playingFileName != null && !isPaused) {
            val mp = mediaPlayerHolder[0]
            if (mp != null && mp.duration > 0) {
                progress = (mp.currentPosition.toFloat() / mp.duration.toFloat()).coerceIn(0f, 1f)
            }
            delay(200L)
        }
    }

    DisposableEffect(Unit) {
        onDispose { stopPlayback() }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(LocalCallColors.Background)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = "Back",
                    tint = LocalCallColors.TextPrimary
                )
            }
            Text(
                text = "Recordings",
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                color = LocalCallColors.TextPrimary,
                modifier = Modifier.weight(1f)
            )
        }

        if (items.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "No call recordings yet.\nTap Record during an active call to save audio.",
                    fontSize = 15.sp,
                    color = LocalCallColors.TextSecondary
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                itemsIndexed(items, key = { _, it -> it.fileName }) { _, item ->
                    val isCurrent = playingFileName == item.fileName
                    val isPlayingNow = isCurrent && !isPaused
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = LocalCallColors.SecondarySurface,
                        border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
                        shadowElevation = 0.dp,
                        tonalElevation = 0.dp
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = { togglePlay(item) },
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(if (isPlayingNow) LocalCallColors.Red else LocalCallColors.Green)
                                ) {
                                    Icon(
                                        imageVector = if (isPlayingNow) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                                        contentDescription = if (isPlayingNow) "Pause" else "Play",
                                        tint = Color.White
                                    )
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.displayName,
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = LocalCallColors.TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${formatCallTimestamp(item.createdAtMs)} • ${formatDuration(item.durationSeconds)} • ${formatKb(item.sizeBytes)}",
                                        fontSize = 12.sp,
                                        color = LocalCallColors.TextSecondary
                                    )
                                }
                                IconButton(onClick = {
                                    val file = File(item.filePath)
                                    val uri = runCatching {
                                        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                                    }.getOrNull()
                                    if (uri != null) {
                                        val share = Intent(Intent.ACTION_SEND).apply {
                                            type = "audio/*"
                                            putExtra(Intent.EXTRA_STREAM, uri)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        runCatching { context.startActivity(Intent.createChooser(share, "Share Recording")) }
                                    }
                                }) {
                                    Icon(Icons.Outlined.Share, contentDescription = "Share", tint = LocalCallColors.TextPrimary)
                                }
                                IconButton(onClick = { renameTarget = item }) {
                                    Icon(Icons.Outlined.Edit, contentDescription = "Rename", tint = LocalCallColors.TextSecondary)
                                }
                                IconButton(onClick = { deleteTarget = item }) {
                                    Icon(Icons.Outlined.Delete, contentDescription = "Delete", tint = LocalCallColors.Red)
                                }
                            }
                            if (isCurrent) {
                                Spacer(Modifier.height(8.dp))
                                LinearProgressIndicator(
                                    progress = { progress },
                                    color = LocalCallColors.Green,
                                    trackColor = LocalCallColors.Hairline,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(4.dp)
                                        .clip(CircleShape)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    renameTarget?.let { target ->
        var draft by remember(target.fileName) { mutableStateOf(target.displayName) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            containerColor = LocalCallColors.Background,
            tonalElevation = 0.dp,
            title = { Text("Rename Recording", fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it.take(48) },
                    singleLine = true,
                    label = { Text("File Name") }
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (playingFileName == target.fileName) stopPlayback()
                        if (CallAudioRecorder.renameRecording(context, target.fileName, draft)) {
                            items = CallAudioRecorder.listRecordings(context)
                        }
                        renameTarget = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = LocalCallColors.Charcoal),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp)
                ) {
                    Text("Save", color = Color.White)
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) {
                    Text("Cancel", color = LocalCallColors.TextSecondary)
                }
            }
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            containerColor = LocalCallColors.Background,
            tonalElevation = 0.dp,
            title = { Text("Delete Recording?", fontWeight = FontWeight.Bold) },
            text = { Text("This will permanently remove ${target.displayName}.", color = LocalCallColors.TextSecondary) },
            confirmButton = {
                Button(
                    onClick = {
                        if (playingFileName == target.fileName) stopPlayback()
                        CallAudioRecorder.deleteRecording(context, target.fileName)
                        items = CallAudioRecorder.listRecordings(context)
                        deleteTarget = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = LocalCallColors.Red),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp)
                ) {
                    Text("Delete", color = Color.White)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text("Cancel", color = LocalCallColors.TextSecondary)
                }
            }
        )
    }
}

private fun formatKb(bytes: Long): String {
    val kb = bytes / 1024.0
    return if (kb >= 1024.0) {
        String.format(Locale.US, "%.1f MB", kb / 1024.0)
    } else {
        String.format(Locale.US, "%.0f KB", kb.coerceAtLeast(1.0))
    }
}
