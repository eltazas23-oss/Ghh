package com.aistudio.gestocam.vnxrkq

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.aistudio.gestocam.vnxrkq.service.DetectorCoordinator
import com.aistudio.gestocam.vnxrkq.service.DetectorSessionState
import com.aistudio.gestocam.vnxrkq.service.GestureDetectorService
import com.aistudio.gestocam.vnxrkq.ui.MainViewModel
import com.aistudio.gestocam.vnxrkq.ui.screens.DetectorScreen
import com.aistudio.gestocam.vnxrkq.ui.theme.GestoCamTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : ComponentActivity() {
  companion object {
    const val ACTION_START_FROM_TILE = "com.aistudio.gestocam.vnxrkq.action.START_FROM_TILE"
  }

  private var pendingTileStart by mutableStateOf(false)
  private var awaitingTileServiceMoveBack by mutableStateOf(false)
  private var tileStartJob: Job? = null

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    queueTileStartIfNeeded(intent)
    enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK),
      navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK),
    )
    setContent {
      GestoCamTheme(darkTheme = true) {
        GestoCamApp(suppressAutoStart = pendingTileStart || awaitingTileServiceMoveBack)
      }
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    queueTileStartIfNeeded(intent)
  }

  override fun onResume() {
    super.onResume()
    if (pendingTileStart) {
      pendingTileStart = false
      intent?.action = null
      val hasCam =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
          PackageManager.PERMISSION_GRANTED
      if (hasCam) {
        DetectorCoordinator.setUserStoppedDetector(false)
        DetectorCoordinator.reportCameraError(null)
        if (GestureDetectorService.start(this)) {
          awaitingTileServiceMoveBack = true
          tileStartJob?.cancel()
          tileStartJob =
            lifecycleScope.launch {
              val startMs = SystemClock.elapsedRealtime()
              val started =
                withTimeoutOrNull(9000L) {
                  coroutineScope {
                    val outcomeDeferred = async {
                      val terminal =
                        DetectorCoordinator.sessionState.first { st ->
                          ((st is DetectorSessionState.Active || st is DetectorSessionState.ScreenSleep) &&
                            DetectorCoordinator.isBackgroundServiceRunning.value) ||
                            st is DetectorSessionState.Error
                        }
                      terminal !is DetectorSessionState.Error
                    }
                    val nonYieldTimeoutDeferred = async {
                      delay(4500L)
                      while (
                        (DetectorCoordinator.sessionState.value is DetectorSessionState.Yielded ||
                          DetectorCoordinator.sessionState.value is DetectorSessionState.Binding) &&
                          SystemClock.elapsedRealtime() - startMs < 8800L
                      ) {
                        delay(250L)
                      }
                      val curState = DetectorCoordinator.sessionState.value
                      (curState is DetectorSessionState.Active ||
                        curState is DetectorSessionState.ScreenSleep) &&
                        DetectorCoordinator.isBackgroundServiceRunning.value
                    }
                    try {
                      select<Boolean> {
                        outcomeDeferred.onAwait { it }
                        nonYieldTimeoutDeferred.onAwait { it }
                      }
                    } finally {
                      outcomeDeferred.cancel()
                      nonYieldTimeoutDeferred.cancel()
                    }
                  }
                } == true
              if (started && !isFinishing) {
                val moved = moveTaskToBack(true)
                if (!moved) {
                  awaitingTileServiceMoveBack = false
                  DetectorCoordinator.setSuppressForegroundRebind(false)
                }
              } else {
                awaitingTileServiceMoveBack = false
                DetectorCoordinator.setSuppressForegroundRebind(false)
                GestureDetectorService.stop(this@MainActivity)
                DetectorCoordinator.setBackgroundServiceRunning(false)
                DetectorCoordinator.setUserStoppedDetector(true)
                if (DetectorCoordinator.cameraError.value == null) {
                  DetectorCoordinator.reportCameraError(getString(R.string.error_bg_camera_start))
                }
              }
            }
        } else {
          awaitingTileServiceMoveBack = false
          DetectorCoordinator.setSuppressForegroundRebind(false)
          DetectorCoordinator.setUserStoppedDetector(true)
          DetectorCoordinator.setBackgroundServiceRunning(false)
          DetectorCoordinator.reportCameraError(getString(R.string.error_bg_camera_start))
        }
      } else {
        awaitingTileServiceMoveBack = false
        DetectorCoordinator.setSuppressForegroundRebind(false)
      }
    }
  }

  override fun onStop() {
    super.onStop()
    awaitingTileServiceMoveBack = false
    DetectorCoordinator.setSuppressForegroundRebind(false)
  }

  override fun onDestroy() {
    tileStartJob?.cancel()
    tileStartJob = null
    if (isFinishing && !isChangingConfigurations) {
      DetectorCoordinator.setSuppressForegroundRebind(false)
      DetectorCoordinator.shutdownIfNoServiceRunning(applicationContext)
    }
    super.onDestroy()
  }

  private fun queueTileStartIfNeeded(intent: Intent?) {
    if (intent?.action == ACTION_START_FROM_TILE) {
      pendingTileStart = true
      awaitingTileServiceMoveBack = true
      DetectorCoordinator.setSuppressForegroundRebind(true)
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GestoCamApp(
  suppressAutoStart: Boolean = false,
  viewModel: MainViewModel = viewModel(),
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val activityLifecycleOwner = (context as? androidx.lifecycle.LifecycleOwner) ?: lifecycleOwner
  val latestUiState by rememberUpdatedState(uiState)

  DisposableEffect(lifecycleOwner) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_RESUME) {
        viewModel.refreshAccessibilityStatus()
        val hasCam =
          ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasCam && (latestUiState.isBackgroundRunning || latestUiState.isDetectorActive)) {
          viewModel.stopForegroundDetector(activityLifecycleOwner)
        }
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
  }

  BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
    val isWideLayout = maxWidth >= 720.dp

    Scaffold(
      modifier = Modifier.fillMaxSize(),
      contentWindowInsets = WindowInsets.safeDrawing,
      containerColor = MaterialTheme.colorScheme.background,
      topBar = {
        CenterAlignedTopAppBar(
          title = { Text(text = "GestoCam", style = MaterialTheme.typography.titleLarge) },
          colors =
            TopAppBarDefaults.centerAlignedTopAppBarColors(
              containerColor = MaterialTheme.colorScheme.background,
              titleContentColor = MaterialTheme.colorScheme.onBackground,
            ),
        )
      },
    ) { innerPadding ->
      DetectorScreen(
        uiState = uiState,
        isWideLayout = isWideLayout,
        suppressAutoStart = suppressAutoStart,
        onStartDetector = viewModel::startForegroundDetector,
        onAutoStartDetector = { owner ->
          viewModel.startForegroundDetector(owner, isAutoStart = true)
        },
        onStopDetector = viewModel::stopForegroundDetector,
        onToggleSoftPause = viewModel::toggleSoftPause,
        onToggleBackground = viewModel::toggleBackgroundService,
        onDownloadHandModel = { viewModel.downloadHandModel(bypassWifiOnly = false) },
        onForceDownloadOverCellular = { viewModel.downloadHandModel(bypassWifiOnly = true) },
        onCancelDownloadHandModel = viewModel::cancelHandModelDownload,
        onToggleWifiOnlyModelDownload = viewModel::setWifiOnlyModelDownload,
        onChangeWandMode = viewModel::setWandPointerMode,
        modifier = Modifier.fillMaxSize().padding(innerPadding),
      )
    }

    // Fallback in-app wand cursor preview in full window coordinates (aligns 1:1 with touch injection)
    val localCursorPos = uiState.telemetry.pointerPosition
    if (
      !uiState.isAccessibilityEnabled &&
        uiState.isDetectorActive &&
        !uiState.telemetry.isUserSoftPaused &&
        localCursorPos != null
    ) {
      val clickLocked = uiState.telemetry.isWandClickLocked
      val isDragging = uiState.telemetry.isPointerDragging
      val actionProgress = uiState.telemetry.wandActionProgress
      Canvas(modifier = Modifier.fillMaxSize()) {
        val cx = localCursorPos.x.coerceIn(0f, 1f) * size.width
        val cy = localCursorPos.y.coerceIn(0f, 1f) * size.height
        val radius =
          (if (isDragging) 14.5.dp else if (clickLocked) 15.dp else 17.dp).toPx()
        val ringColor =
          when {
            isDragging -> Color(0xFFFFB340)
            clickLocked -> Color(0xFF30D158)
            else -> Color(0xFFF5F5F7)
          }
        drawCircle(
          color = ringColor.copy(alpha = 0.2f),
          radius = radius + 5.dp.toPx(),
          center = Offset(cx, cy),
        )
        drawCircle(
          color = Color(0x99000000),
          radius = radius,
          center = Offset(cx, cy),
          style = Stroke(width = 4.5.dp.toPx()),
        )
        drawCircle(
          color = ringColor,
          radius = radius,
          center = Offset(cx, cy),
          style = Stroke(width = 2.4.dp.toPx()),
        )
        if (actionProgress > 0.04f && !isDragging) {
          val arcR = radius + 4.dp.toPx()
          drawArc(
            color = Color(0xFF30D158),
            startAngle = -90f,
            sweepAngle = 360f * actionProgress.coerceIn(0f, 1f),
            useCenter = false,
            topLeft = Offset(cx - arcR, cy - arcR),
            size = Size(arcR * 2f, arcR * 2f),
            style = Stroke(width = 3.2.dp.toPx(), cap = StrokeCap.Round),
          )
        }
        drawCircle(
          color = if (isDragging || clickLocked) ringColor else Color(0xFFF5F5F7),
          radius = 4.2.dp.toPx(),
          center = Offset(cx, cy),
        )
      }
    }
  }
}
