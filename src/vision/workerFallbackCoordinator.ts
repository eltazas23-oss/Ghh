export interface WorkerRecoveryContext {
  isActiveAndValid(): boolean;
  disposeWorker(): void;
  disableWorker(): void;
  initMainEngine(preferCpu: boolean): Promise<boolean>;
  getMainEngineError(): string | null;
  onFallbackError(message: string): void;
  onFallbackRecovered?(): void;
}

/**
 * Single-flight coordinator that tears down a crashed/errored Web Worker and
 * seamlessly transitions vision detection to the main-thread WebHandLandmarkerEngine.
 * Only surfaces a fatal error to UI if the main-thread fallback also fails.
 */
export class WorkerFallbackCoordinator {
  private recoveryPromise: Promise<boolean> | null = null;

  isRecovering(): boolean {
    return this.recoveryPromise !== null;
  }

  recoverFromWorkerFailure(
    ctx: WorkerRecoveryContext,
    options?: { workerError?: string; preferCpu?: boolean },
  ): Promise<boolean> {
    if (!ctx.isActiveAndValid()) {
      return Promise.resolve(false);
    }
    if (this.recoveryPromise) {
      return this.recoveryPromise;
    }

    ctx.disableWorker();
    ctx.disposeWorker();

    const promise = (async (): Promise<boolean> => {
      if (!ctx.isActiveAndValid()) {
        return false;
      }
      let ok = false;
      try {
        ok = await ctx.initMainEngine(Boolean(options?.preferCpu));
      } catch {
        ok = false;
      }
      if (!ctx.isActiveAndValid()) {
        return false;
      }
      if (ok) {
        ctx.onFallbackRecovered?.();
        return true;
      }
      const message =
        ctx.getMainEngineError() ??
        options?.workerError ??
        'No se pudo iniciar la IA de gestos en este navegador.';
      ctx.onFallbackError(message);
      return false;
    })().finally(() => {
      if (this.recoveryPromise === promise) {
        this.recoveryPromise = null;
      }
    });

    this.recoveryPromise = promise;
    return promise;
  }

  reset(): void {
    this.recoveryPromise = null;
  }
}
