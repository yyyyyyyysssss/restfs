import { createHmac, randomUUID } from 'node:crypto';
import { RestFsClient } from './index.js';
import type { ClientOptions, Mode, UploadGrant } from './types.js';
import { id } from './http.js';

export interface GrantOptions {
  subject: string;
  space?: string;
  mode: Mode;
  maxSize: number;
  expiresIn?: number;
  grantId?: string;
  uploadId?: string;
  contentType?: string;
}

function encode(value: unknown) { return Buffer.from(JSON.stringify(value)).toString('base64url'); }

export class NodeRestFsClient extends RestFsClient {
  readonly #sign: (type: 'APP'|'UPLOAD'|'DOWNLOAD', seconds:number, claims:object) => string;

  constructor(config: Omit<ClientOptions,'tokenProvider'|'appToken'> & {appId:string;appSecret:string}) {
    const {appId,appSecret,...options} = config;
    const secret = Buffer.from(appSecret,'base64url');
    if (secret.length !== 32 || !/^[A-Za-z0-9_-]{1,64}$/.test(appId)) throw Error('Invalid credentials');
    const header = encode({alg:'HS256',typ:'JWT',kid:appId});
    const now = () => Math.floor(Date.now()/1000);
    const sign = (type:'APP'|'UPLOAD'|'DOWNLOAD',seconds:number,claims:object) => {
      if (!Number.isInteger(seconds) || seconds < 1 || seconds > (type === 'DOWNLOAD' ? 604800 : 3600))
        throw Error('Invalid token lifetime');
      const aud = {APP:'restfs-api',UPLOAD:'restfs-upload',DOWNLOAD:'restfs-download'}[type];
      const iat = now();
      const data = header+'.'+encode({...claims,iss:appId,aud,type,iat,exp:iat+seconds});
      return data+'.'+createHmac('sha256',secret).update(data).digest('base64url');
    };
    let token = '', refresh = 0;
    super({...options,appToken:() => {
      if (now() >= refresh) { token = sign('APP',3600,{}); refresh = now()+3540; }
      return token;
    }});
    this.#sign = sign;
  }

  createUploadGrant(input: GrantOptions): UploadGrant {
    const {subject,space = this.options.defaultSpace,mode,maxSize,uploadId,contentType} = input;
    if ((space !== undefined && (!/^[a-z][a-z0-9_-]{0,63}$/.test(space)))
        || 'bucket' in input || 'storageId' in input || !subject || subject.length > 128 || !Number.isSafeInteger(maxSize) || maxSize < 1 ||
        (uploadId && (!input.grantId || mode !== 'MULTIPART'))) throw Error('Invalid upload scope');
    const grantId = input.grantId ?? randomUUID();
    const seconds = input.expiresIn ?? 1800;
    const token = this.#sign('UPLOAD',seconds,{sub:subject,jti:grantId,mode,space,maxSize,uploadId,contentType});
    return {token,grantId,endpoint:this.endpoint,space,mode,maxSize,uploadId,
      expiresAt:new Date(Math.floor(Date.now()/1000)*1000+seconds*1000).toISOString()};
  }

  signedUrl(fileId: string, seconds: number, size?: 'small'|'medium'|'large',
            format?: 'jpeg'|'jpg'|'png'|'gif'|'bmp'|'tiff'|'wbmp') {
    if (format && !size) throw Error('Thumbnail size required');
    const scope = size ? size.toUpperCase() + (format ? '-' + (format === 'jpg' ? 'JPEG' : format.toUpperCase()) : '') : '*';
    const token = this.#sign('DOWNLOAD',seconds,{sub:id(fileId),scope});
    return this.endpoint+'/api/v1/signed/'+token+(size ? '?thumbnail='+size : '')+(format ? '&format='+format : '');
  }
}
