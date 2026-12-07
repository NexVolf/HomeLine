package com.localcall.app.ui.call

import android.app.Activity
import android.view.WindowManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.BluetoothAudio
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.CallEnd
import androidx.compose.material.icons.outlined.CallMerge
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FiberManualRecord
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MicOff
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PauseCircle
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.PhoneInTalk
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.SwapCalls
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.localcall.app.model.AudioRoute
import com.localcall.app.model.CallEndReason
import com.localcall.app.model.CallQuality
import com.localcall.app.model.CallState
import com.localcall.app.model.DiscoveredPeer
import com.localcall.app.net.NetworkPorts
import com.localcall.app.ui.components.InitialsAvatar
import com.localcall.app.ui.components.IosDivider
import com.localcall.app.ui.components.RoundCallControlButton
import com.localcall.app.ui.components.SignalBars
import com.localcall.app.ui.components.formatDuration
import com.localcall.app.ui.theme.LocalCallColors
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun IncomingCallScreen(
    callerName: String,
    callerUuid: String,
    callerAvatarColor: String? = null,
    signalBars: Int? = null,
    useSlideToAnswer: Boolean = false,
    onDecline: () -> Unit,
    onAccept: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(LocalCallColors.Background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 28.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Spacer(Modifier.height(44.dp))
                InitialsAvatar(
                    name = callerName,
                    seed = callerUuid,
                    size = 112.dp,
                    fontSize = 38.sp,
                    avatarColor = callerAvatarColor
                )
                Spacer(Modifier.height(26.dp))
                Text(
                    text = callerName,
                    fontSize = 34.sp,
                    fontWeight = FontWeight.Bold,
                    color = LocalCallColors.TextPrimary,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "HomeLine Audio",
                        fontSize = 17.sp,
                        color = LocalCallColors.TextSecondary,
                        fontWeight = FontWeight.Normal
                    )
                    SignalBars(bars = signalBars)
                }
            }

            if (useSlideToAnswer) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(24.dp)
                ) {
                    SlideToAnswer(onAnswer = onAccept)
                    RoundCallControlButton(
                        icon = Icons.Outlined.CallEnd,
                        label = "Decline",
                        backgroundColor = LocalCallColors.Red,
                        iconTint = Color.White,
                        borderColor = null,
                        size = 58.dp,
                        onClick = onDecline
                    )
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 20.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RoundCallControlButton(
                        icon = Icons.Outlined.CallEnd,
                        label = "Decline",
                        backgroundColor = LocalCallColors.Red,
                        iconTint = Color.White,
                        borderColor = null,
                        size = 76.dp,
                        onClick = onDecline
                    )
                    RoundCallControlButton(
                        icon = Icons.Outlined.Call,
                        label = "Accept",
                        backgroundColor = LocalCallColors.Green,
                        iconTint = Color.White,
                        borderColor = null,
                        size = 76.dp,
                        onClick = onAccept
                    )
                }
            }
        }
    }
}

/**
 * Apple-style horizontal Slide to Answer pill track (`72.dp` `#F2F2F7` pill, `64.dp` green circle handle).
 * Supports drag past 80% threshold, Animatable spring-back, left-to-right shimmering label, haptic feedback,
 * dynamic width measurement, single-fire guard, and TalkBack "Answer" custom action.
 */
@Composable
fun SlideToAnswer(
    onAnswer: () -> Unit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    val trackHeight = 72.dp
    val handleSize = 64.dp
    val innerPad = 4.dp
    val handlePx = with(density) { handleSize.toPx() }
    val padPx = with(density) { innerPad.toPx() }

    var trackWidthPx by remember { mutableFloatStateOf(0f) }
    val maxOffsetPx = (trackWidthPx - handlePx - (padPx * 2f)).coerceAtLeast(1f)
    val offsetX = remember { Animatable(0f) }
    var triggered by remember { mutableStateOf(false) }

    val shimmerTransition = rememberInfiniteTransition(label = "slideShimmer")
    val shimmerPhase by shimmerTransition.animateFloat(
        initialValue = -0.4f,
        targetValue = 1.4f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1_650, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "shimmerPhase"
    )

    val progress = (offsetX.value / maxOffsetPx).coerceIn(0f, 1f)
    val labelAlpha = (1f - progress * 1.6f).coerceIn(0f, 1f)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp)
            .height(trackHeight)
            .clip(CircleShape)
            .background(LocalCallColors.SecondarySurface)
            .border(0.5.dp, LocalCallColors.Hairline, CircleShape)
            .onSizeChanged { trackWidthPx = it.width.toFloat() }
            .semantics {
                customActions = listOf(
                    CustomAccessibilityAction("Answer") {
                        if (!triggered) {
                            triggered = true
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onAnswer()
                        }
                        true
                    }
                )
            }
            .pointerInput(maxOffsetPx, triggered) {
                detectHorizontalDragGestures(
                    onDragEnd = {
                        val fraction = offsetX.value / maxOffsetPx
                        if (fraction >= 0.80f && !triggered) {
                            triggered = true
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            scope.launch {
                                offsetX.animateTo(maxOffsetPx, tween(110))
                                onAnswer()
                            }
                        } else if (!triggered) {
                            scope.launch {
                                offsetX.animateTo(
                                    targetValue = 0f,
                                    animationSpec = spring(
                                        dampingRatio = Spring.DampingRatioMediumBouncy,
                                        stiffness = Spring.StiffnessMedium
                                    )
                                )
                            }
                        }
                    },
                    onDragCancel = {
                        if (!triggered) {
                            scope.launch {
                                offsetX.animateTo(
                                    targetValue = 0f,
                                    animationSpec = spring(
                                        dampingRatio = Spring.DampingRatioMediumBouncy,
                                        stiffness = Spring.StiffnessMedium
                                    )
                                )
                            }
                        }
                    },
                    onHorizontalDrag = { change, dragAmount ->
                        if (triggered) return@detectHorizontalDragGestures
                        change.consume()
                        scope.launch {
                            val next = (offsetX.value + dragAmount).coerceIn(0f, maxOffsetPx)
                            offsetX.snapTo(next)
                            if (next / maxOffsetPx >= 0.80f && !triggered) {
                                triggered = true
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                offsetX.animateTo(maxOffsetPx, tween(90))
                                onAnswer()
                            }
                        }
                    }
                )
            }
            .padding(innerPad),
        contentAlignment = Alignment.CenterStart
    ) {
        val shimmerBrush = Brush.linearGradient(
            colors = listOf(
                Color(0xFF8E8E93),
                Color(0xFF1C1C1E),
                Color(0xFF8E8E93)
            ),
            start = Offset(x = (shimmerPhase - 0.35f) * trackWidthPx, y = 0f),
            end = Offset(x = (shimmerPhase + 0.35f) * trackWidthPx, y = 0f)
        )

        Text(
            text = "slide to answer",
            style = TextStyle(
                brush = shimmerBrush,
                fontSize = 18.sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 36.dp)
                .alpha(labelAlpha)
        )

        Box(
            modifier = Modifier
                .offset { IntOffset(offsetX.value.roundToInt(), 0) }
                .size(handleSize)
                .clip(CircleShape)
                .background(LocalCallColors.Green),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Outlined.Call,
                contentDescription = "Answer",
                tint = Color.White,
                modifier = Modifier.size(30.dp)
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun OutgoingAndActiveCallScreen(
    state: CallState,
    peerAvatarColor: String? = null,
    signalBars: Int? = null,
    discoveredPeers: List<DiscoveredPeer> = emptyList(),
    peerBarsMap: Map<String, Int> = emptyMap(),
    askBeforeRecording: Boolean = false,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
    onToggleBluetooth: () -> Unit = {},
    onSelectAudioRoute: (AudioRoute) -> Unit = {},
    onToggleHold: () -> Unit = {},
    onToggleRecord: (confirmed: Boolean) -> Unit = {},
    onAddParticipant: (uuid: String, name: String, ip: String, port: Int, asConference: Boolean) -> Unit = { _, _, _, _, _ -> },
    onRemoveConfMember: (uuid: String) -> Unit = {},
    onMergeHeldCall: () -> Unit = {},
    onMinimize: () -> Unit = {},
    onEndCall: () -> Unit,
    onHoldAndAcceptWaiting: () -> Unit = {},
    onEndAndAcceptWaiting: () -> Unit = {},
    onDeclineWaiting: () -> Unit = {},
    onSwapHeld: () -> Unit = {},
    onEndHeld: () -> Unit = {}
) {
    val context = LocalContext.current
    val activity = context as? Activity

    val activeState = state as? CallState.Active
    val keepScreenOn = activeState != null && activeState.audioRoute == AudioRoute.SPEAKER

    DisposableEffect(activity, keepScreenOn) {
        val win = activity?.window
        if (win != null && keepScreenOn) {
            win.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            if (win != null && keepScreenOn) {
                win.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    val peerName: String
    val peerUuid: String
    val isMuted: Boolean
    val isSpeaker: Boolean
    val isBluetooth: Boolean
    val audioRoute: AudioRoute

    when (state) {
        is CallState.Outgoing -> {
            peerName = state.peerName
            peerUuid = state.peerUuid
            isMuted = state.isMuted
            isSpeaker = state.isSpeaker
            isBluetooth = false
            audioRoute = if (state.isSpeaker) AudioRoute.SPEAKER else AudioRoute.EARPIECE
        }
        is CallState.Active -> {
            peerName = state.peerName
            peerUuid = state.peerUuid
            isMuted = state.isMuted
            isSpeaker = state.isSpeaker
            isBluetooth = state.isBluetooth
            audioRoute = state.audioRoute
        }
        is CallState.Ended -> {
            peerName = state.peerName
            peerUuid = state.peerUuid
            isMuted = false
            isSpeaker = false
            isBluetooth = false
            audioRoute = AudioRoute.EARPIECE
        }
        CallState.Idle, is CallState.Incoming -> return
    }

    var showAudioSheet by remember { mutableStateOf(false) }
    var showAddParticipantSheet by remember { mutableStateOf(false) }
    var showRecordConfirmDialog by remember { mutableStateOf(false) }
    var dismissedRecBanner by remember(activeState?.callId) { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(LocalCallColors.Background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 18.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (activeState?.waitingCall != null) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp),
                        shape = RoundedCornerShape(14.dp),
                        color = LocalCallColors.SecondarySurface,
                        border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
                        shadowElevation = 0.dp,
                        tonalElevation = 0.dp
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text(
                                text = "Incoming Call Waiting",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = LocalCallColors.TextSecondary
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = activeState.waitingCall.peerName,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                                color = LocalCallColors.TextPrimary
                            )
                            Spacer(Modifier.height(10.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = onDeclineWaiting,
                                    shape = RoundedCornerShape(10.dp),
                                    border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                    modifier = Modifier.weight(0.9f)
                                ) {
                                    Text("Decline", color = LocalCallColors.Red, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                OutlinedButton(
                                    onClick = onHoldAndAcceptWaiting,
                                    shape = RoundedCornerShape(10.dp),
                                    border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                    modifier = Modifier.weight(1.1f)
                                ) {
                                    Text("Hold & Accept", color = LocalCallColors.TextPrimary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Button(
                                    onClick = onEndAndAcceptWaiting,
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = LocalCallColors.Green),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp),
                                    modifier = Modifier.weight(1.1f)
                                ) {
                                    Text("End & Accept", color = Color.White, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }

                if (activeState?.heldCall != null) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp),
                        shape = RoundedCornerShape(14.dp),
                        color = LocalCallColors.SecondarySurface,
                        border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
                        shadowElevation = 0.dp,
                        tonalElevation = 0.dp
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.PauseCircle,
                                contentDescription = null,
                                tint = LocalCallColors.TextSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "On Hold: ${activeState.heldCall.peerName}",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = LocalCallColors.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = onSwapHeld) {
                                Icon(Icons.Outlined.SwapCalls, contentDescription = null, tint = LocalCallColors.TextPrimary, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(3.dp))
                                Text("Swap", color = LocalCallColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                            TextButton(onClick = onMergeHeldCall) {
                                Icon(Icons.Outlined.CallMerge, contentDescription = null, tint = LocalCallColors.Green, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(3.dp))
                                Text("Merge", color = LocalCallColors.Green, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                            TextButton(onClick = onEndHeld) {
                                Text("End", color = LocalCallColors.Red, fontSize = 12.sp)
                            }
                        }
                    }
                }

                if (activeState != null && activeState.isPeerRecording && !dismissedRecBanner) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 8.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = LocalCallColors.SecondarySurface,
                        border = BorderStroke(0.5.dp, LocalCallColors.Red.copy(alpha = 0.45f)),
                        shadowElevation = 0.dp,
                        tonalElevation = 0.dp
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(LocalCallColors.Red)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "This call is being recorded",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = LocalCallColors.TextPrimary,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { dismissedRecBanner = true }) {
                                Text("OK", color = LocalCallColors.TextSecondary, fontSize = 12.sp)
                            }
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                InitialsAvatar(
                    name = peerName,
                    seed = peerUuid,
                    size = if (activeState?.confParticipants?.isNotEmpty() == true) 76.dp else 98.dp,
                    fontSize = 32.sp,
                    avatarColor = peerAvatarColor
                )
                Spacer(Modifier.height(16.dp))
                Text(
                    text = peerName,
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Bold,
                    color = LocalCallColors.TextPrimary,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(6.dp))

                when (state) {
                    is CallState.Outgoing -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = when {
                                    state.isWaitingOnPeer -> "$peerName is on another call"
                                    state.isRinging -> "Ringing..."
                                    else -> "Calling..."
                                },
                                fontSize = 17.sp,
                                color = LocalCallColors.TextSecondary
                            )
                            SignalBars(bars = signalBars)
                        }
                        if (state.isRelayed) {
                            Spacer(Modifier.height(8.dp))
                            StatusPill(text = "Via bridge relay")
                        }
                    }
                    is CallState.Active -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = if (state.isLocalOnHold) "On Hold" else formatDuration(state.elapsedSeconds),
                                style = TextStyle(
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = if (state.isLocalOnHold) LocalCallColors.Red else LocalCallColors.TextSecondary,
                                    fontFeatureSettings = "tnum"
                                )
                            )
                            SignalBars(bars = signalBars ?: when (state.quality) {
                                CallQuality.GOOD -> 4
                                CallQuality.FAIR -> 2
                                CallQuality.POOR -> 1
                            })
                        }

                        if (state.isRecordingLocal || state.isPeerRecording) {
                            Spacer(Modifier.height(8.dp))
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = LocalCallColors.SecondarySurface,
                                border = BorderStroke(0.5.dp, LocalCallColors.Red.copy(alpha = 0.5f))
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(LocalCallColors.Red)
                                    )
                                    val recText = when {
                                        state.isRecordingLocal -> "Recording ${formatDuration(state.recordingElapsedSeconds)}"
                                        else -> "Peer Recording"
                                    }
                                    Text(
                                        text = recText,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = LocalCallColors.Red
                                    )
                                }
                            }
                        }

                        Spacer(Modifier.height(10.dp))
                        CallQualityPill(
                            quality = state.quality,
                            packetLossPercent = state.packetLossPercent,
                            jitterMs = state.jitterMs,
                            codecLabel = "${state.activeCodec.uppercase()} • ${state.bitrateKbps}k • ${state.frameMs}ms"
                        )

                        if (state.confParticipants.isNotEmpty()) {
                            Spacer(Modifier.height(10.dp))
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                state.confParticipants.forEach { member ->
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = LocalCallColors.SecondarySurface,
                                        border = BorderStroke(0.5.dp, LocalCallColors.Hairline)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Text(
                                                text = member.name,
                                                fontSize = 12.sp,
                                                fontWeight = if (member.isHost) FontWeight.SemiBold else FontWeight.Normal,
                                                color = LocalCallColors.TextPrimary
                                            )
                                            SignalBars(bars = member.signalBars)
                                            if (state.isConfHost && !member.isHost) {
                                                Icon(
                                                    imageVector = Icons.Outlined.Close,
                                                    contentDescription = "Remove ${member.name}",
                                                    tint = LocalCallColors.Red,
                                                    modifier = Modifier
                                                        .size(16.dp)
                                                        .clickable { onRemoveConfMember(member.uuid) }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (state.isRelayed) {
                            Spacer(Modifier.height(6.dp))
                            StatusPill(text = "Via bridge relay")
                        }
                        if (state.isRemoteOnHold) {
                            Spacer(Modifier.height(6.dp))
                            StatusPill(text = "$peerName placed you on hold")
                        }
                        if (state.isPausedBySystem) {
                            Spacer(Modifier.height(6.dp))
                            StatusPill(text = "Paused for cellular phone call")
                        }
                    }
                    is CallState.Ended -> {
                        Text(
                            text = endReasonLabel(state.reason),
                            fontSize = 17.sp,
                            color = LocalCallColors.Red,
                            fontWeight = FontWeight.Medium
                        )
                    }
                    else -> Unit
                }
            }

            // Apple Phone Style 3x2 Action Grid + Center Red End Button
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(22.dp)
            ) {
                if (state is CallState.Outgoing || state is CallState.Active) {
                    val audioIcon = when (audioRoute) {
                        AudioRoute.BLUETOOTH -> Icons.Outlined.BluetoothAudio
                        AudioRoute.SPEAKER -> Icons.AutoMirrored.Outlined.VolumeUp
                        AudioRoute.EARPIECE -> Icons.Outlined.PhoneInTalk
                    }
                    val audioActive = audioRoute != AudioRoute.EARPIECE
                    val audioLabel = if (activeState?.isBluetoothAvailable == true || audioRoute == AudioRoute.BLUETOOTH) {
                        "Audio ▾"
                    } else {
                        if (audioRoute == AudioRoute.SPEAKER) "Speaker" else "Audio ▾"
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        RoundCallControlButton(
                            icon = if (isMuted) Icons.Outlined.MicOff else Icons.Outlined.Mic,
                            label = if (isMuted) "Muted" else "Mute",
                            backgroundColor = if (isMuted) LocalCallColors.Charcoal else LocalCallColors.SecondarySurface,
                            iconTint = if (isMuted) Color.White else LocalCallColors.TextPrimary,
                            onClick = onToggleMute
                        )

                        RoundCallControlButton(
                            icon = audioIcon,
                            label = audioLabel,
                            backgroundColor = if (audioActive) LocalCallColors.Charcoal else LocalCallColors.SecondarySurface,
                            iconTint = if (audioActive) Color.White else LocalCallColors.TextPrimary,
                            onClick = {
                                if (activeState != null && activeState.isBluetoothAvailable) {
                                    showAudioSheet = true
                                } else {
                                    onToggleSpeaker()
                                }
                            },
                            onLongClick = { showAudioSheet = true }
                        )

                        if (activeState != null) {
                            val isRec = activeState.isRecordingLocal
                            RoundCallControlButton(
                                icon = Icons.Outlined.FiberManualRecord,
                                label = if (isRec) "Stop Rec" else "Record",
                                backgroundColor = if (isRec) LocalCallColors.Red else LocalCallColors.SecondarySurface,
                                iconTint = if (isRec) Color.White else LocalCallColors.Red,
                                borderColor = if (isRec) null else LocalCallColors.Hairline,
                                onClick = {
                                    if (!isRec && askBeforeRecording) {
                                        showRecordConfirmDialog = true
                                    } else {
                                        onToggleRecord(true)
                                    }
                                }
                            )
                        }
                    }

                    if (activeState != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly
                        ) {
                            val canAddMore = activeState.confParticipants.size < 4
                            RoundCallControlButton(
                                icon = Icons.Outlined.PersonAdd,
                                label = "Add Call",
                                backgroundColor = LocalCallColors.SecondarySurface,
                                iconTint = if (canAddMore) LocalCallColors.TextPrimary else LocalCallColors.TextTertiary,
                                onClick = { if (canAddMore) showAddParticipantSheet = true }
                            )

                            RoundCallControlButton(
                                icon = if (activeState.isLocalOnHold) Icons.Outlined.PlayArrow else Icons.Outlined.Pause,
                                label = if (activeState.isLocalOnHold) "Resume" else "Hold",
                                backgroundColor = if (activeState.isLocalOnHold) LocalCallColors.Charcoal else LocalCallColors.SecondarySurface,
                                iconTint = if (activeState.isLocalOnHold) Color.White else LocalCallColors.TextPrimary,
                                onClick = onToggleHold
                            )

                            RoundCallControlButton(
                                icon = Icons.Outlined.KeyboardArrowDown,
                                label = "Hide",
                                backgroundColor = LocalCallColors.SecondarySurface,
                                iconTint = LocalCallColors.TextPrimary,
                                onClick = onMinimize
                            )
                        }
                    }
                }

                RoundCallControlButton(
                    icon = Icons.Outlined.CallEnd,
                    label = "End",
                    backgroundColor = LocalCallColors.Red,
                    iconTint = Color.White,
                    borderColor = null,
                    size = 74.dp,
                    onClick = onEndCall
                )
            }
        }
    }

    if (showRecordConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showRecordConfirmDialog = false },
            containerColor = LocalCallColors.Background,
            tonalElevation = 0.dp,
            title = { Text("Start Recording?", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "All participants will see a visible Recording indicator. Recordings are stored privately on this device.",
                    color = LocalCallColors.TextSecondary,
                    fontSize = 14.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showRecordConfirmDialog = false
                        onToggleRecord(true)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = LocalCallColors.Red),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp)
                ) {
                    Text("Record", color = Color.White, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showRecordConfirmDialog = false }) {
                    Text("Cancel", color = LocalCallColors.TextSecondary)
                }
            }
        )
    }

    if (showAudioSheet && activeState != null) {
        ModalBottomSheet(
            onDismissRequest = { showAudioSheet = false },
            containerColor = LocalCallColors.Background
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp)
            ) {
                Text(
                    text = "Audio Output",
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    color = LocalCallColors.TextPrimary
                )
                Spacer(Modifier.height(12.dp))

                AudioRouteOptionRow(
                    title = "Phone (Earpiece)",
                    selected = activeState.audioRoute == AudioRoute.EARPIECE,
                    onClick = {
                        showAudioSheet = false
                        onSelectAudioRoute(AudioRoute.EARPIECE)
                    }
                )
                IosDivider()
                AudioRouteOptionRow(
                    title = "Speaker",
                    selected = activeState.audioRoute == AudioRoute.SPEAKER,
                    onClick = {
                        showAudioSheet = false
                        onSelectAudioRoute(AudioRoute.SPEAKER)
                    }
                )
                if (activeState.isBluetoothAvailable) {
                    IosDivider()
                    val btLabel = activeState.availableBluetoothDevices.firstOrNull()
                        ?.let { "Bluetooth ($it)" } ?: "Bluetooth Headset"
                    AudioRouteOptionRow(
                        title = btLabel,
                        selected = activeState.audioRoute == AudioRoute.BLUETOOTH,
                        onClick = {
                            showAudioSheet = false
                            onSelectAudioRoute(AudioRoute.BLUETOOTH)
                        }
                    )
                }
                Spacer(Modifier.height(20.dp))
            }
        }
    }

    if (showAddParticipantSheet && activeState != null) {
        val currentMemberUuids = buildSet {
            add(activeState.peerUuid)
            activeState.confParticipants.forEach { add(it.uuid) }
        }
        val candidates = discoveredPeers.filter { it.uuid !in currentMemberUuids }

        ModalBottomSheet(
            onDismissRequest = { showAddParticipantSheet = false },
            containerColor = LocalCallColors.Background
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 10.dp)
            ) {
                Text(
                    text = "Add to Call",
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    color = LocalCallColors.TextPrimary
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Merge into a conference (up to 4 people) or put current call on hold.",
                    fontSize = 13.sp,
                    color = LocalCallColors.TextSecondary
                )
                Spacer(Modifier.height(12.dp))

                if (candidates.isEmpty()) {
                    Text(
                        text = "No other nearby devices are online right now.",
                        fontSize = 14.sp,
                        color = LocalCallColors.TextSecondary,
                        modifier = Modifier.padding(vertical = 20.dp)
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(bottom = 24.dp)
                    ) {
                        items(candidates, key = { it.uuid }) { peer ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                InitialsAvatar(
                                    name = peer.name,
                                    seed = peer.uuid,
                                    size = 38.dp,
                                    isOnline = true,
                                    avatarColor = peer.avatarColor
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = peer.name,
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = LocalCallColors.TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    SignalBars(bars = peerBarsMap[peer.uuid] ?: 4)
                                }
                                if (!activeState.isConfHost && activeState.heldCall == null) {
                                    OutlinedButton(
                                        onClick = {
                                            showAddParticipantSheet = false
                                            onAddParticipant(peer.uuid, peer.name, peer.ip, peer.tcpPort.takeIf { it > 0 } ?: NetworkPorts.TCP_SIGNALING_PORT, false)
                                        },
                                        shape = RoundedCornerShape(10.dp),
                                        border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                    ) {
                                        Text("Hold & Call", fontSize = 12.sp, color = LocalCallColors.TextPrimary)
                                    }
                                    Spacer(Modifier.width(6.dp))
                                }
                                Button(
                                    onClick = {
                                        showAddParticipantSheet = false
                                        onAddParticipant(peer.uuid, peer.name, peer.ip, peer.tcpPort.takeIf { it > 0 } ?: NetworkPorts.TCP_SIGNALING_PORT, true)
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = LocalCallColors.Green),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp)
                                ) {
                                    Text("Add", fontSize = 12.sp, color = Color.White, fontWeight = FontWeight.SemiBold)
                                }
                            }
                            IosDivider()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AudioRouteOptionRow(
    title: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            fontSize = 16.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = LocalCallColors.TextPrimary,
            modifier = Modifier.weight(1f)
        )
        if (selected) {
            Icon(
                imageVector = Icons.Outlined.Check,
                contentDescription = "Selected",
                tint = LocalCallColors.Green
            )
        }
    }
}

@Composable
private fun CallQualityPill(
    quality: CallQuality,
    packetLossPercent: Float,
    jitterMs: Float,
    codecLabel: String
) {
    val dotColor = when (quality) {
        CallQuality.GOOD -> LocalCallColors.Green
        CallQuality.FAIR -> Color(0xFF8E8E93)
        CallQuality.POOR -> LocalCallColors.Red
    }
    val metricText = String.format(
        Locale.US,
        "%s • %.0f ms jitter • %.0f%% loss • %s",
        quality.label,
        jitterMs,
        packetLossPercent,
        codecLabel
    )

    Surface(
        shape = RoundedCornerShape(999.dp),
        color = LocalCallColors.SecondarySurface,
        border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
        shadowElevation = 0.dp,
        tonalElevation = 0.dp
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = metricText,
                fontSize = 12.sp,
                color = LocalCallColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun StatusPill(text: String) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = LocalCallColors.SecondarySurface,
        border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
        shadowElevation = 0.dp,
        tonalElevation = 0.dp
    ) {
        Text(
            text = text,
            fontSize = 12.sp,
            color = LocalCallColors.TextSecondary,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
        )
    }
}

private fun endReasonLabel(reason: CallEndReason): String = when (reason) {
    CallEndReason.NORMAL -> "Call Ended"
    CallEndReason.DECLINED -> "Declined"
    CallEndReason.BUSY -> "User Busy"
    CallEndReason.MISSED_TIMEOUT -> "No Answer"
    CallEndReason.DND_SILENCED -> "Unavailable"
    CallEndReason.CONNECTION_LOST -> "Connection Lost"
    CallEndReason.CELLULAR_INTERRUPTION -> "Ended for Phone Call"
    CallEndReason.FAILED -> "Call Failed"
}
