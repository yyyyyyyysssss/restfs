import { RestFsClient } from '@ys0921/restfs-sdk';

export function createUploader(endpoint: string, userId: string) {
  return new RestFsClient({
    endpoint,
    checkpointNamespace: userId,
    tokenProvider: async request => {
      // Your application backend authorizes the user and signs the grant.
      const response = await fetch('/api/file/upload-token', {
        method: 'POST', headers: {'Content-Type':'application/json'},
        body: JSON.stringify(request)
      });
      if (!response.ok) throw new Error('Upload authorization failed');
      return response.json();
    }
  });
}

export async function upload(client: RestFsClient, file: File) {
  const task = client.startUpload(file, {
    onProgress: p => console.log(p.phase, p.percent, p.speed)
  });
  // Bind task.pause(), task.resume() and task.cancel() to UI controls.
  return (await task.result).id;
}

export async function resume(client: RestFsClient, uploadId: string, file: File) {
  // Choose uploadId from await client.listPendingUploads() after reload.
  return client.resumeUpload(uploadId, file);
}
