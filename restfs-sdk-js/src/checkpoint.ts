import type { UploadCheckpoint } from './types.js';

// IndexedDB may be unavailable in privacy mode. Keep an in-memory fallback.
export class Checkpoints {
  private entries = new Map<string, UploadCheckpoint>();
  private db?: Promise<IDBDatabase>;
  constructor(private readonly namespace: string) {}

  private async store<T>(mode: IDBTransactionMode, action: (s: IDBObjectStore) => IDBRequest<T>): Promise<T> {
    this.db ??= new Promise((resolve, reject) => {
      const request = indexedDB.open('restfs:' + this.namespace, 1);
      request.onupgradeneeded = () => request.result.createObjectStore('uploads', {keyPath: 'uploadId'});
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => reject(request.error);
    });
    const db = await this.db;
    return new Promise((resolve, reject) => {
      const tx = db.transaction('uploads', mode);
      const req = action(tx.objectStore('uploads'));
      tx.oncomplete = () => resolve(req.result);
      tx.onabort = () => reject(tx.error);
    });
  }

  async save(cp: UploadCheckpoint) {
    this.entries.set(cp.uploadId, cp);
    await this.store('readwrite', s => s.put(cp)).catch(() => {});
  }
  async remove(id: string) {
    this.entries.delete(id);
    await this.store('readwrite', s => s.delete(id)).catch(() => {});
  }
  async list(): Promise<UploadCheckpoint[]> {
    const all: UploadCheckpoint[] = await this.store('readonly', s => s.getAll())
      .catch(() => [...this.entries.values()]);
    const active: UploadCheckpoint[] = [];
    for (const cp of all) {
      if (Date.parse(cp.expiresAt) < Date.now()) await this.remove(cp.uploadId);
      else active.push(cp);
    }
    return active;
  }
}
