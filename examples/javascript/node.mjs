import { NodeRestFsClient } from '@ys0921/restfs-sdk/node';
import { openAsBlob } from 'node:fs';
import { basename } from 'node:path';

const client = new NodeRestFsClient({
  endpoint: process.env.RESTFS_ENDPOINT,
  appId: process.env.RESTFS_APP_ID,
  appSecret: process.env.RESTFS_APP_SECRET
});
const input = process.argv[2];
const file = new File([await openAsBlob(input)], basename(input));
const stored = await client.upload(file);
console.log(stored.id);
