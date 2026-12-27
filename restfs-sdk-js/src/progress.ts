import type { UploadProgress, Phase } from './types.js';

const MiB = 1024 * 1024;
export interface UploadHint {
  /** Per-node ceiling in bytes/sec. Zero or absent means unlimited. */
  uploadRateLimit?: number;
  maxParallelUploads?: number;
}

export function uploadPlan(hint: UploadHint = {}, size: number, minPart = 1,
                           maxPart = 8 * MiB, maxParts = Infinity, preferred?: number, workers = 4) {
  const rate = hint.uploadRateLimit || 0;
  // Aim for roughly five seconds between confirmations on a slow link.
  const adaptive = rate ? Math.min(8 * MiB, Math.max(65536,
    Math.ceil(rate * 5 / 65536) * 65536)) : 8 * MiB;
  const partSize = Math.max(Math.ceil(size / maxParts), minPart, Math.min(maxPart, preferred ?? adaptive));
  const parallelism = Math.min(workers, hint.maxParallelUploads || workers,
    !rate ? workers : rate <= MiB ? 1 : rate <= 4 * MiB ? 2 : workers);
  return {rate, partSize, parallelism};
}

export function transferTimeout(size: number, rate: number, parallelism = 1) {
  return rate ? Math.min(2147483647, 60000 + Math.ceil(4000 * size * parallelism / rate)) : 0;
}

/** An estimate for display only. Only acknowledgements advance confirmedBytes. */
export class UploadMeter {
  private inflight = new Map<number, number>();
  private samples: {time:number; value:number}[] = [];
  private start = 0;
  private base = 0;
  private calibrated: number;
  private timer?: ReturnType<typeof setInterval>;

  constructor(private readonly rate: number, private readonly tick?: () => void) {
    this.calibrated = rate;
  }

  sent(part: number, bytes: number, confirmed: number, now = performance.now()) {
    const retry = bytes === 0 && this.inflight.has(part);
    if (!this.inflight.size || (this.inflight.size === 1 && retry)) {
      this.start = now;
      this.base = confirmed;
      if (!this.samples.length || retry) this.samples = [{time:now,value:confirmed}];
    }
    this.inflight.set(part, bytes);
    if (this.tick && !this.timer && this.rate) this.timer = setInterval(this.tick, 200);
  }

  acknowledge(part: number, confirmed: number, now = performance.now()) {
    this.inflight.delete(part);
    if (!this.inflight.size) {
      const seconds = (now - this.start) / 1000;
      if (this.rate && seconds >= 1 && confirmed > this.base)
        this.calibrated = Math.min(this.rate, (confirmed-this.base)/seconds);
      this.stop();
    }
  }

  stop() {
    clearInterval(this.timer);
    this.timer = undefined;
    this.inflight.clear();
  }

  sample(phase: Phase, total: number, confirmed: number, completed: number, parts: number,
         now = performance.now()): UploadProgress {
    const sent = Math.min(total, [...this.inflight.values()].reduce((sum,n) => sum+n,confirmed));
    // A single allowance for all parts, even when the browser has buffered them all.
    const budget = this.rate ? this.base + Math.floor((now-this.start)*this.calibrated/1000) : sent;
    const value = Math.max(confirmed, Math.min(sent,budget));
    if (value < (this.samples.at(-1)?.value ?? 0) || phase !== 'UPLOADING') this.samples = [];
    if (this.samples.length && now-this.samples.at(-1)!.time < 80) this.samples.pop();
    this.samples.push({time:now,value});
    while (this.samples.length > 1 && now-this.samples[1].time >= 3000) this.samples.shift();
    const elapsed = now-this.samples[0].time;
    const measured = elapsed >= 150 ? (value-this.samples[0].value)*1000/elapsed : 0;
    const speed = Math.min(this.rate || Infinity,Math.max(0,measured));
    return {phase,totalBytes:total,uploadedBytes:value,confirmedBytes:confirmed,
      completedParts:completed,totalParts:parts,speed,
      percent:phase === 'COMPLETED' ? 100 : total ? Math.min(99,value*100/total) : 0,
      remainingSeconds:speed && value < total ? (total-value)/speed : undefined};
  }
}
