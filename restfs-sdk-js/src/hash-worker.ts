import { sha } from './hash.js';
self.onmessage = async e => {
  try { self.postMessage({hash: await sha(e.data)}); }
  catch (error) { self.postMessage({error: String(error)}); }
};
