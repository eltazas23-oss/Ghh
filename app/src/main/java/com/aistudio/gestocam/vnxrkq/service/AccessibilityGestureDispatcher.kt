package com.aistudio.gestocam.vnxrkq.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.aistudio.gestocam.vnxrkq.model.ActionDispatchOutcome
import com.aistudio.gestocam.vnxrkq.model.ActionLifecycleState
import com.aistudio.gestocam.vnxrkq.model.DeviceAction
import com.aistudio.gestocam.vnxrkq.vision.WandDragPhase
import kotlin.math.abs
import kotlin.math.hypot

internal class AccessibilityGestureDispatcher(
  private val mainHandler: Handler,
  private val isConnectedHost: () -> Boolean,
  private val isInteractiveHost: () -> Boolean,
  private val screenBoundsProvider: () -> Rect,
  private val safeInteractiveBoundsProvider: (Rect) -> Rect,
  private val performGlobalActionDelegate: (Int) -> Boolean,
  private val dispatchGestureDelegate:
    (GestureDescription, AccessibilityService.GestureResultCallback, Handler) -> Boolean,
  private val onTriggerClickRipple: (Float, Float) -> Unit,
  private val onDispatchErrorChanged: (String?) -> Unit,
) {
  companion object {
    private const val TAG = "GestoCamA11yDispatch"
  }

  private enum class SwipeDirection {
    UP_TO_SCROLL_DOWN,
    DOWN_TO_SCROLL_UP,
    RIGHT_TO_LEFT,
    LEFT_TO_RIGHT,
  }

  private var activeDragStroke: GestureDescription.StrokeDescription? = null
  private var dragGeneration = 0L
  private var dragInFlight = false
  private var dragStartPx = 0f
  private var dragStartPy = 0f
  private var dragHandStartPx = 0f
  private var dragHandLastPx = 0f
  private var dragLastPx = 0f
  private var dragLastPy = 0f
  private var dragLastMoveMs = 0L
  private var dragVxPxPerSec = 0f
  private var dragVyPxPerSec = 0f
  private var dragPeakVxPxPerSec = 0f
  private var dragPeakVxAtMs = 0L
  private var dragLastStrokeSentMs = 0L
  private var hasPendingDragTarget = false
  private var pendingDragPx = 0f
  private var pendingDragPy = 0f
  private var pendingDragEnd = false
  private var pendingDragEndOutcome: ((ActionDispatchOutcome) -> Unit)? = null

  private val dragKeepaliveRunnable = Runnable {
    if (activeDragStroke != null && !dragInFlight) {
      flushPendingDragSegmentOnMain(forceKeepalive = true)
    }
  }

  fun clearActiveDragStateOnMain() {
    mainHandler.removeCallbacks(dragKeepaliveRunnable)
    dragGeneration += 1L
    activeDragStroke = null
    dragInFlight = false
    dragStartPx = 0f
    dragStartPy = 0f
    dragHandStartPx = 0f
    dragHandLastPx = 0f
    dragLastPx = 0f
    dragLastPy = 0f
    dragLastMoveMs = 0L
    dragVxPxPerSec = 0f
    dragVyPxPerSec = 0f
    dragPeakVxPxPerSec = 0f
    dragPeakVxAtMs = 0L
    dragLastStrokeSentMs = 0L
    hasPendingDragTarget = false
    pendingDragPx = 0f
    pendingDragPy = 0f
    pendingDragEnd = false
    pendingDragEndOutcome = null
  }

  fun dispatchWandTap(
    normX: Float,
    normY: Float,
    onOutcome: ((ActionDispatchOutcome) -> Unit)? = null,
  ): Boolean {
    if (Looper.myLooper() == Looper.getMainLooper()) {
      return dispatchWandTapOnMain(normX, normY, onOutcome)
    }
    onOutcome?.invoke(
      ActionDispatchOutcome(
        action = DeviceAction.TOUCH_CENTER_TAP,
        state = ActionLifecycleState.QUEUED,
      )
    )
    val posted =
      mainHandler.post {
        runCatching { dispatchWandTapOnMain(normX, normY, onOutcome) }
          .onFailure { err ->
            Log.w(TAG, "Failed dispatching wand tap", err)
            val msg = "Error al enviar toque con puntero"
            onDispatchErrorChanged(msg)
            onOutcome?.invoke(
              ActionDispatchOutcome(
                action = DeviceAction.TOUCH_CENTER_TAP,
                state = ActionLifecycleState.REJECTED,
                errorMessage = msg,
              )
            )
          }
      }
    if (!posted) {
      val msg = "No se pudo encolar el toque con puntero"
      onDispatchErrorChanged(msg)
      onOutcome?.invoke(
        ActionDispatchOutcome(
          action = DeviceAction.TOUCH_CENTER_TAP,
          state = ActionLifecycleState.REJECTED,
          errorMessage = msg,
        )
      )
    }
    return posted
  }

  private fun dispatchWandTapOnMain(
    normX: Float,
    normY: Float,
    onOutcome: ((ActionDispatchOutcome) -> Unit)?,
  ): Boolean {
    onDispatchErrorChanged(null)
    val bounds = screenBoundsProvider()
    val safeBounds = safeInteractiveBoundsProvider(bounds)
    val width = bounds.width().toFloat().coerceAtLeast(320f)
    val height = bounds.height().toFloat().coerceAtLeast(480f)
    val (px, py) = DisplayBoundsCalculator.resolveClampedScreenPoint(normX, normY, bounds, safeBounds)
    val clampedX = ((px - bounds.left) / width).coerceIn(0f, 1f)
    val clampedY = ((py - bounds.top) / height).coerceIn(0f, 1f)

    val path = Path().apply { moveTo(px, py) }
    val stroke = GestureDescription.StrokeDescription(path, 0L, 55L)
    val gesture = GestureDescription.Builder().addStroke(stroke).build()
    val accepted =
      runCatching {
          dispatchGestureDelegate(
            gesture,
            buildGestureCallback(
              action = DeviceAction.TOUCH_CENTER_TAP,
              onOutcome = onOutcome,
            ),
            mainHandler,
          )
        }
        .getOrDefault(false)

    if (accepted) {
      onTriggerClickRipple(clampedX, clampedY)
      onOutcome?.invoke(
        ActionDispatchOutcome(
          action = DeviceAction.TOUCH_CENTER_TAP,
          state = ActionLifecycleState.ACCEPTED,
        )
      )
    } else {
      val msg = "Toque rechazado por el sistema"
      onDispatchErrorChanged(msg)
      onOutcome?.invoke(
        ActionDispatchOutcome(
          action = DeviceAction.TOUCH_CENTER_TAP,
          state = ActionLifecycleState.REJECTED,
          errorMessage = msg,
        )
      )
    }
    return accepted
  }

  fun dispatchWandDrag(
    phase: WandDragPhase,
    normX: Float,
    normY: Float,
    onOutcome: ((ActionDispatchOutcome) -> Unit)? = null,
  ): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
      onOutcome?.invoke(
        ActionDispatchOutcome(
          action = DeviceAction.TOUCH_SWIPE_LEFT,
          state = ActionLifecycleState.REJECTED,
          errorMessage = "Arrastre continuo requiere Android 8.0+",
        )
      )
      return false
    }
    if (Looper.myLooper() == Looper.getMainLooper()) {
      return dispatchWandDragOnMain(phase, normX, normY, onOutcome)
    }
    if (phase == WandDragPhase.START || phase == WandDragPhase.END) {
      onOutcome?.invoke(
        ActionDispatchOutcome(
          action = DeviceAction.TOUCH_SWIPE_LEFT,
          state = ActionLifecycleState.QUEUED,
        )
      )
    }
    val posted =
      mainHandler.post {
        runCatching { dispatchWandDragOnMain(phase, normX, normY, onOutcome) }
          .onFailure { err ->
            Log.w(TAG, "Failed dispatching wand drag", err)
            if (phase == WandDragPhase.START || phase == WandDragPhase.END) {
              val msg = "Error al ejecutar arrastre con puntero"
              onDispatchErrorChanged(msg)
              onOutcome?.invoke(
                ActionDispatchOutcome(
                  action = DeviceAction.TOUCH_SWIPE_LEFT,
                  state = ActionLifecycleState.REJECTED,
                  errorMessage = msg,
                )
              )
            }
          }
      }
    if (!posted && (phase == WandDragPhase.START || phase == WandDragPhase.END)) {
      val msg = "No se pudo encolar el arrastre con puntero"
      onDispatchErrorChanged(msg)
      onOutcome?.invoke(
        ActionDispatchOutcome(
          action = DeviceAction.TOUCH_SWIPE_LEFT,
          state = ActionLifecycleState.REJECTED,
          errorMessage = msg,
        )
      )
    }
    return posted
  }

  fun executeAction(
    action: DeviceAction,
    onOutcome: ((ActionDispatchOutcome) -> Unit)? = null,
  ): Boolean {
    if (Looper.myLooper() == Looper.getMainLooper()) {
      return executeActionOnMain(action, onOutcome)
    }
    onOutcome?.invoke(
      ActionDispatchOutcome(
        action = action,
        state = ActionLifecycleState.QUEUED,
      )
    )
    val posted =
      mainHandler.post {
        runCatching { executeActionOnMain(action, onOutcome) }
          .onFailure { err ->
            Log.w(TAG, "Failed executing accessibility action $action", err)
            val msg = "Error al ejecutar acción del sistema"
            onDispatchErrorChanged(msg)
            onOutcome?.invoke(
              ActionDispatchOutcome(
                action = action,
                state = ActionLifecycleState.REJECTED,
                errorMessage = msg,
              )
            )
          }
      }
    if (!posted) {
      val msg = "No se pudo encolar la acción del sistema"
      onDispatchErrorChanged(msg)
      onOutcome?.invoke(
        ActionDispatchOutcome(
          action = action,
          state = ActionLifecycleState.REJECTED,
          errorMessage = msg,
        )
      )
    }
    return posted
  }

  private fun executeActionOnMain(
    action: DeviceAction,
    onOutcome: ((ActionDispatchOutcome) -> Unit)?,
  ): Boolean {
    onDispatchErrorChanged(null)
    return when (action) {
      DeviceAction.GLOBAL_BACK ->
        dispatchGlobalAction(action, AccessibilityService.GLOBAL_ACTION_BACK, onOutcome)
      DeviceAction.GLOBAL_HOME ->
        dispatchGlobalAction(action, AccessibilityService.GLOBAL_ACTION_HOME, onOutcome)
      DeviceAction.GLOBAL_RECENTS ->
        dispatchGlobalAction(action, AccessibilityService.GLOBAL_ACTION_RECENTS, onOutcome)
      DeviceAction.GLOBAL_NOTIFICATIONS ->
        dispatchGlobalAction(action, AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS, onOutcome)
      DeviceAction.GLOBAL_QUICK_SETTINGS ->
        dispatchGlobalAction(action, AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS, onOutcome)
      DeviceAction.GLOBAL_LOCK_SCREEN ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
          dispatchGlobalAction(action, AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN, onOutcome)
        } else {
          rejectAction(action, "Bloquear pantalla requiere Android 9+", onOutcome)
        }
      DeviceAction.GLOBAL_SCREENSHOT ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
          dispatchGlobalAction(action, AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT, onOutcome)
        } else {
          rejectAction(action, "Captura de pantalla requiere Android 9+", onOutcome)
        }
      DeviceAction.TOUCH_SWIPE_LEFT ->
        dispatchSwipe(SwipeDirection.RIGHT_TO_LEFT, action = action, onOutcome = onOutcome)
      DeviceAction.TOUCH_SWIPE_RIGHT ->
        dispatchSwipe(SwipeDirection.LEFT_TO_RIGHT, action = action, onOutcome = onOutcome)
      DeviceAction.TOUCH_SCROLL_DOWN ->
        dispatchSwipe(SwipeDirection.UP_TO_SCROLL_DOWN, action = action, onOutcome = onOutcome)
      DeviceAction.TOUCH_SCROLL_UP ->
        dispatchSwipe(SwipeDirection.DOWN_TO_SCROLL_UP, action = action, onOutcome = onOutcome)
      DeviceAction.TOUCH_CENTER_TAP -> dispatchCenterTap(action, onOutcome)
      else -> rejectAction(action, "Acción no soportada por accesibilidad", onOutcome)
    }
  }

  private fun dispatchGlobalAction(
    action: DeviceAction,
    globalActionId: Int,
    onOutcome: ((ActionDispatchOutcome) -> Unit)?,
  ): Boolean {
    val ok = runCatching { performGlobalActionDelegate(globalActionId) }.getOrDefault(false)
    if (ok) {
      onOutcome?.invoke(ActionDispatchOutcome(action = action, state = ActionLifecycleState.ACCEPTED))
      onOutcome?.invoke(ActionDispatchOutcome(action = action, state = ActionLifecycleState.COMPLETED))
    } else {
      val msg = "Acción rechazada por el sistema"
      onDispatchErrorChanged(msg)
      onOutcome?.invoke(
        ActionDispatchOutcome(
          action = action,
          state = ActionLifecycleState.REJECTED,
          errorMessage = msg,
        )
      )
    }
    return ok
  }

  private fun rejectAction(
    action: DeviceAction,
    message: String,
    onOutcome: ((ActionDispatchOutcome) -> Unit)?,
  ): Boolean {
    onDispatchErrorChanged(message)
    onOutcome?.invoke(
      ActionDispatchOutcome(
        action = action,
        state = ActionLifecycleState.REJECTED,
        errorMessage = message,
      )
    )
    return false
  }

  private fun scheduleDragKeepaliveOnMain(nowMs: Long = SystemClock.uptimeMillis()) {
    mainHandler.removeCallbacks(dragKeepaliveRunnable)
    if (activeDragStroke == null || dragInFlight) return
    val elapsed = nowMs - dragLastStrokeSentMs
    val delayMs =
      (WandDragPhysics.KEEPALIVE_INTERVAL_MS - elapsed)
        .coerceIn(32L, WandDragPhysics.KEEPALIVE_INTERVAL_MS)
    mainHandler.postDelayed(dragKeepaliveRunnable, delayMs)
  }

  private fun dispatchWandDragOnMain(
    phase: WandDragPhase,
    normX: Float,
    normY: Float,
    onOutcome: ((ActionDispatchOutcome) -> Unit)?,
  ): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
    onDispatchErrorChanged(null)
    val bounds = screenBoundsProvider()
    val safeBounds = safeInteractiveBoundsProvider(bounds)
    val (handPx, handPy) = DisplayBoundsCalculator.resolveClampedScreenPoint(normX, normY, bounds, safeBounds)

    when (phase) {
      WandDragPhase.START -> {
        clearActiveDragStateOnMain()
        val nowMs = SystemClock.uptimeMillis()
        val path = Path().apply { moveTo(handPx, handPy) }
        val stroke =
          GestureDescription.StrokeDescription(
            path,
            0L,
            WandDragPhysics.START_STROKE_DURATION_MS,
            true,
          )
        val generation = dragGeneration
        activeDragStroke = stroke
        dragInFlight = true
        dragStartPx = handPx
        dragStartPy = handPy
        dragHandStartPx = handPx
        dragHandLastPx = handPx
        dragLastPx = handPx
        dragLastPy = handPy
        dragLastMoveMs = nowMs
        dragVxPxPerSec = 0f
        dragVyPxPerSec = 0f
        dragPeakVxPxPerSec = 0f
        dragPeakVxAtMs = 0L
        dragLastStrokeSentMs = nowMs
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val dispatched =
          runCatching {
              dispatchGestureDelegate(
                gesture,
                buildDragGestureCallback(generation),
                mainHandler,
              )
            }
            .getOrDefault(false)
        if (!dispatched) {
          clearActiveDragStateOnMain()
          val msg = "Arrastre rechazado por el sistema"
          onDispatchErrorChanged(msg)
          onOutcome?.invoke(
            ActionDispatchOutcome(
              action = DeviceAction.TOUCH_SWIPE_LEFT,
              state = ActionLifecycleState.REJECTED,
              errorMessage = msg,
            )
          )
        } else {
          onOutcome?.invoke(
            ActionDispatchOutcome(
              action = DeviceAction.TOUCH_SWIPE_LEFT,
              state = ActionLifecycleState.ACCEPTED,
            )
          )
        }
        return dispatched
      }

      WandDragPhase.MOVE -> {
        if (activeDragStroke == null) return false
        dragHandLastPx = handPx
        val (touchPx, touchPy) =
          WandDragPhysics.resolveScreenSwitchTouchPoint(
            startPx = dragStartPx,
            handPx = handPx,
            handPy = handPy,
            handStartPx = dragHandStartPx,
            boundsLeft = safeBounds.left.toFloat(),
            boundsTop = safeBounds.top.toFloat(),
            boundsRight = safeBounds.right.toFloat(),
            boundsBottom = safeBounds.bottom.toFloat(),
          )
        pendingDragPx = touchPx
        pendingDragPy = touchPy
        hasPendingDragTarget = true
        if (!dragInFlight) {
          flushPendingDragSegmentOnMain()
        }
        return true
      }

      WandDragPhase.END -> {
        if (activeDragStroke == null) {
          clearActiveDragStateOnMain()
          val msg = "Arrastre finalizado sin trazo activo"
          onDispatchErrorChanged(msg)
          onOutcome?.invoke(
            ActionDispatchOutcome(
              action = DeviceAction.TOUCH_SWIPE_LEFT,
              state = ActionLifecycleState.REJECTED,
              errorMessage = msg,
            )
          )
          return false
        }
        dragHandLastPx = handPx
        val (touchPx, touchPy) =
          WandDragPhysics.resolveScreenSwitchTouchPoint(
            startPx = dragStartPx,
            handPx = handPx,
            handPy = handPy,
            handStartPx = dragHandStartPx,
            boundsLeft = safeBounds.left.toFloat(),
            boundsTop = safeBounds.top.toFloat(),
            boundsRight = safeBounds.right.toFloat(),
            boundsBottom = safeBounds.bottom.toFloat(),
          )
        pendingDragPx = touchPx
        pendingDragPy = touchPy
        hasPendingDragTarget = true
        pendingDragEnd = true
        pendingDragEndOutcome = onOutcome
        if (!dragInFlight) {
          return flushPendingDragSegmentOnMain()
        }
        return true
      }
    }
  }

  private fun flushPendingDragSegmentOnMain(forceKeepalive: Boolean = false): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
      val endOutcome = pendingDragEndOutcome
      clearActiveDragStateOnMain()
      endOutcome?.invoke(
        ActionDispatchOutcome(
          action = DeviceAction.TOUCH_SWIPE_LEFT,
          state = ActionLifecycleState.REJECTED,
          errorMessage = "Arrastre continuo requiere Android 8.0+",
        )
      )
      return false
    }
    mainHandler.removeCallbacks(dragKeepaliveRunnable)
    val currentStroke = activeDragStroke ?: run {
      val endOutcome = pendingDragEndOutcome
      clearActiveDragStateOnMain()
      endOutcome?.invoke(
        ActionDispatchOutcome(
          action = DeviceAction.TOUCH_SWIPE_LEFT,
          state = ActionLifecycleState.REJECTED,
          errorMessage = "Arrastre interrumpido",
        )
      )
      return false
    }
    val ending = pendingDragEnd
    val endOutcomeCallback = if (ending) pendingDragEndOutcome else null
    if (!ending && !hasPendingDragTarget && !forceKeepalive) {
      scheduleDragKeepaliveOnMain()
      return true
    }

    val targetPx = if (hasPendingDragTarget) pendingDragPx else dragLastPx
    val targetPy = if (hasPendingDragTarget) pendingDragPy else dragLastPy
    hasPendingDragTarget = false

    val nowMs = SystemClock.uptimeMillis()
    val dist = hypot(targetPx - dragLastPx, targetPy - dragLastPy)
    if (!ending && dist < 1.5f) {
      val needsKeepalive = forceKeepalive || nowMs - dragLastStrokeSentMs >= WandDragPhysics.KEEPALIVE_INTERVAL_MS
      if (!needsKeepalive) {
        scheduleDragKeepaliveOnMain(nowMs)
        return true
      }
    }

    if (dist >= 1.5f) {
      val dtMs = (nowMs - dragLastMoveMs).coerceAtLeast(1L)
      val (nvx, nvy) =
        WandDragPhysics.updateDragVelocity(
          prevVx = dragVxPxPerSec,
          prevVy = dragVyPxPerSec,
          dx = targetPx - dragLastPx,
          dy = targetPy - dragLastPy,
          dtMs = dtMs,
        )
      dragVxPxPerSec = nvx
      dragVyPxPerSec = nvy
      dragLastMoveMs = nowMs
      val totalDx = targetPx - dragStartPx
      if (
        nvx * totalDx > 0f &&
          (nowMs - dragPeakVxAtMs > 240L ||
            dragPeakVxPxPerSec * nvx <= 0f ||
            abs(nvx) >= abs(dragPeakVxPxPerSec))
      ) {
        dragPeakVxPxPerSec = nvx
        dragPeakVxAtMs = nowMs
      }
    }

    val intendedDx = -(dragHandLastPx - dragHandStartPx)
    val dirReference =
      if (abs(intendedDx) > abs(targetPx - dragStartPx)) intendedDx else (targetPx - dragStartPx)

    val endPlan =
      if (ending) {
        val rawBounds = screenBoundsProvider()
        val safeBounds = safeInteractiveBoundsProvider(rawBounds)
        val (dvx, dvy) =
          WandDragPhysics.decayVelocity(
            vx = dragVxPxPerSec,
            vy = dragVyPxPerSec,
            idleMs = (nowMs - dragLastMoveMs).coerceAtLeast(0L),
          )
        val alignedPeakVx =
          if (
            nowMs - dragPeakVxAtMs <= 260L &&
              dragPeakVxPxPerSec * dirReference > 0f
          ) {
            dragPeakVxPxPerSec
          } else {
            0f
          }
        WandDragPhysics.planDragEndStroke(
          startPx = dragStartPx,
          startPy = dragStartPy,
          endPx = targetPx,
          endPy = targetPy,
          vxPxPerSec = dvx,
          vyPxPerSec = dvy,
          boundsLeft = safeBounds.left.toFloat(),
          boundsTop = safeBounds.top.toFloat(),
          boundsRight = safeBounds.right.toFloat(),
          boundsBottom = safeBounds.bottom.toFloat(),
          peakAlignedVxPxPerSec = alignedPeakVx,
          intendedDxPx = intendedDx,
        )
      } else {
        null
      }

    val completionDir =
      if (dirReference < 0f) SwipeDirection.RIGHT_TO_LEFT
      else SwipeDirection.LEFT_TO_RIGHT
    val completionSwipe =
      if (endPlan != null && endPlan.needsSwipeCompletion) completionDir else null
    val completionTargetPy = endPlan?.targetPy ?: targetPy
    val snapHasHorizontalSwitch =
      endPlan != null && (endPlan.hasFlingTail || endPlan.needsSwipeCompletion)

    val path =
      Path().apply {
        moveTo(dragLastPx, dragLastPy)
        if (dist >= 0.5f) {
          lineTo(targetPx, targetPy)
        }
        if (endPlan != null && endPlan.hasFlingTail) {
          val tailDist = hypot(endPlan.targetPx - targetPx, endPlan.targetPy - targetPy)
          if (tailDist >= 1f) {
            lineTo(endPlan.targetPx, endPlan.targetPy)
          }
        }
      }
    val finalPx = endPlan?.targetPx ?: targetPx
    val finalPy = endPlan?.targetPy ?: targetPy
    dragLastPx = finalPx
    dragLastPy = finalPy

    val generation = dragGeneration
    val segmentDurationMs = endPlan?.durationMs ?: WandDragPhysics.SEGMENT_DURATION_MS
    val nextStroke =
      runCatching { currentStroke.continueStroke(path, 0L, segmentDurationMs, !ending) }.getOrNull()
    if (nextStroke == null) {
      clearActiveDragStateOnMain()
      if (ending && snapHasHorizontalSwitch) {
        return dispatchSwipe(
          direction = completionDir,
          durationMs = WandDragPhysics.COMPLETION_SWIPE_DURATION_MS,
          targetPy = completionTargetPy,
          action = DeviceAction.TOUCH_SWIPE_LEFT,
          onOutcome = endOutcomeCallback,
        )
      }
      if (ending) {
        val msg = "No se pudo continuar el trazo de arrastre"
        onDispatchErrorChanged(msg)
        endOutcomeCallback?.invoke(
          ActionDispatchOutcome(
            action = DeviceAction.TOUCH_SWIPE_LEFT,
            state = ActionLifecycleState.REJECTED,
            errorMessage = msg,
          )
        )
      }
      return false
    }
    activeDragStroke = if (ending) null else nextStroke
    pendingDragEnd = false
    if (ending) {
      pendingDragEndOutcome = null
    }
    dragInFlight = !ending
    dragLastStrokeSentMs = nowMs
    val gesture = GestureDescription.Builder().addStroke(nextStroke).build()
    val ok =
      runCatching {
          dispatchGestureDelegate(
            gesture,
            if (ending) {
              buildGestureCallback(
                action = DeviceAction.TOUCH_SWIPE_LEFT,
                completionSwipe = completionSwipe,
                completionTargetPy = completionTargetPy,
                cancelFallbackSwipe = if (snapHasHorizontalSwitch) completionDir else null,
                expectedDragGeneration = generation,
                onOutcome = endOutcomeCallback,
              )
            } else {
              buildDragGestureCallback(generation)
            },
            mainHandler,
          )
        }
        .getOrDefault(false)
    if (!ok) {
      clearActiveDragStateOnMain()
      if (ending && snapHasHorizontalSwitch) {
        return dispatchSwipe(
          direction = completionDir,
          durationMs = WandDragPhysics.COMPLETION_SWIPE_DURATION_MS,
          targetPy = completionTargetPy,
          action = DeviceAction.TOUCH_SWIPE_LEFT,
          onOutcome = endOutcomeCallback,
        )
      }
      if (ending) {
        val msg = "Cierre de arrastre rechazado por el sistema"
        onDispatchErrorChanged(msg)
        endOutcomeCallback?.invoke(
          ActionDispatchOutcome(
            action = DeviceAction.TOUCH_SWIPE_LEFT,
            state = ActionLifecycleState.REJECTED,
            errorMessage = msg,
          )
        )
      }
    } else if (ending) {
      dragStartPx = 0f
      dragStartPy = 0f
      dragHandStartPx = 0f
      dragHandLastPx = 0f
      dragVxPxPerSec = 0f
      dragVyPxPerSec = 0f
      dragPeakVxPxPerSec = 0f
      dragPeakVxAtMs = 0L
      dragLastMoveMs = 0L
      endOutcomeCallback?.invoke(
        ActionDispatchOutcome(
          action = DeviceAction.TOUCH_SWIPE_LEFT,
          state = ActionLifecycleState.ACCEPTED,
        )
      )
    }
    return ok
  }

  private fun buildDragGestureCallback(generation: Long): AccessibilityService.GestureResultCallback =
    object : AccessibilityService.GestureResultCallback() {
      override fun onCompleted(gestureDescription: GestureDescription?) {
        if (generation != dragGeneration) return
        dragInFlight = false
        if (activeDragStroke != null) {
          if (hasPendingDragTarget || pendingDragEnd) {
            flushPendingDragSegmentOnMain()
          } else {
            scheduleDragKeepaliveOnMain()
          }
        }
      }

      override fun onCancelled(gestureDescription: GestureDescription?) {
        if (generation != dragGeneration) return
        val rawBounds = screenBoundsProvider()
        val safeBounds = safeInteractiveBoundsProvider(rawBounds)
        val endX = if (hasPendingDragTarget) pendingDragPx else dragLastPx
        val endY = if (hasPendingDragTarget) pendingDragPy else dragLastPy
        val hadActiveDrag = activeDragStroke != null && dragStartPx > 0f
        val intendedCancelDx = -(dragHandLastPx - dragHandStartPx)
        val cancelTotalDx =
          if (abs(intendedCancelDx) > abs(endX - dragStartPx)) intendedCancelDx else (endX - dragStartPx)
        val cancelPlan =
          if (hadActiveDrag) {
            val alignedPeakVx =
              if (dragPeakVxPxPerSec * cancelTotalDx > 0f) dragPeakVxPxPerSec else 0f
            WandDragPhysics.planDragEndStroke(
              startPx = dragStartPx,
              startPy = dragStartPy,
              endPx = endX,
              endPy = endY,
              vxPxPerSec = dragVxPxPerSec,
              vyPxPerSec = dragVyPxPerSec,
              boundsLeft = safeBounds.left.toFloat(),
              boundsTop = safeBounds.top.toFloat(),
              boundsRight = safeBounds.right.toFloat(),
              boundsBottom = safeBounds.bottom.toFloat(),
              peakAlignedVxPxPerSec = alignedPeakVx,
              intendedDxPx = intendedCancelDx,
            )
          } else {
            null
          }
        val shouldCompleteOnCancel =
          cancelPlan != null && (cancelPlan.hasFlingTail || cancelPlan.needsSwipeCompletion)
        val fallbackDir =
          if (cancelTotalDx < 0f) SwipeDirection.RIGHT_TO_LEFT else SwipeDirection.LEFT_TO_RIGHT
        val endOutcome = pendingDragEndOutcome
        clearActiveDragStateOnMain()
        val postClearGen = dragGeneration
        if (shouldCompleteOnCancel && cancelPlan != null) {
          mainHandler.post {
            if (!isConnectedHost() || dragGeneration != postClearGen) return@post
            dispatchSwipe(
              direction = fallbackDir,
              durationMs = WandDragPhysics.COMPLETION_SWIPE_DURATION_MS,
              targetPy = cancelPlan.targetPy,
              action = DeviceAction.TOUCH_SWIPE_LEFT,
              onOutcome = endOutcome,
            )
          }
        } else {
          val msg = "Arrastre cancelado por el sistema o pantalla bloqueada"
          onDispatchErrorChanged(msg)
          endOutcome?.invoke(
            ActionDispatchOutcome(
              action = DeviceAction.TOUCH_SWIPE_LEFT,
              state = ActionLifecycleState.CANCELLED,
              errorMessage = msg,
            )
          )
        }
      }
    }

  private fun buildGestureCallback(
    action: DeviceAction,
    completionSwipe: SwipeDirection? = null,
    completionTargetPy: Float? = null,
    cancelFallbackSwipe: SwipeDirection? = null,
    expectedDragGeneration: Long? = null,
    onOutcome: ((ActionDispatchOutcome) -> Unit)? = null,
  ): AccessibilityService.GestureResultCallback =
    object : AccessibilityService.GestureResultCallback() {
      override fun onCompleted(gestureDescription: GestureDescription?) {
        onDispatchErrorChanged(null)
        if (completionSwipe != null) {
          mainHandler.post {
            if (!isConnectedHost()) return@post
            if (expectedDragGeneration != null && dragGeneration != expectedDragGeneration) return@post
            dispatchSwipe(
              direction = completionSwipe,
              durationMs = WandDragPhysics.COMPLETION_SWIPE_DURATION_MS,
              targetPy = completionTargetPy,
              action = action,
              onOutcome = onOutcome,
            )
          }
        } else {
          onOutcome?.invoke(
            ActionDispatchOutcome(
              action = action,
              state = ActionLifecycleState.COMPLETED,
            )
          )
        }
      }

      override fun onCancelled(gestureDescription: GestureDescription?) {
        val interactive = runCatching { isInteractiveHost() }.getOrDefault(true)
        if (cancelFallbackSwipe != null && interactive && isConnectedHost()) {
          mainHandler.post {
            if (!isConnectedHost()) return@post
            if (expectedDragGeneration != null && dragGeneration != expectedDragGeneration) return@post
            dispatchSwipe(
              direction = cancelFallbackSwipe,
              durationMs = WandDragPhysics.COMPLETION_SWIPE_DURATION_MS,
              targetPy = completionTargetPy,
              action = action,
              onOutcome = onOutcome,
            )
          }
          return
        }
        val msg = "Gesto táctil cancelado por el sistema o pantalla bloqueada"
        onDispatchErrorChanged(msg)
        Log.w(TAG, "dispatchGesture cancelled by system for $action")
        onOutcome?.invoke(
          ActionDispatchOutcome(
            action = action,
            state = ActionLifecycleState.CANCELLED,
            errorMessage = msg,
          )
        )
      }
    }

  private fun dispatchSwipe(
    direction: SwipeDirection,
    durationMs: Long = 280L,
    targetPy: Float? = null,
    action: DeviceAction = DeviceAction.TOUCH_SWIPE_LEFT,
    onOutcome: ((ActionDispatchOutcome) -> Unit)? = null,
  ): Boolean {
    val bounds = screenBoundsProvider()
    val safeBounds = safeInteractiveBoundsProvider(bounds)
    val safeW = safeBounds.width().toFloat().coerceAtLeast(240f)
    val safeH = safeBounds.height().toFloat().coerceAtLeast(240f)
    val cx = safeBounds.left + safeW * 0.5f
    val cy =
      if (targetPy != null && targetPy.isFinite()) {
        targetPy.coerceIn(safeBounds.top + safeH * 0.08f, safeBounds.bottom - safeH * 0.08f)
      } else {
        safeBounds.top + safeH * 0.5f
      }

    val path = Path()
    when (direction) {
      SwipeDirection.UP_TO_SCROLL_DOWN -> {
        path.moveTo(cx, safeBounds.top + safeH * 0.74f)
        path.lineTo(cx, safeBounds.top + safeH * 0.26f)
      }
      SwipeDirection.DOWN_TO_SCROLL_UP -> {
        path.moveTo(cx, safeBounds.top + safeH * 0.28f)
        path.lineTo(cx, safeBounds.top + safeH * 0.76f)
      }
      SwipeDirection.RIGHT_TO_LEFT -> {
        path.moveTo(safeBounds.left + safeW * 0.80f, cy)
        path.lineTo(safeBounds.left + safeW * 0.20f, cy)
      }
      SwipeDirection.LEFT_TO_RIGHT -> {
        path.moveTo(safeBounds.left + safeW * 0.20f, cy)
        path.lineTo(safeBounds.left + safeW * 0.80f, cy)
      }
    }

    val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
    val gesture = GestureDescription.Builder().addStroke(stroke).build()
    val accepted =
      runCatching {
          dispatchGestureDelegate(
            gesture,
            buildGestureCallback(action = action, onOutcome = onOutcome),
            mainHandler,
          )
        }
        .getOrDefault(false)
    if (accepted) {
      onOutcome?.invoke(ActionDispatchOutcome(action = action, state = ActionLifecycleState.ACCEPTED))
    } else {
      val msg = "Gesto táctil rechazado por el sistema"
      onDispatchErrorChanged(msg)
      onOutcome?.invoke(
        ActionDispatchOutcome(
          action = action,
          state = ActionLifecycleState.REJECTED,
          errorMessage = msg,
        )
      )
    }
    return accepted
  }

  private fun dispatchCenterTap(
    action: DeviceAction,
    onOutcome: ((ActionDispatchOutcome) -> Unit)? = null,
  ): Boolean {
    val bounds = screenBoundsProvider()
    val cx = bounds.left + bounds.width().toFloat().coerceAtLeast(320f) * 0.5f
    val cy = bounds.top + bounds.height().toFloat().coerceAtLeast(480f) * 0.5f
    val path = Path().apply { moveTo(cx, cy) }
    val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
    val gesture = GestureDescription.Builder().addStroke(stroke).build()
    val accepted =
      runCatching {
          dispatchGestureDelegate(
            gesture,
            buildGestureCallback(action = action, onOutcome = onOutcome),
            mainHandler,
          )
        }
        .getOrDefault(false)
    if (accepted) {
      onOutcome?.invoke(ActionDispatchOutcome(action = action, state = ActionLifecycleState.ACCEPTED))
    } else {
      val msg = "Toque central rechazado por el sistema"
      onDispatchErrorChanged(msg)
      onOutcome?.invoke(
        ActionDispatchOutcome(
          action = action,
          state = ActionLifecycleState.REJECTED,
          errorMessage = msg,
        )
      )
    }
    return accepted
  }
}
