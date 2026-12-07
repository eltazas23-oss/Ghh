import test from 'node:test';
import assert from 'node:assert/strict';
import {
  WorkerFallbackCoordinator,
  type WorkerRecoveryContext,
} from './workerFallbackCoordinator';
import { WebHandLandmarkerEngine, type MainEngineStatus } from './webHandLandmarker';

test('WorkerFallbackCoordinator disposes dead worker and transitions silently when main-thread fallback succeeds', async () => {
  const coordinator = new WorkerFallbackCoordinator();
  const events: string[] = [];

  const ctx: WorkerRecoveryContext = {
    isActiveAndValid: () => true,
    disableWorker: () => events.push('disable_worker'),
    disposeWorker: () => events.push('dispose_worker'),
    initMainEngine: async (preferCpu) => {
      events.push(`init_main:cpu=${preferCpu}`);
      return true;
    },
    getMainEngineError: () => null,
    onFallbackError: (msg) => events.push(`error:${msg}`),
    onFallbackRecovered: () => events.push('recovered'),
  };

  const ok = await coordinator.recoverFromWorkerFailure(ctx, {
    workerError: 'Synthetic runtime crash',
    preferCpu: true,
  });

  assert.equal(ok, true);
  assert.deepEqual(events, [
    'disable_worker',
    'dispose_worker',
    'init_main:cpu=true',
    'recovered',
  ]);
  assert.equal(coordinator.isRecovering(), false);
});

test('WorkerFallbackCoordinator coalesces concurrent crashes and surfaces error only if main-thread fallback also fails', async () => {
  const coordinator = new WorkerFallbackCoordinator();
  const events: string[] = [];
  let resolveInit!: (ok: boolean) => void;
  let initCalls = 0;

  const ctx: WorkerRecoveryContext = {
    isActiveAndValid: () => true,
    disableWorker: () => events.push('disable_worker'),
    disposeWorker: () => events.push('dispose_worker'),
    initMainEngine: () => {
      initCalls += 1;
      return new Promise<boolean>((resolve) => {
        resolveInit = resolve;
      });
    },
    getMainEngineError: () => 'WebAssembly fallback failed',
    onFallbackError: (msg) => events.push(`error:${msg}`),
  };

  const p1 = coordinator.recoverFromWorkerFailure(ctx, { workerError: 'Worker crash 1' });
  const p2 = coordinator.recoverFromWorkerFailure(ctx, { workerError: 'Worker crash 2' });

  assert.equal(p1, p2);
  assert.equal(initCalls, 1);
  assert.equal(coordinator.isRecovering(), true);

  resolveInit(false);
  const results = await Promise.all([p1, p2]);
  assert.deepEqual(results, [false, false]);
  assert.equal(coordinator.isRecovering(), false);
  assert.deepEqual(events, [
    'disable_worker',
    'dispose_worker',
    'error:WebAssembly fallback failed',
  ]);
});

test('WorkerFallbackCoordinator skips callbacks when controller unmounts during recovery', async () => {
  const coordinator = new WorkerFallbackCoordinator();
  const events: string[] = [];
  let active = true;
  let resolveInit!: (ok: boolean) => void;

  const ctx: WorkerRecoveryContext = {
    isActiveAndValid: () => active,
    disableWorker: () => events.push('disable_worker'),
    disposeWorker: () => events.push('dispose_worker'),
    initMainEngine: () =>
      new Promise<boolean>((resolve) => {
        resolveInit = resolve;
      }),
    getMainEngineError: () => 'Should not surface after unmount',
    onFallbackError: (msg) => events.push(`error:${msg}`),
    onFallbackRecovered: () => events.push('recovered'),
  };

  const recovery = coordinator.recoverFromWorkerFailure(ctx);
  active = false;
  resolveInit(false);
  assert.equal(await recovery, false);
  assert.deepEqual(events, ['disable_worker', 'dispose_worker']);
});

test('WebHandLandmarkerEngine notifies statusListener on GPU fallback failure and repeated CPU detect failures', async () => {
  const engine = new WebHandLandmarkerEngine();
  const statuses: MainEngineStatus[] = [];
  engine.setStatusListener((s) => statuses.push(s));

  let closedGpu = false;
  let closedCpu = false;

  const internals = engine as unknown as {
    handLandmarker: { detectForVideo: () => never; close: () => void } | null;
    activeDelegate: 'GPU' | 'CPU';
    ensureDetectorInitialized: () => Promise<boolean>;
    lastErrorMessage: string | null;
  };

  internals.handLandmarker = {
    detectForVideo: () => {
      throw new Error('Synthetic GPU GL error');
    },
    close: () => {
      closedGpu = true;
    },
  };
  internals.activeDelegate = 'GPU';
  internals.ensureDetectorInitialized = async () => {
    internals.lastErrorMessage = 'CPU fallback init failed';
    return false;
  };

  const mockVideo = {
    readyState: 4,
    videoWidth: 640,
    videoHeight: 480,
  } as unknown as HTMLVideoElement;

  assert.equal(engine.detectVideoFrame(mockVideo, 100, true), null);
  assert.equal(engine.detectVideoFrame(mockVideo, 120, true), null);
  await Promise.resolve();
  await Promise.resolve();

  assert.equal(closedGpu, true);
  assert.deepEqual(statuses, [
    { status: 'reinitializing', delegate: 'CPU' },
    { status: 'error', error: 'CPU fallback init failed' },
  ]);

  // Repeated CPU detect errors attempt single recovery then emit terminal error
  statuses.length = 0;
  let cpuInits = 0;
  internals.activeDelegate = 'CPU';
  internals.ensureDetectorInitialized = async () => {
    cpuInits += 1;
    internals.activeDelegate = 'CPU';
    internals.handLandmarker = {
      detectForVideo: () => {
        throw new Error('Synthetic CPU boom');
      },
      close: () => {
        closedCpu = true;
      },
    };
    return true;
  };
  internals.handLandmarker = {
    detectForVideo: () => {
      throw new Error('Synthetic CPU boom');
    },
    close: () => {
      closedCpu = true;
    },
  };

  for (let i = 0; i < 5; i += 1) {
    engine.detectVideoFrame(mockVideo, 200 + i * 20, true);
  }
  await Promise.resolve();
  await Promise.resolve();
  assert.equal(closedCpu, true);
  assert.equal(cpuInits, 1);

  for (let i = 0; i < 5; i += 1) {
    engine.detectVideoFrame(mockVideo, 400 + i * 20, true);
  }
  const lastStatus = statuses[statuses.length - 1];
  assert.equal(lastStatus?.status, 'error');
  assert.ok(lastStatus?.error?.includes('falló repetidamente'));

  engine.close();
});
