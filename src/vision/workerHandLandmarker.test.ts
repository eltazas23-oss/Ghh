import test from 'node:test';
import assert from 'node:assert/strict';
import type {
  HandLandmarkerWorkerRequest,
  HandLandmarkerWorkerResponse,
} from './handLandmarker.worker';
import {
  supportsOffscreenHandWorker,
  WorkerHandLandmarkerClient,
  type WorkerPortLike,
} from './workerHandLandmarkerClient';

class MockBitmap {
  closed = false;
  width = 640;
  height = 480;
  close(): void {
    this.closed = true;
  }
}

class FakeWorkerPort implements WorkerPortLike {
  readonly messages: Array<{ msg: HandLandmarkerWorkerRequest; transfer?: Transferable[] }> = [];
  terminated = false;
  private readonly listeners = new Map<string, Set<(ev: MessageEvent | ErrorEvent) => void>>();

  postMessage(message: HandLandmarkerWorkerRequest, transfer?: Transferable[]): void {
    this.messages.push({ msg: message, transfer });
  }

  terminate(): void {
    this.terminated = true;
  }

  addEventListener(type: 'message' | 'error', listener: (ev: MessageEvent | ErrorEvent) => void): void {
    if (!this.listeners.has(type)) {
      this.listeners.set(type, new Set());
    }
    this.listeners.get(type)!.add(listener);
  }

  removeEventListener(
    type: 'message' | 'error',
    listener: (ev: MessageEvent | ErrorEvent) => void,
  ): void {
    this.listeners.get(type)?.delete(listener);
  }

  emitMessage(data: HandLandmarkerWorkerResponse): void {
    const ev = { data } as unknown as MessageEvent;
    this.listeners.get('message')?.forEach((fn) => fn(ev));
  }

  emitError(message: string): void {
    const ev = { message } as unknown as ErrorEvent;
    this.listeners.get('error')?.forEach((fn) => fn(ev));
  }
}

test('WorkerHandLandmarkerClient enforces max-1 in-flight backpressure, closes dropped bitmaps, and keeps monotonic timestamps', async () => {
  const fakeWorker = new FakeWorkerPort();
  const client = new WorkerHandLandmarkerClient(() => fakeWorker, { stallTimeoutMs: 2500 });

  const initPromise = client.init({ modelBytes: new Uint8Array([1, 2, 3, 4]) });
  assert.equal(fakeWorker.messages.length, 1);
  assert.equal(fakeWorker.messages[0].msg.type, 'init');

  fakeWorker.emitMessage({
    type: 'init_result',
    requestId: fakeWorker.messages[0].msg.requestId,
    ok: true,
    delegate: 'GPU',
  });
  const initOk = await initPromise;
  assert.equal(initOk, true);
  assert.equal(client.isReady(), true);

  const bmp1 = new MockBitmap();
  const p1 = client.submitBitmapFrame({
    bitmap: bmp1 as unknown as ImageBitmap,
    nowMs: 100.4,
    mirrorHorizontal: true,
    enableAirPush: false,
    frameWidth: 640,
    frameHeight: 480,
  });
  assert.ok(p1 !== null);
  assert.equal(client.isInFlight(100.4), true);

  // Second frame while first is still in flight MUST be dropped and its bitmap closed immediately
  const bmp2 = new MockBitmap();
  const p2 = client.submitBitmapFrame({
    bitmap: bmp2 as unknown as ImageBitmap,
    nowMs: 116.2,
    mirrorHorizontal: true,
    enableAirPush: false,
    frameWidth: 640,
    frameHeight: 480,
  });
  assert.equal(p2, null);
  assert.equal(bmp2.closed, true);
  assert.equal(fakeWorker.messages.length, 2);

  const detectReq1 = fakeWorker.messages[1].msg;
  assert.equal(detectReq1.type, 'detect');
  assert.equal(detectReq1.nowMs, 100);

  fakeWorker.emitMessage({
    type: 'detect_result',
    frameId: detectReq1.frameId,
    nowMs: detectReq1.nowMs,
    frameWidth: 640,
    frameHeight: 480,
    output: null,
  });
  const res1 = await p1;
  assert.ok(res1 !== null);
  assert.equal(client.isInFlight(120), false);

  // Out-of-order / equal timestamp increments strictly monotonically
  const bmp3 = new MockBitmap();
  const p3 = client.submitBitmapFrame({
    bitmap: bmp3 as unknown as ImageBitmap,
    nowMs: 90,
    mirrorHorizontal: true,
    enableAirPush: false,
    frameWidth: 640,
    frameHeight: 480,
  });
  assert.ok(p3 !== null);
  const detectReq2 = fakeWorker.messages[2].msg;
  assert.equal(detectReq2.type, 'detect');
  assert.equal(detectReq2.nowMs, 101);

  // Dispose posts dispose, terminates worker, resolves pending frame cleanly, and rejects further submits
  client.dispose();
  assert.equal(await p3, null);
  assert.equal(fakeWorker.terminated, true);
  assert.equal(client.isReady(), false);
  const lastMsg = fakeWorker.messages[fakeWorker.messages.length - 1].msg;
  assert.equal(lastMsg.type, 'dispose');

  const bmpAfterDispose = new MockBitmap();
  const p4 = client.submitBitmapFrame({
    bitmap: bmpAfterDispose as unknown as ImageBitmap,
    nowMs: 200,
    mirrorHorizontal: true,
    enableAirPush: false,
    frameWidth: 640,
    frameHeight: 480,
  });
  assert.equal(p4, null);
  assert.equal(bmpAfterDispose.closed, true);
});

test('WorkerHandLandmarkerClient recovers from worker errors, terminates crashed workers, emits statusListener error, and clears stalled in-flight frames', async () => {
  const fakeWorker = new FakeWorkerPort();
  const client = new WorkerHandLandmarkerClient(() => fakeWorker, { stallTimeoutMs: 500 });
  const initErrors: string[] = [];
  client.setStatusListener((status) => {
    if (status.status === 'error' && status.error) {
      initErrors.push(status.error);
    }
  });

  const initPromise = client.init({ modelBytes: new Uint8Array([5, 6, 7, 8]) });
  fakeWorker.emitError('Synthetic worker init boom');
  const ok = await initPromise;
  assert.equal(ok, false);
  assert.equal(client.isReady(), false);
  assert.equal(fakeWorker.terminated, true);
  assert.equal(client.getLastErrorMessage(), 'Synthetic worker init boom');
  assert.deepEqual(initErrors, ['Synthetic worker init boom']);
  client.dispose();

  // Runtime ErrorEvent after init succeeded must terminate worker, clear in-flight, and notify statusListener
  const runtimeWorker = new FakeWorkerPort();
  const runtimeClient = new WorkerHandLandmarkerClient(() => runtimeWorker, { stallTimeoutMs: 500 });
  const runtimeStatuses: Array<{ status: string; error?: string }> = [];
  runtimeClient.setStatusListener((s) => runtimeStatuses.push({ status: s.status, error: s.error }));

  const runtimeInit = runtimeClient.init({ modelBytes: new Uint8Array([1, 2, 3, 4]) });
  const runtimeInitMsg = runtimeWorker.messages[0].msg;
  if (runtimeInitMsg.type !== 'init') throw new Error('Expected init worker message');
  runtimeWorker.emitMessage({ type: 'init_result', requestId: runtimeInitMsg.requestId, ok: true });
  assert.equal(await runtimeInit, true);

  const activeBmp = new MockBitmap();
  const framePromise = runtimeClient.submitBitmapFrame({
    bitmap: activeBmp as unknown as ImageBitmap,
    nowMs: 500,
    mirrorHorizontal: true,
    enableAirPush: false,
    frameWidth: 640,
    frameHeight: 480,
  });
  runtimeWorker.emitError('Synthetic runtime WASM abort');
  assert.equal(await framePromise, null);
  assert.equal(runtimeClient.isReady(), false);
  assert.equal(runtimeWorker.terminated, true);
  assert.deepEqual(runtimeStatuses, [{ status: 'error', error: 'Synthetic runtime WASM abort' }]);
  runtimeClient.dispose();

  // Verify stall timeout recovery unblocks backpressure safely
  const fakeWorker2 = new FakeWorkerPort();
  const client2 = new WorkerHandLandmarkerClient(() => fakeWorker2, { stallTimeoutMs: 300 });
  const init2 = client2.init({ modelBytes: new Uint8Array([9, 10]) });
  const initMsg = fakeWorker2.messages[0].msg;
  if (initMsg.type !== 'init') {
    throw new Error('Expected init worker message');
  }
  fakeWorker2.emitMessage({
    type: 'init_result',
    requestId: initMsg.requestId,
    ok: true,
  });
  await init2;

  const stalledBmp = new MockBitmap();
  const stalledPromise = client2.submitBitmapFrame({
    bitmap: stalledBmp as unknown as ImageBitmap,
    nowMs: 1000,
    mirrorHorizontal: true,
    enableAirPush: false,
    frameWidth: 640,
    frameHeight: 480,
  });
  assert.equal(client2.isInFlight(1200), true);
  assert.equal(client2.isInFlight(1400), false);
  assert.equal(await stalledPromise, null);
  client2.dispose();

  // Node test runtime lacks Worker/OffscreenCanvas unless browser exists
  assert.equal(typeof supportsOffscreenHandWorker(), 'boolean');
});

test('WorkerHandLandmarkerClient coalesces concurrent init() calls and supports retry after init failure', async () => {
  const fakeWorker = new FakeWorkerPort();
  const client = new WorkerHandLandmarkerClient(() => fakeWorker);

  const p1 = client.init({ modelBytes: new Uint8Array([1, 2, 3]) });
  const p2 = client.init({ modelBytes: new Uint8Array([1, 2, 3]) });

  // Second concurrent init must share the active request without spawning another worker init
  assert.equal(p1, p2);
  assert.equal(fakeWorker.messages.length, 1);
  const firstReq = fakeWorker.messages[0].msg;
  if (firstReq.type !== 'init') throw new Error('Expected init message');

  // Simulate init failure; both callers receive false and client allows clean retry
  fakeWorker.emitMessage({
    type: 'init_result',
    requestId: firstReq.requestId,
    ok: false,
    error: 'Synthetic GPU init failure',
  });
  assert.deepEqual(await Promise.all([p1, p2]), [false, false]);
  assert.equal(client.isReady(), false);

  // Retry after failure starts a new request and resolves all coalesced callers with true
  const retry1 = client.init({ modelBytes: new Uint8Array([4, 5, 6]) });
  const retry2 = client.init({ modelBytes: new Uint8Array([4, 5, 6]) });
  assert.equal(retry1, retry2);
  assert.equal(fakeWorker.messages.length, 2);
  const secondReq = fakeWorker.messages[1].msg;
  if (secondReq.type !== 'init') throw new Error('Expected second init message');

  fakeWorker.emitMessage({
    type: 'init_result',
    requestId: secondReq.requestId,
    ok: true,
    delegate: 'CPU',
  });
  assert.deepEqual(await Promise.all([retry1, retry2]), [true, true]);
  assert.equal(client.isReady(), true);
  client.dispose();
});

test('WorkerHandLandmarkerClient discards stale late detect_result after timeout and handles status transitions', async () => {
  const fakeWorker = new FakeWorkerPort();
  const client = new WorkerHandLandmarkerClient(() => fakeWorker, { stallTimeoutMs: 200 });
  const receivedFrames: number[] = [];
  const receivedStatuses: string[] = [];
  client.setFrameListener((res) => receivedFrames.push(res.frameId));
  client.setStatusListener((s) => receivedStatuses.push(s.status));

  const initPromise = client.init({ modelBytes: new Uint8Array([1, 2, 3, 4]) });
  const initReq = fakeWorker.messages[0].msg;
  if (initReq.type !== 'init') throw new Error('Expected init');
  fakeWorker.emitMessage({ type: 'init_result', requestId: initReq.requestId, ok: true, delegate: 'GPU' });
  await initPromise;

  const bmp1 = new MockBitmap();
  const p1 = client.submitBitmapFrame({
    bitmap: bmp1 as unknown as ImageBitmap,
    nowMs: 1000,
    mirrorHorizontal: true,
    enableAirPush: false,
    frameWidth: 640,
    frameHeight: 480,
  });
  const detectReq1 = fakeWorker.messages[1].msg;
  if (detectReq1.type !== 'detect') throw new Error('Expected detect');

  // Timeout triggers at nowMs=1300
  assert.equal(client.isInFlight(1300), false);
  assert.equal(await p1, null);

  // Late stale detect_result for frameId 1 must be discarded and not trigger frameListener
  fakeWorker.emitMessage({
    type: 'detect_result',
    frameId: detectReq1.frameId,
    nowMs: 1000,
    frameWidth: 640,
    frameHeight: 480,
    output: null,
  });
  assert.deepEqual(receivedFrames, []);

  // Status transition during GPU->CPU fallback toggles ready accurately
  fakeWorker.emitMessage({ type: 'status', status: 'reinitializing', delegate: 'CPU' });
  assert.equal(client.isReady(), false);
  fakeWorker.emitMessage({ type: 'status', status: 'ready', delegate: 'CPU' });
  assert.equal(client.isReady(), true);
  fakeWorker.emitMessage({ type: 'status', status: 'error', error: 'CPU init failed' });
  assert.equal(client.isReady(), false);
  assert.equal(client.getLastErrorMessage(), 'CPU init failed');
  assert.deepEqual(receivedStatuses, ['reinitializing', 'ready', 'error']);

  client.dispose();
});

test('readCachedWasmAssets and writeCachedWasmAssets round-trip valid WASM binaries via Cache API abstraction', async () => {
  const { readCachedWasmAssets, writeCachedWasmAssets, WASM_CACHE_NAME } = await import('./webHandLandmarker');
  const cacheMap = new Map<string, Response>();
  const mockStorage = {
    async open(cacheName: string) {
      assert.equal(cacheName, WASM_CACHE_NAME);
      return {
        async match(key: string) {
          return cacheMap.get(key)?.clone();
        },
        async put(key: string, response: Response) {
          cacheMap.set(key, response);
        },
      };
    },
  };

  const fakeWasm = new Uint8Array(120_000);
  fakeWasm.set([0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00], 0);
  const fakeJsText = 'var ModuleFactory = function() {}; ' + 'x'.repeat(12_000);
  const fakeJs = new TextEncoder().encode(fakeJsText);

  const saved = await writeCachedWasmAssets(fakeJs, fakeWasm, mockStorage);
  assert.equal(saved, true);

  const restored = await readCachedWasmAssets(mockStorage);
  assert.ok(restored.wasmBytes);
  assert.ok(restored.wasmJsBytes);
  assert.equal(restored.wasmBytes.byteLength, fakeWasm.byteLength);
  assert.equal(restored.wasmJsBytes.byteLength, fakeJs.byteLength);
});


