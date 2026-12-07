import { HandLandmarker, type HandLandmarkerResult } from '@mediapipe/tasks-vision';
import {
  HandResultPostProcessor,
  type ProcessedHandFrameOutput,
} from './handResultPostProcessor';
import {
  isValidWasmBinary,
  looksLikeWasmLoaderJs,
  readCachedWasmAssets,
  resolveWasmCandidateBases,
  toExactArrayBuffer,
  validateMediaPipeTaskBytes,
  writeCachedWasmAssets,
} from './webHandLandmarker';

export interface WorkerInitRequest {
  type: 'init';
  requestId: number;
  modelBytes: ArrayBuffer;
  wasmJsBytes?: ArrayBuffer;
  wasmBytes?: ArrayBuffer;
  origin?: string;
  numHands?: number;
}

export interface WorkerDetectRequest {
  type: 'detect';
  frameId: number;
  bitmap: ImageBitmap;
  nowMs: number;
  mirrorHorizontal: boolean;
  enableAirPush: boolean;
  frameWidth: number;
  frameHeight: number;
}

export interface WorkerResetRequest {
  type: 'reset';
}

export interface WorkerDisposeRequest {
  type: 'dispose';
}

export type HandLandmarkerWorkerRequest =
  | WorkerInitRequest
  | WorkerDetectRequest
  | WorkerResetRequest
  | WorkerDisposeRequest;

export interface WorkerInitResponse {
  type: 'init_result';
  requestId: number;
  ok: boolean;
  delegate?: 'GPU' | 'CPU';
  error?: string;
}

export interface WorkerDetectResponse {
  type: 'detect_result';
  frameId: number;
  nowMs: number;
  frameWidth: number;
  frameHeight: number;
  output: ProcessedHandFrameOutput | null;
}

export interface WorkerStatusResponse {
  type: 'status';
  status: 'reinitializing' | 'ready' | 'error';
  delegate?: 'GPU' | 'CPU';
  error?: string;
}

export type HandLandmarkerWorkerResponse =
  | WorkerInitResponse
  | WorkerDetectResponse
  | WorkerStatusResponse;

const MIN_WASM_BYTES = 100_000;

let handLandmarker: HandLandmarker | null = null;
let retainedModelBytes: Uint8Array | null = null;
let retainedWasmJsBytes: Uint8Array | null = null;
let retainedWasmBytes: Uint8Array | null = null;
let retainedOrigin: string | undefined;
let activeDelegate: 'GPU' | 'CPU' = 'GPU';
let forceCpuDelegate = false;
let numHandsConfig = 1;
let lastVideoTimestampMs = 0;
let consecutiveDetectErrors = 0;
let isDisposed = false;
let workerInitGen = 0;
let isReinitializingFallback = false;
let initChain: Promise<void> = Promise.resolve();
const postProcessor = new HandResultPostProcessor();

async function fetchBytesResilient(
  url: string,
  validate: (bytes: Uint8Array) => boolean,
): Promise<Uint8Array | null> {
  const isRemoteCdn = url.startsWith('https://') || url.startsWith('http://');
  const credentialModes: RequestCredentials[] = isRemoteCdn
    ? ['omit', 'same-origin']
    : ['same-origin', 'omit'];

  for (const credentials of credentialModes) {
    for (let attempt = 0; attempt < 2; attempt++) {
      try {
        const resp = await fetch(url, { credentials });
        if (!resp.ok) continue;
        const contentType = (resp.headers.get('content-type') ?? '').toLowerCase();
        if (contentType.includes('text/html')) continue;
        const bytes = new Uint8Array(await resp.arrayBuffer());
        if (validate(bytes)) return bytes;
      } catch {
        // Retry next attempt/credential
      }
    }
  }
  return null;
}

async function resolveWorkerWasmBytes(origin?: string): Promise<{
  jsBytes: Uint8Array;
  wasmBytes: Uint8Array;
} | null> {
  let wasmBytes = retainedWasmBytes;
  let jsBytes = retainedWasmJsBytes;

  if (!jsBytes || !wasmBytes) {
    const cached = await readCachedWasmAssets();
    if (!jsBytes && cached.wasmJsBytes) jsBytes = cached.wasmJsBytes;
    if (!wasmBytes && cached.wasmBytes) wasmBytes = cached.wasmBytes;
  }

  if (jsBytes && wasmBytes) {
    // If client passed fresh WASM bytes not yet stored in Cache API, persist asynchronously
    if (retainedWasmJsBytes && retainedWasmBytes) {
      void writeCachedWasmAssets(jsBytes, wasmBytes);
    }
    return { jsBytes, wasmBytes };
  }

  const effectiveOrigin =
    origin ?? (typeof self !== 'undefined' ? self.location?.origin : undefined);
  const bases = resolveWasmCandidateBases(effectiveOrigin);

  for (const base of bases) {
    if (isDisposed) break;
    const binUrl = `${base}/vision_wasm_internal.wasm`;
    const loaderUrl = `${base}/vision_wasm_internal.js`;
    const [fetchedWasm, fetchedJs] = await Promise.all([
      wasmBytes
        ? Promise.resolve(wasmBytes)
        : fetchBytesResilient(binUrl, (b) => b.byteLength >= MIN_WASM_BYTES && isValidWasmBinary(b)),
      jsBytes
        ? Promise.resolve(jsBytes)
        : fetchBytesResilient(loaderUrl, looksLikeWasmLoaderJs),
    ]);
    if (fetchedWasm && fetchedJs) {
      wasmBytes = fetchedWasm;
      jsBytes = fetchedJs;
      await writeCachedWasmAssets(fetchedJs, fetchedWasm);
      break;
    }
  }

  if (!jsBytes || !wasmBytes) return null;
  return { jsBytes, wasmBytes };
}

async function createHandLandmarkerInWorker(
  modelBytes: Uint8Array,
  origin: string | undefined,
  numHands: number,
  generation: number,
): Promise<{ ok: boolean; delegate?: 'GPU' | 'CPU'; error?: string }> {
  if (isDisposed || generation !== workerInitGen) {
    return { ok: false, error: 'Inicialización cancelada' };
  }
  const wasmAssets = await resolveWorkerWasmBytes(origin);
  if (isDisposed || generation !== workerInitGen) {
    return { ok: false, error: 'Inicialización cancelada' };
  }
  if (!wasmAssets) {
    return { ok: false, error: 'No se pudo cargar el motor WebAssembly de visión (/wasm)' };
  }

  const jsCodeText = `${new TextDecoder('utf-8').decode(wasmAssets.jsBytes)}\nself.ModuleFactory = ModuleFactory;\nexport default ModuleFactory;\n`;
  const jsBlobUrl = URL.createObjectURL(new Blob([jsCodeText], { type: 'text/javascript' }));
  const wasmBlobUrl = URL.createObjectURL(
    new Blob([toExactArrayBuffer(wasmAssets.wasmBytes)], { type: 'application/wasm' }),
  );

  try {
    const mod = (await import(/* @vite-ignore */ jsBlobUrl)) as { default?: unknown };
    if (isDisposed || generation !== workerInitGen) {
      return { ok: false, error: 'Worker desechado' };
    }
    const workerGlobal = self as unknown as { ModuleFactory?: unknown };
    if (mod.default && !workerGlobal.ModuleFactory) {
      workerGlobal.ModuleFactory = mod.default;
    }
    if (!workerGlobal.ModuleFactory) {
      return { ok: false, error: 'No se pudo exportar ModuleFactory en Web Worker' };
    }

    const canvas = typeof OffscreenCanvas !== 'undefined' ? new OffscreenCanvas(1, 1) : undefined;
    const fileset = {
      wasmLoaderPath: '',
      wasmBinaryPath: wasmBlobUrl,
    };

    const baseOptions = {
      modelAssetBuffer: modelBytes.slice(),
    };
    lastVideoTimestampMs = 0;
    consecutiveDetectErrors = 0;

    if (!forceCpuDelegate) {
      try {
        const gpuInstance = await HandLandmarker.createFromOptions(fileset, {
          baseOptions: { ...baseOptions, delegate: 'GPU' },
          runningMode: 'VIDEO',
          numHands,
          minHandDetectionConfidence: 0.42,
          minHandPresenceConfidence: 0.4,
          minTrackingConfidence: 0.3,
          ...(canvas ? { canvas: canvas as unknown as HTMLCanvasElement } : {}),
        } as Parameters<typeof HandLandmarker.createFromOptions>[1]);
        if (isDisposed || generation !== workerInitGen) {
          gpuInstance.close();
          return { ok: false, error: 'Worker desechado' };
        }
        handLandmarker?.close();
        handLandmarker = gpuInstance;
        activeDelegate = 'GPU';
        // Cache API persists WASM; release worker heap copies once loaded
        retainedWasmJsBytes = null;
        retainedWasmBytes = null;
        return { ok: true, delegate: 'GPU' };
      } catch {
        if (isDisposed || generation !== workerInitGen) {
          return { ok: false, error: 'Worker desechado' };
        }
        forceCpuDelegate = true;
      }
    }

    const cpuGlobal = self as unknown as { ModuleFactory?: unknown };
    if (!cpuGlobal.ModuleFactory && mod.default) {
      cpuGlobal.ModuleFactory = mod.default;
    }
    const cpuInstance = await HandLandmarker.createFromOptions(fileset, {
      baseOptions: { ...baseOptions, delegate: 'CPU' },
      runningMode: 'VIDEO',
      numHands,
      minHandDetectionConfidence: 0.42,
      minHandPresenceConfidence: 0.4,
      minTrackingConfidence: 0.3,
      ...(canvas ? { canvas: canvas as unknown as HTMLCanvasElement } : {}),
    } as Parameters<typeof HandLandmarker.createFromOptions>[1]);
    if (isDisposed || generation !== workerInitGen) {
      cpuInstance.close();
      return { ok: false, error: 'Worker desechado' };
    }
    handLandmarker?.close();
    handLandmarker = cpuInstance;
    activeDelegate = 'CPU';
    // Once CPU delegate is active, no further GPU->CPU rebuild can occur
    retainedWasmJsBytes = null;
    retainedWasmBytes = null;
    retainedModelBytes = null;
    return { ok: true, delegate: 'CPU' };
  } catch (err) {
    return {
      ok: false,
      error: err instanceof Error ? err.message : 'No se pudo iniciar HandLandmarker en Worker',
    };
  } finally {
    URL.revokeObjectURL(jsBlobUrl);
    URL.revokeObjectURL(wasmBlobUrl);
  }
}

self.addEventListener('message', (event: MessageEvent<HandLandmarkerWorkerRequest>) => {
  const msg = event.data;
  if (!msg) return;

  if (msg.type === 'init') {
    isDisposed = false;
    isReinitializingFallback = false;
    const generation = ++workerInitGen;
    const modelBytes = new Uint8Array(msg.modelBytes);
    const incomingWasmJs = msg.wasmJsBytes ? new Uint8Array(msg.wasmJsBytes) : null;
    const incomingWasmBin = msg.wasmBytes ? new Uint8Array(msg.wasmBytes) : null;

    initChain = initChain.then(async () => {
      if (isDisposed || generation !== workerInitGen) {
        const cancelledRes: WorkerInitResponse = {
          type: 'init_result',
          requestId: msg.requestId,
          ok: false,
          error: 'Inicialización cancelada',
        };
        self.postMessage(cancelledRes);
        return;
      }
      if (!validateMediaPipeTaskBytes(modelBytes).valid) {
        const res: WorkerInitResponse = {
          type: 'init_result',
          requestId: msg.requestId,
          ok: false,
          error: 'El modelo recibido en Worker no es válido',
        };
        self.postMessage(res);
        return;
      }
      retainedModelBytes = modelBytes;
      retainedOrigin = msg.origin;
      if (incomingWasmJs) {
        retainedWasmJsBytes = incomingWasmJs;
      }
      if (incomingWasmBin) {
        retainedWasmBytes = incomingWasmBin;
      }
      numHandsConfig = msg.numHands ?? 1;
      const result = await createHandLandmarkerInWorker(
        modelBytes,
        retainedOrigin,
        numHandsConfig,
        generation,
      );
      const response: WorkerInitResponse = {
        type: 'init_result',
        requestId: msg.requestId,
        ok: result.ok,
        delegate: result.delegate,
        error: result.error,
      };
      self.postMessage(response);
    });
    return;
  }

  if (msg.type === 'detect') {
    const bitmap = msg.bitmap;
    let output: ProcessedHandFrameOutput | null = null;
    try {
      if (!isDisposed && handLandmarker && bitmap.width > 0 && bitmap.height > 0) {
        postProcessor.syncFrameDimensions(msg.frameWidth, msg.frameHeight);
        const rawRounded = Math.max(1, Math.round(msg.nowMs));
        const safeTimestampMs =
          rawRounded > lastVideoTimestampMs ? rawRounded : lastVideoTimestampMs + 1;
        lastVideoTimestampMs = safeTimestampMs;

        let result: HandLandmarkerResult | null = null;
        try {
          result = handLandmarker.detectForVideo(bitmap, safeTimestampMs);
          consecutiveDetectErrors = 0;
        } catch {
          consecutiveDetectErrors += 1;
          if (
            activeDelegate === 'GPU' &&
            consecutiveDetectErrors >= 2 &&
            !forceCpuDelegate &&
            !isReinitializingFallback
          ) {
            forceCpuDelegate = true;
            isReinitializingFallback = true;
            self.postMessage({
              type: 'status',
              status: 'reinitializing',
              delegate: 'CPU',
            } satisfies WorkerStatusResponse);
            handLandmarker.close();
            handLandmarker = null;
            lastVideoTimestampMs = 0;
            const fallbackModelBytes = retainedModelBytes;
            if (fallbackModelBytes) {
              const fallbackGen = ++workerInitGen;
              initChain = initChain
                .then(async () => {
                  const res = await createHandLandmarkerInWorker(
                    fallbackModelBytes,
                    retainedOrigin,
                    numHandsConfig,
                    fallbackGen,
                  );
                  if (!isDisposed && fallbackGen === workerInitGen) {
                    self.postMessage({
                      type: 'status',
                      status: res.ok ? 'ready' : 'error',
                      delegate: res.delegate,
                      error: res.error,
                    } satisfies WorkerStatusResponse);
                  }
                })
                .finally(() => {
                  if (fallbackGen === workerInitGen) {
                    isReinitializingFallback = false;
                  }
                });
            } else {
              isReinitializingFallback = false;
              self.postMessage({
                type: 'status',
                status: 'error',
                error: 'Faltan bytes del modelo para cambiar a modo CPU',
              } satisfies WorkerStatusResponse);
            }
          }
        }
        if (result) {
          output = postProcessor.process(
            result,
            msg.nowMs,
            msg.mirrorHorizontal,
            msg.enableAirPush,
          );
        }
      }
    } finally {
      bitmap.close();
    }

    const res: WorkerDetectResponse = {
      type: 'detect_result',
      frameId: msg.frameId,
      nowMs: msg.nowMs,
      frameWidth: msg.frameWidth,
      frameHeight: msg.frameHeight,
      output,
    };
    self.postMessage(res);
    return;
  }

  if (msg.type === 'reset') {
    lastVideoTimestampMs = 0;
    postProcessor.resetTransientStates();
    return;
  }

  if (msg.type === 'dispose') {
    workerInitGen += 1;
    isDisposed = true;
    isReinitializingFallback = false;
    handLandmarker?.close();
    handLandmarker = null;
    retainedModelBytes = null;
    retainedWasmJsBytes = null;
    retainedWasmBytes = null;
    retainedOrigin = undefined;
    lastVideoTimestampMs = 0;
    postProcessor.resetTransientStates();
  }
});

