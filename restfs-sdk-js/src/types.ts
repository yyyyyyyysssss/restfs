export type Mode = 'SIMPLE' | 'MULTIPART';
export type Visibility = 'PUBLIC' | 'PRIVATE';
export type Phase = 'PREPARING' | 'UPLOADING' | 'PAUSED' | 'MERGING' | 'COMPLETED' | 'FAILED' | 'CANCELED';

export interface FileMetadata {
  space: string | null;
  id: string;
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
  defaultSpace: string | null;
  defaultVisibility?: Visibility;
  spaces: ({space: string; minPartSize: number} & import('./progress.js').UploadHint)[];
}
export interface Session {
  space: string | null;
  uploadId: string;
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
  space?: string;
  maxSize: number;
  expiresAt: string;
  uploadId?: string | null;
  endpoint?: string;
}
export interface TokenRequest {
  space?: string;
  visibility?: Visibility;
  filename: string;
  contentType: string;
  size: number;
  mode: Mode;
  grantId?: string;
  uploadId?: string;
  checksum?: string;
}
export interface UploadCheckpoint {
  space?: string;
  visibility?: Visibility;
  uploadId: string;
  grantId?: string;
  filename: string;
  fileSize: number;
  lastModified: number;
  fingerprint: string;
  partSize: number;
  expiresAt: string;
}
export interface UploadOptions {
  space?: string;
  token?: string;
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
  defaultSpace?: string;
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
