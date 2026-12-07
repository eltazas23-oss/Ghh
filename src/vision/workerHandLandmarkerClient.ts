import type {
  HandLandmarkerWorkerRequest,
  HandLandmarkerWorkerResponse,
  WorkerDetectResponse,
  WorkerInitResponse,
  WorkerStatusResponse,
} from './handLandmarker.worker';

export interface WorkerPortLike {
  postMessage(message: HandLandmarkerWorkerRequest, transfer?: Transferable[]): void;
  terminate(): void;
  addEventListener(type: 'message' | 'error', listener: (ev: MessageEvent | ErrorEvent) => void): void;
  removeEventListener(type: 'message' | 'error', listener: (ev: MessageEvent | ErrorEvent) => void): void;
}

export type WorkerFactory = () => WorkerPortLike;

export function supportsOffscreenHandWorker(): boolean {
  return (
    typeof Worker !== 'undefined' &&
    typeof createImageBitmap === 'function' &&
    typeof OffscreenCanvas !== 'undefined'
  );
}

const DEFAULT_IN_FLIGHT_STALL_MS = 2500;

/**
 * Coordinates lifecycle, strict max-1 in-flight frame backpressure, monotonic timestamps,
 * stall recovery, and clean teardown for `handLandmarker.worker.ts`.
 */
export class WorkerHandLandmarkerClient {
  private worker: WorkerPortLike | null = null;
  private readonly workerFactory: WorkerFactory;
  private ready = false;
  private disposed = false;
  private nextRequestId = 1;
  private nextFrameId = 1;
  private inFlightFrameId: number | null = null;
  private inFlightStartedAtMs = 0;
  private pendingInitRequestId: number | null = null;
  private pendingInitResolve: ((ok: boolean) => void) | null = null;
  private pendingInitPromise: Promise<boolean> | null = null;
  private pendingFrameResolve: ((res: WorkerDetectResponse | null) => void) | null = null;
  private lastSubmittedTimestampMs = 0;
  private lastErrorMessage: string | null = null;
  private stallTimeoutMs: number;
  private frameListener: ((res: WorkerDetectResponse) => void) | null = null;
  private statusListener: ((status: WorkerStatusResponse) => void) | null = null;

  constructor(
    workerFactory?: WorkerFactory,
    options?: { stallTimeoutMs?: number },
  ) {
    this.workerFactory =
      workerFactory ??
      (() =>
        new Worker(new URL('./handLandmarker.worker.ts', import.meta.url), {
          type: 'module',
        }) as unknown as WorkerPortLike);
    this.stallTimeoutMs = options?.stallTimeoutMs ?? DEFAULT_IN_FLIGHT_STALL_MS;
  }

  private readonly handleMessage = (ev: MessageEvent | ErrorEvent): void => {
    if (!('data' in ev)) return;
    const msg = ev.data as HandLandmarkerWorkerResponse | undefined;
    if (!msg) return;

    if (msg.type === 'init_result') {
      const initMsg = msg as WorkerInitResponse;
      if (this.pendingInitRequestId === initMsg.requestId && this.pendingInitResolve) {
        const resolve = this.pendingInitResolve;
        this.pendingInitResolve = null;
        this.pendingInitRequestId = null;
        this.pendingInitPromise = null;
        this.ready = initMsg.ok && !this.disposed;
        this.lastErrorMessage = initMsg.ok ? null : initMsg.error ?? 'Error inicializando Worker';
        resolve(this.ready);
      }
      return;
    }

    if (msg.type === 'status') {
      const statusMsg = msg as WorkerStatusResponse;
      if (this.disposed) return;
      if (statusMsg.status === 'reinitializing') {
        this.ready = false;
      } else if (statusMsg.status === 'ready') {
        this.ready = this.worker !== null;
        this.lastErrorMessage = null;
      } else if (statusMsg.status === 'error') {
        this.ready = false;
        this.lastErrorMessage = statusMsg.error ?? 'Error reinicializando Worker de visión';
      }
      this.statusListener?.(statusMsg);
      return;
    }

    if (msg.type === 'detect_result') {
      const detectMsg = msg as WorkerDetectResponse;
      const expected = this.inFlightFrameId;
      // Reject late stale responses whose frameId was already cleared by timeout/reset
      if (expected !== null && detectMsg.frameId === expected) {
        this.inFlightFrameId = null;
        this.inFlightStartedAtMs = 0;
        const resolve = this.pendingFrameResolve;
        this.pendingFrameResolve = null;
        if (!this.disposed) {
          this.frameListener?.(detectMsg);
        }
        resolve?.(this.disposed ? null : detectMsg);
      }
    }
  };

  private readonly handleError = (ev: MessageEvent | ErrorEvent): void => {
    const message = 'message' in ev && ev.message ? ev.message : 'Error interno en Worker de visión';
    this.lastErrorMessage = message;
    this.ready = false;
    this.inFlightFrameId = null;
    this.inFlightStartedAtMs = 0;

    const initResolve = this.pendingInitResolve;
    this.pendingInitResolve = null;
    this.pendingInitRequestId = null;
    this.pendingInitPromise = null;

    const frameResolve = this.pendingFrameResolve;
    this.pendingFrameResolve = null;

    const crashedWorker = this.worker;
    this.worker = null;
    if (crashedWorker) {
      crashedWorker.removeEventListener('message', this.handleMessage);
      crashedWorker.removeEventListener('error', this.handleError);
      try {
        crashedWorker.terminate();
      } catch {
        // Ignore terminate error on crashed worker
      }
    }

    initResolve?.(false);
    frameResolve?.(null);

    if (!this.disposed) {
      this.statusListener?.({
        type: 'status',
        status: 'error',
        error: message,
      });
    }
  };

  setFrameListener(listener: ((res: WorkerDetectResponse) => void) | null): void {
    this.frameListener = listener;
  }

  setStatusListener(listener: ((status: WorkerStatusResponse) => void) | null): void {
    this.statusListener = listener;
  }

  isReady(): boolean {
    return this.ready && !this.disposed && this.worker !== null;
  }

  isInFlight(nowMs: number = performance.now()): boolean {
    if (this.inFlightFrameId === null) return false;
    if (this.inFlightStartedAtMs > 0 && nowMs - this.inFlightStartedAtMs > this.stallTimeoutMs) {
      // Recover from a stalled frame cleanly rather than deadlocking the loop forever
      const staleResolve = this.pendingFrameResolve;
      this.inFlightFrameId = null;
      this.inFlightStartedAtMs = 0;
      this.pendingFrameResolve = null;
      staleResolve?.(null);
      return false;
    }
    return true;
  }

  getLastErrorMessage(): string | null {
    return this.lastErrorMessage;
  }

  init(params: {
    modelBytes: Uint8Array;
    wasmJsBytes?: Uint8Array | null;
    wasmBytes?: Uint8Array | null;
    origin?: string;
    numHands?: number;
  }): Promise<boolean> {
    if (this.disposed) return Promise.resolve(false);
    if (this.ready && this.worker) return Promise.resolve(true);
    if (this.pendingInitPromise) return this.pendingInitPromise;

    try {
      if (!this.worker) {
        this.worker = this.workerFactory();
        this.worker.addEventListener('message', this.handleMessage);
        this.worker.addEventListener('error', this.handleError);
      }
    } catch (err) {
      this.lastErrorMessage = err instanceof Error ? err.message : 'Worker no disponible';
      this.ready = false;
      return Promise.resolve(false);
    }

    const requestId = this.nextRequestId++;
    this.pendingInitRequestId = requestId;

    const modelCopy = params.modelBytes.slice().buffer;
    const wasmJsCopy = params.wasmJsBytes ? params.wasmJsBytes.slice().buffer : undefined;
    const wasmCopy = params.wasmBytes ? params.wasmBytes.slice().buffer : undefined;
    const transfers: Transferable[] = [modelCopy];
    if (wasmJsCopy) transfers.push(wasmJsCopy);
    if (wasmCopy) transfers.push(wasmCopy);

    const initPromise = new Promise<boolean>((resolve) => {
      this.pendingInitResolve = resolve;
      try {
        this.worker!.postMessage(
          {
            type: 'init',
            requestId,
            modelBytes: modelCopy,
            wasmJsBytes: wasmJsCopy,
            wasmBytes: wasmCopy,
            origin: params.origin,
            numHands: params.numHands ?? 1,
          },
          transfers,
        );
      } catch (err) {
        this.pendingInitResolve = null;
        this.pendingInitRequestId = null;
        this.pendingInitPromise = null;
        this.lastErrorMessage = err instanceof Error ? err.message : 'No se pudo iniciar Worker';
        this.ready = false;
        resolve(false);
      }
    });
    if (this.pendingInitResolve) {
      this.pendingInitPromise = initPromise;
    }
    return initPromise;
  }

  submitBitmapFrame(params: {
    bitmap: ImageBitmap;
    nowMs: number;
    mirrorHorizontal: boolean;
    enableAirPush: boolean;
    frameWidth: number;
    frameHeight: number;
  }): Promise<WorkerDetectResponse | null> | null {
    if (!this.isReady() || this.isInFlight(params.nowMs)) {
      try {
        params.bitmap.close();
      } catch {
        // Already closed or invalid
      }
      return null;
    }

    const rawMs = Math.max(1, Math.round(params.nowMs));
    const monotonicMs =
      rawMs > this.lastSubmittedTimestampMs ? rawMs : this.lastSubmittedTimestampMs + 1;
    this.lastSubmittedTimestampMs = monotonicMs;

    const frameId = this.nextFrameId++;
    this.inFlightFrameId = frameId;
    this.inFlightStartedAtMs = params.nowMs;

    return new Promise<WorkerDetectResponse | null>((resolve) => {
      this.pendingFrameResolve = resolve;
      try {
        this.worker!.postMessage(
          {
            type: 'detect',
            frameId,
            bitmap: params.bitmap,
            nowMs: monotonicMs,
            mirrorHorizontal: params.mirrorHorizontal,
            enableAirPush: params.enableAirPush,
            frameWidth: params.frameWidth,
            frameHeight: params.frameHeight,
          },
          [params.bitmap as unknown as Transferable],
        );
      } catch {
        this.inFlightFrameId = null;
        this.inFlightStartedAtMs = 0;
        this.pendingFrameResolve = null;
        try {
          params.bitmap.close();
        } catch {
          // Ignore close error
        }
        resolve(null);
      }
    });
  }

  reset(): void {
    this.inFlightFrameId = null;
    this.inFlightStartedAtMs = 0;
    this.lastSubmittedTimestampMs = 0;
    const staleResolve = this.pendingFrameResolve;
    this.pendingFrameResolve = null;
    staleResolve?.(null);
    try {
      this.worker?.postMessage({ type: 'reset' });
    } catch {
      // Ignore reset error if worker terminated
    }
  }

  dispose(): void {
    if (this.disposed) return;
    this.disposed = true;
    this.ready = false;
    this.inFlightFrameId = null;
    this.inFlightStartedAtMs = 0;
    this.frameListener = null;
    this.statusListener = null;

    const initResolve = this.pendingInitResolve;
    this.pendingInitResolve = null;
    this.pendingInitRequestId = null;
    this.pendingInitPromise = null;
    initResolve?.(false);

    const frameResolve = this.pendingFrameResolve;
    this.pendingFrameResolve = null;
    frameResolve?.(null);

    const worker = this.worker;
    this.worker = null;
    if (worker) {
      try {
        worker.postMessage({ type: 'dispose' });
      } catch {
        // Ignore postMessage on dead worker
      }
      worker.removeEventListener('message', this.handleMessage);
      worker.removeEventListener('error', this.handleError);
      try {
        worker.terminate();
      } catch {
        // Ignore terminate error
      }
    }
  }
}
