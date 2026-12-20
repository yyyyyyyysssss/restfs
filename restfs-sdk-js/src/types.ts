export type StorageId = string;
export type Mode = 'SIMPLE' | 'MULTIPART';
export type Visibility = 'PUBLIC' | 'PRIVATE';
export type Phase = 'PREPARING' | 'UPLOADING' | 'PAUSED' | 'MERGING' | 'COMPLETED' | 'FAILED' | 'CANCELED';

export interface FileMetadata {
  id: string;
  bucket: string;
  storageId: StorageId;
  filename: string;
  contentType: string;
  size: number;
  etag: string;
  checksumAlgorithm: string;
  checksum: string | null;
  createdAt: string;
  visibility: Visibility;
  contentUrl: string;
}
export interface Capabilities {
  maxFileSize: number;
  maxSimpleUploadSize: number;
  maxPartSize: number;
  maxParts: number;
  defaultStorageId: StorageId | null;
  defaultVisibility?: Visibility;
  storages: {storageId: StorageId; minPartSize: number}[];
}
export interface Session {
  uploadId: string;
  bucket: string;
  storageId: StorageId;
  uploadedBytes: number;
  uploadedParts: number[];
  totalParts: number;
  partSize: number;
  totalSize: number;
  filename: string;
  file: FileMetadata | null;
  expiresAt: string;
  status: string;
  errorCode?: string;
}
export interface UploadProgress {
  phase: Phase;
  totalBytes: number;
  uploadedBytes: number;
  confirmedBytes: number;
  completedParts: number;
  totalParts: number;
  percent: number;
  speed: number;
  remainingSeconds?: number;
}
export interface UploadGrant {
  token: string;
  grantId: string;
  mode: Mode;
  bucket: string;
  storageId: StorageId;
  maxSize: number;
  expiresAt: string;
  uploadId?: string | null;
  endpoint?: string;
}
export interface TokenRequest {
  visibility?: Visibility;
  filename: string;
  contentType: string;
  size: number;
  mode: Mode;
  bucket?: string;
  storageId?: StorageId;
  grantId?: string;
  uploadId?: string;
  checksum?: string;
}
export interface UploadCheckpoint {
  visibility?: Visibility;
  uploadId: string;
  grantId?: string;
  filename: string;
  fileSize: number;
  lastModified: number;
  fingerprint: string;
  partSize: number;
  bucket: string;
  storageId: StorageId;
  expiresAt: string;
}
export interface UploadOptions {
  token?: string;
  bucket?: string;
  storageId?: StorageId;
  mode?: Mode;
  visibility?: Visibility;
  idempotencyKey?: string;
  onProgress?: (progress: UploadProgress) => void;
  deduplicate?: boolean;
}
export interface ClientOptions {
  endpoint: string;
  tokenProvider?: (request: TokenRequest) => Promise<UploadGrant>;
  // Trusted Node.js clients only. Never put APP tokens in a browser.
  appToken?: () => string;
  defaultBucket?: string;
  defaultStorageId?: StorageId;
  partSize?: number;
  multipartThreshold?: number;
  parallelism?: number;
  globalParallelism?: number;
  maxRetries?: number;
  timeoutMs?: number;
  mergeTimeoutMs?: number;
  checkpointNamespace?: string;
  findDuplicate?: (request: TokenRequest) => Promise<FileMetadata | null>;
}
