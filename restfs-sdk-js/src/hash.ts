import { sha256 } from '@noble/hashes/sha256';
import { bytesToHex } from '@noble/hashes/utils';

export async function sha(blob: Blob) {
  const hash = sha256.create();
  for (let start = 0; start < blob.size; start += 1024 * 1024)
    hash.update(new Uint8Array(await blob.slice(start, start + 1024 * 1024).arrayBuffer()));
  return bytesToHex(hash.digest());
}

export async function fingerprint(file: File) {
  return sha(new Blob([file.slice(0, 65536), file.slice(-65536)]));
}

export async function fullHash(file: File): Promise<string> {
  if (typeof Worker === 'undefined') return sha(file);
  let worker: Worker;
  try {
    worker = new Worker(new URL('./hash-worker.js', import.meta.url), {type: 'module'});
  } catch {
    return sha(file);
  }
  try {
    return await new Promise<string>((resolve, reject) => {
      worker.onmessage = e => e.data.error ? reject(new Error(e.data.error)) : resolve(e.data.hash);
      worker.onerror = () => reject(new Error('SHA-256 worker failed'));
      worker.postMessage(file);
    });
  } catch {
    return sha(file);
  } finally { worker.terminate(); }
}
