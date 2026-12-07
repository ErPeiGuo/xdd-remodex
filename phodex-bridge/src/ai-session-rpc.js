// Connection-only Codex control client. Never spawns a local fallback runtime.
const WebSocket = require('ws');

function failure(code, message, cause) {
  return Object.assign(new Error(message, cause ? {cause} : undefined), {code});
}

function diagnostic(error, depth = 0) {
  if (!error || depth > 8) return {truncated: true};
  const result = {type: error.name || error.type || 'Error', message: String(error.message || error),
    code: error.code ?? null, stage: error.stage ?? null};
  if (error.stack) result.stack = error.stack;
  if (error.data !== undefined) result.data = error.data;
  if (error.cause) result.cause = diagnostic(error.cause, depth + 1);
  if (error.suppressed) result.suppressed = error.suppressed.map(e => diagnostic(e, depth + 1));
  if (JSON.stringify(result).length > 65536) {
    return {type: result.type, code: result.code, stage: result.stage, message: result.message.slice(0, 4096),
      diagnosticPrefix: JSON.stringify(result).slice(0, 60000), truncated: true};
  }
  return result;
}

class CodexControlClient {
  constructor(endpoint, {timeoutMs = 15000} = {}) {
    if (typeof endpoint !== 'string' || !endpoint.startsWith('ws+unix:///'))
      throw failure('CONFIG_INVALID', 'Use a host-local Codex Unix socket; remote access uses authenticated SSH.');
    this.endpoint = endpoint;
    this.timeoutMs = timeoutMs;
    this.pending = new Map();
    this.sequence = 0;
  }
  async connect() {
    if (this.ready) return this.ready;
    this.ready = this.open().catch(error => { this.ready = null; throw error; });
    return this.ready;
  }
  async open() {
    const socket = this.socket = new WebSocket(this.endpoint, {handshakeTimeout: this.timeoutMs, maxPayload: 16 * 1024 * 1024});
    const rejectPending = error => {
      if (this.socket !== socket) return;
      this.ready = null;
      for (const pending of this.pending.values()) pending.reject(error);
      this.pending.clear();
    };
    socket.on('error', error => rejectPending(failure(
      ['EACCES', 'EPERM'].includes(error.code) ? 'PERMISSION_DENIED' : 'HOST_DISCONNECTED',
      'Cannot connect to the selected host Codex runtime.', error)));
    socket.on('close', () => rejectPending(failure('HOST_DISCONNECTED', 'Selected host Codex connection closed.')));
    socket.on('message', raw => {
      if (this.socket !== socket) return;
      let message;
      try { message = JSON.parse(raw); }
      catch (cause) { rejectPending(failure('PROTOCOL_ERROR', 'Invalid Codex JSON response.', cause)); socket.terminate(); return; }
      if (message.method && message.id != null) {
        // Never auto-approve execution or synthesize user answers. Other Codex clients
        // can own interactive review; this adapter explicitly declines unsupported requests.
        socket.send(JSON.stringify({id: message.id, error: {code: -32601,
          message: 'Remodex AI tools cannot answer approvals or user questions. Open this thread in Codex.'}}));
        return;
      }
      const pending = this.pending.get(message.id);
      if (!pending) return;
      this.pending.delete(message.id);
      if (message.error) {
        const cause = Object.assign(new Error(message.error.message), {code: message.error.code, data: message.error.data});
        pending.reject(failure(message.error.code === -32601 ? 'CLIENT_UNSUPPORTED' : 'CODEX_REJECTED', cause.message, cause));
      } else pending.resolve(message.result);
    });
    await new Promise((resolve, reject) => {
      socket.once('open', resolve);
      socket.once('error', cause => reject(failure(['EACCES','EPERM'].includes(cause.code) ? 'PERMISSION_DENIED' : 'HOST_DISCONNECTED',
        'Cannot open the selected host Codex socket.', cause)));
      socket.once('close', () => reject(failure('HOST_DISCONNECTED', 'Codex disconnected during initialization.')));
    });
    const result = await this.raw('initialize', {clientInfo: {name: 'remodex_ai_sessions', version: '1.0.0'}, capabilities: {experimentalApi: true}});
    socket.send(JSON.stringify({method: 'initialized', params: {}}));
    this.info = result;
    return result;
  }
  raw(method, params) {
    if (this.socket?.readyState !== WebSocket.OPEN) return Promise.reject(failure('HOST_DISCONNECTED','Codex socket is not open.'));
    return new Promise((resolve, reject) => {
      const id = ++this.sequence;
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(Object.assign(failure('RPC_TIMEOUT', `Timed out awaiting ${method}; mutation outcome may be unknown.`), {stage: method}));
      }, this.timeoutMs);
      this.pending.set(id, {
        resolve: value => { clearTimeout(timer); resolve(value); },
        reject: error => { clearTimeout(timer); error.stage ??= method; reject(error); },
      });
      this.socket.send(JSON.stringify({id, method, params}), error => {
        if (error) { const p = this.pending.get(id); this.pending.delete(id); p?.reject(error); }
      });
    });
  }
  async request(method, params) { await this.connect(); return this.raw(method, params); }
  close() { this.socket?.close(); }
}

module.exports = {CodexControlClient, failure, diagnostic};
