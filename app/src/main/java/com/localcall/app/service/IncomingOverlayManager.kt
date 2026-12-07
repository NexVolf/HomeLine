package com.localcall.app.service

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.localcall.app.LocalCallApp
import com.localcall.app.data.AppLogger
import com.localcall.app.data.PopupDisplayStep
import com.localcall.app.model.CallState
import com.localcall.app.ui.call.IncomingCallScreen
import com.localcall.app.ui.theme.LocalCallTheme

/**
 * Layer 4 fallback: full-screen TYPE_APPLICATION_OVERLAY ComposeView window when
 * SYSTEM_ALERT_WINDOW is granted and Activity launch is delayed or suppressed by OEMs.
 */
class IncomingOverlayManager(context: Context) {
    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var overlayView: ComposeView? = null
    private var lifecycleOwner: OverlayLifecycleOwner? = null
    @Volatile
    var isShowing: Boolean = false
        private set
    @Volatile
    private var activeCallId: String = ""

    fun show(
        callId: String,
        peerUuid: String,
        peerName: String,
        avatarColor: String?,
        signalBars: Int?,
        inviteArrivalMs: Long,
        onDecline: () -> Unit,
        onAccept: () -> Unit
    ) {
        if (!Settings.canDrawOverlays(appContext)) return
        mainHandler.post {
            if (isShowing && activeCallId == callId) return@post
            dismissImmediateLocked()

            val app = appContext as? LocalCallApp ?: return@post
            val owner = OverlayLifecycleOwner()
            owner.performCreate()

            val composeView = ComposeView(appContext).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                setViewTreeLifecycleOwner(owner)
                setViewTreeSavedStateRegistryOwner(owner)
                setViewTreeViewModelStoreOwner(owner)

                var firstFrameLogged = false
                setContent {
                    LocalCallTheme {
                        val state by app.container.callManager.callState.collectAsStateWithLifecycle()
                        val discovered by app.container.discoveryManager.peersFlow.collectAsStateWithLifecycle()
                        val peerBars by app.container.linkQualityTracker.peerBarsFlow.collectAsStateWithLifecycle()

                        val incoming = state as? CallState.Incoming
                        if (incoming != null) {
                            val resolvedName = incoming.peerName
                            val resolvedColor = avatarColor
                                ?: app.container.peerRepository.avatarColorCached(incoming.peerUuid)
                                ?: discovered[incoming.peerUuid]?.avatarColor
                            val resolvedBars = peerBars[incoming.peerUuid] ?: signalBars

                            IncomingCallScreen(
                                callerName = resolvedName,
                                callerUuid = incoming.peerUuid,
                                callerAvatarColor = resolvedColor,
                                signalBars = resolvedBars,
                                useSlideToAnswer = true,
                                onDecline = onDecline,
                                onAccept = onAccept
                            )

                            if (!firstFrameLogged) {
                                firstFrameLogged = true
                                val latencyMs = (SystemClock.elapsedRealtime() - inviteArrivalMs).coerceAtLeast(0L)
                                AppLogger.popup("Layer 4 Overlay first frame rendered callId=${incoming.callId} latency=${latencyMs}ms")
                                AppLogger.recordPopupOutcome(
                                    callId = incoming.callId,
                                    step = PopupDisplayStep.OVERLAY_WINDOW,
                                    activityDisplayed = true,
                                    note = "Overlay shown in ${latencyMs}ms",
                                    latencyMs = latencyMs
                                )
                            }
                        } else {
                            // Call accepted/declined/ended elsewhere — tear down cleanly
                            mainHandler.post { dismiss() }
                        }
                    }
                }
            }

            @Suppress("DEPRECATION")
            val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_PHONE
            }

            @Suppress("DEPRECATION")
            val flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                layoutType,
                flags,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }

            val added = runCatching {
                windowManager.addView(composeView, params)
                owner.performResume()
                true
            }.getOrElse { err ->
                owner.performDestroy()
                AppLogger.popup("Layer 4 Overlay addView failed: ${err.message}", isError = true)
                false
            }

            if (added) {
                overlayView = composeView
                lifecycleOwner = owner
                activeCallId = callId
                isShowing = true
            }
        }
    }

    fun dismiss() {
        mainHandler.post { dismissImmediateLocked() }
    }

    private fun dismissImmediateLocked() {
        val view = overlayView
        val owner = lifecycleOwner
        overlayView = null
        lifecycleOwner = null
        activeCallId = ""
        isShowing = false

        if (view != null) {
            runCatching {
                windowManager.removeViewImmediate(view)
            }.onFailure {
                runCatching { windowManager.removeView(view) }
            }
        }
        owner?.performDestroy()
    }

    private class OverlayLifecycleOwner : LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {
        private val registry = LifecycleRegistry(this)
        private val savedStateController = SavedStateRegistryController.create(this)
        private val store = ViewModelStore()

        override val lifecycle: Lifecycle
            get() = registry

        override val savedStateRegistry: SavedStateRegistry
            get() = savedStateController.savedStateRegistry

        override val viewModelStore: ViewModelStore
            get() = store

        fun performCreate() {
            savedStateController.performAttach()
            savedStateController.performRestore(null)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        }

        fun performResume() {
            registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }

        fun performDestroy() {
            runCatching {
                if (registry.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
                }
                if (registry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
                }
                if (registry.currentState.isAtLeast(Lifecycle.State.CREATED)) {
                    registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
                }
            }
            store.clear()
        }
    }
}
