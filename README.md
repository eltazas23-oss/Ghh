# GestoCam

**GestoCam** es una aplicación multiplataforma de control por visión artificial sin contacto (**Android nativo con Kotlin + Jetpack Compose + MediaPipe + AccessibilityService** y **Web SPA con React 19 + TypeScript + Web Worker MediaPipe**). Permite controlar el dispositivo o la interfaz web mediante la cámara frontal en tiempo real, con interfaz LiquidGlass y paridad matemática verificada entre plataformas.

---

## Arquitectura general

### 1. Android nativo (`/app`)
- **UI y tema (`ui/`)**: Jetpack Compose con sistema visual LiquidGlass (`LiquidGlassComponents.kt`, `DetectorScreen.kt`, `DetectorSheets.kt`, `ui/screens/sheets/*`, `CameraHudView.kt`).
- **Visión artificial (`vision/`)**:
  - `MediaPipeHandEngine.kt`: inferencia de 21 landmarks de mano (`VIDEO` / `IMAGE`), soporte dinámico de 1 o 2 manos (`setNumHands`).
  - `HybridGestureAnalyzer.kt`: análisis en tiempo real con recorte ROI por filtro de Kalman (`KalmanRoiTracker.kt`), muestreo de luminancia YUV (`YuvLuminanceSampler.kt`), compensación por baja luz (`LowLightController.kt`) y fusión de sensores (`SensorFusionMonitor.kt`).
  - `HandLandmarkerClassifier.kt`: clasificación geométrica de poses estáticas, separación/proximidad de 2 dedos y modo puntero índice.
  - `HandInteractionProcessor.kt`, `PoseDwellTracker.kt`, `GestureKinematicsFsm.kt`, `WandPointerFsm.kt` y `OneEuroFilter.kt`: suavizado adaptativo 1€ Filter, antirrebote en transiciones, aislamiento estricto del puntero y ciclo bimanual opcional.
  - `HandModelManager.kt` y `TaskArchiveValidator.kt`: descarga segura con validación de archivo `.task`, reanudación automática en Wi-Fi (`WaitingWifi` / política `wifiOnlyModelDownload`) y respaldo en caché local.
- **Servicios y ciclo de vida (`service/`)**:
  - `DetectorCoordinator.kt` + `CameraBindingHelper.kt` + `DetectorCameraStatePolicy.kt` + `CameraAvailabilityMonitor.kt`: coordinación CameraX, transición fluida entre primer y segundo plano y recuperación automática cuando otra app ocupa la cámara.
  - `GestureDetectorService.kt` y `GestureTileService.kt`: servicio en primer plano (`camera`) y Tile de Ajustes Rápidos.
  - `GestureControlAccessibilityService.kt`, `AccessibilityGestureDispatcher.kt`, `DisplayBoundsCalculator.kt` y `DeviceActionExecutor.kt`: ejecución trazable de gestos globales, clics y arrastres del puntero con seguimiento explícito del ciclo de vida (`ActionLifecycleState` / `ActionDispatchOutcome`) y cálculo preciso de bounds de pantalla.

### 2. Web SPA (`/src`)
- **Controlador e inferencia off-thread (`vision/`, `hooks/`)**:
  - `handLandmarker.worker.ts` y `workerHandLandmarkerClient.ts`: inferencia de MediaPipe Tasks Vision ejecutada en Web Worker con wrapper ESM y fallback transparente al hilo principal en entornos sin soporte.
  - `handResultPostProcessor.ts` y `handPoseAnalyzer.ts`: post-procesamiento geométrico y cinemático compartido.
  - `gestureKinematics.ts`, `wandPointerFsm.ts`, `handInteractionProcessor.ts` y `oneEuroFilter.ts`: máquina de estados equivalente al motor Kotlin.
- **Ejecución y persistencia (`control/`, `data/`)**:
  - `webActionExecutor.ts` y `backgroundMode.ts`: navegación, desplazamiento, clic/arrastre del cursor y modo ventana flotante (Document Picture-in-Picture / fallback).
  - `webPreferences.ts`: persistencia local validada de configuración.
- **Interfaz modular (`screens/`, `components/sheets/`)**:
  - `DetectorScreen.tsx` + `CameraActionButtonsRow.tsx`, `ControlsSheetContent.tsx`, `GuideSheetContent.tsx` y `AuthorizationSheetContent.tsx`.

### 3. Paridad multiplataforma (`/shared`)
- `shared/vision-golden-vectors.json` (versión 2) define vectores de prueba compartidos ejecutados tanto por `DetectorKinematicsTest.kt` (Kotlin/JUnit) como por `src/vision/vision.test.ts` (TypeScript/`node:test`), verificando:
  - Filtros `OneEuroFilter`.
  - Clasificación de poses (`PEACE_V`, `THREE_FINGERS`, `FIST_GRAB`, índice extendido).
  - Secuencias cinemáticas de barrido (`SWIPE_RIGHT`, `SWIPE_LEFT`), aislamiento del modo puntero (`AUTO_WAND` / `ALWAYS_ON`) y orden de eventos (`onWandDrag` antes que `onWandClick`).

---

## Gestos y modos de control (Plan A)

| Gesto | Acción por defecto |
| --- | --- |
| **Deslizar derecha** (2 dedos juntos) | Pasar página |
| **Deslizar izquierda** (2 dedos juntos) | Atrás |
| **2 dedos en V** (mantener breve) | Inicio |
| **3 dedos arriba** (mantener breve) | Apps recientes |
| **Puño cerrado** (mantener breve) | Reproducir / Pausar |
| **Palma abierta** | Reposo seguro (o arrastre/scroll cuando el puntero está activo) |

### Modos de puntero con el índice
- **Automático (`AUTO_WAND`)**: usa los 5 gestos y activa el puntero al apuntar con el índice.
- **Solo puntero (`ALWAYS_ON`)**: mantiene activo el puntero mientras detecta la mano y pausa los gestos rápidos.
- **Solo gestos (`OFF`)**: desactiva el puntero y deja activos únicamente los 5 gestos.

---

## Comandos de desarrollo, pruebas y compilación

### Web
```bash
npm install
npm run dev        # Servidor local en http://localhost:3000
npm run lint       # Verificación de tipos TypeScript (tsc --noEmit)
npm test           # Suite de pruebas unitarias, Worker y golden vectors
npm run build      # Compilación de producción en dist/
```

### Android
```bash
chmod +x gradlew
./gradlew testDebugUnitTest   # Pruebas unitarias y Robolectric
./gradlew lintDebug           # Análisis estático Android Lint
./gradlew assembleDebug       # Compilación APK Debug
```

---

## Integración continua y publicación

- **CI (`.github/workflows/ci.yml`)**: ejecuta automáticamente en cada push/PR el pipeline Web (`npm run lint`, `npm test`, `npm run build`) y Android (`./gradlew testDebugUnitTest`, `./gradlew lintDebug`).
- **Versionado**: sincronizado en `1.1.0` (`package.json` y `app/build.gradle.kts` con `versionCode = 2`).
- **Privacidad y permisos en Android**: cámara en primer plano (`FOREGROUND_SERVICE_CAMERA`), accesibilidad opcional explicada en el flujo de autorización y descarga verificada del modelo `hand_landmarker.task` con política opcional **Solo con Wi-Fi**.
