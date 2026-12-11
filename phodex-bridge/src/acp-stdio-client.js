// Bounded ACP v1 stdio transport for the optional Antigravity provider and probe.
// No retries: a timeout or disconnect can leave a mutation's outcome unknown.
const {spawn} = require('node:child_process');
const {EventEmitter} = require('node:events');

function acpError(code, message, stage, cause, data) {
  return Object.assign(new Error(message, cause ? {cause} : undefined), {code, stage, ...(data !== undefined ? {data} : {})});
}

class AcpStdioClient extends EventEmitter {
  constructor({command, args = ['acp'], cwd, env = process.env, timeoutMs = 30000, maxFrameBytes = 2 * 1024 * 1024}) {
    super();
    Object.assign(this, {command, args, cwd, env, timeoutMs, maxFrameBytes});
    this.pending = new Map();
    this.sequence = 0;
    this.stderr = '';
    this.stderrTruncated = false;
    this.buffer = '';
    this.serverRequests = new Set();
  }
  async start() {
    if (this.child) throw acpError('ALREADY_STARTED', 'ACP client already started', 'spawn');
    const child = this.child = spawn(this.command, this.args, {
      cwd: this.cwd, env: this.env, shell: false, stdio: ['pipe', 'pipe', 'pipe'],
    });
    this.closed = new Promise(resolve => child.once('close', (exitCode, signal) => {
      if (this.buffer.trim() && !this.failure) this.fail(acpError('PROTOCOL_ERROR', 'Incomplete ACP frame at EOF', 'decode'));
      const details = {exitCode, signal, stderr: this.stderr, stderrTruncated: this.stderrTruncated};
      if (this.failure) this.failure.data = {...this.failure.data, process: details};
      else this.fail(acpError('PROCESS_CLOSED', 'ACP process closed', 'process', undefined, details));
      this.processClosed = true;
      this.emit('closed', details);
      resolve(details);
    }));
    child.stderr.setEncoding('utf8');
    child.stderr.on('data', chunk => {
      this.stderr += chunk;
      if (Buffer.byteLength(this.stderr) > 65536) {
        this.stderr = Buffer.from(this.stderr).subarray(-65536).toString('utf8');
        this.stderrTruncated = true;
      }
    });
    child.stdout.setEncoding('utf8');
    child.stdout.on('data', chunk => {
      if (this.failure) return;
      this.buffer += chunk;
      let offset;
      while ((offset = this.buffer.indexOf('\n')) >= 0) {
        const line = this.buffer.slice(0, offset);
        this.buffer = this.buffer.slice(offset + 1);
        if (Buffer.byteLength(line) > this.maxFrameBytes) { this.protocolFailure('ACP frame exceeds limit'); return; }
        if (!line.trim()) continue;
        try { this.receive(JSON.parse(line)); }
        catch (cause) { this.protocolFailure('Invalid ACP JSON-RPC frame', cause); return; }
      }
      if (Buffer.byteLength(this.buffer) > this.maxFrameBytes) this.protocolFailure('ACP frame exceeds limit');
    });
    child.stdin.on('error', cause => this.fail(acpError('WRITE_FAILED', 'ACP stdin failed', 'write', cause)));
    child.stdout.on('error', cause => this.fail(acpError('READ_FAILED', 'ACP stdout failed', 'read', cause)));
    child.stderr.on('error', cause => this.fail(acpError('READ_FAILED', 'ACP stderr failed', 'stderr', cause)));
    child.on('error', cause => this.fail(acpError('SPAWN_FAILED', 'Cannot start ACP process', 'spawn', cause)));
    await new Promise((resolve, reject) => { child.once('spawn', resolve); child.once('error', reject); }).catch(cause => {
      throw this.failure || acpError('SPAWN_FAILED', 'Cannot start ACP process', 'spawn', cause);
    });
  }
  fail(error) {
    if (this.failure) {
      if (this.failure !== error) (this.failure.suppressed ||= []).push(error);
      return;
    }
    this.failure = error;
    for (const [id, request] of this.pending) {
      request.reject(acpError(error.code, error.message, request.method, error, {requestId: id, outcome: 'unknown'}));
    }
    this.pending.clear();
    this.serverRequests.clear();
    this.emit('failure', error);
  }
  protocolFailure(message, cause) {
    this.fail(acpError('PROTOCOL_ERROR', message, 'decode', cause));
    this.child.kill('SIGTERM');
  }
  receive(message) {
    if (!message || typeof message !== 'object' || Array.isArray(message) || message.jsonrpc !== '2.0') throw new Error('Expected JSON-RPC 2.0 object');
    if (typeof message.method === 'string') {
      if (message.id != null) {
        if (this.serverRequests.has(message.id)) throw new Error('Duplicate server request id');
        this.serverRequests.add(message.id);
        const respond = response => {
          if (!this.serverRequests.delete(message.id) || this.failure) return false;
          this.write({jsonrpc: '2.0', id: message.id, ...response});
          return true;
        };
        if (this.listenerCount('request')) this.emit('request', message, respond);
        else respond({error: {code: -32601, message: 'Client does not support this method'}});
      } else this.emit('notification', message);
      return;
    }
    if (message.id == null || (Object.hasOwn(message, 'result') === Object.hasOwn(message, 'error'))) throw new Error('Invalid response envelope');
    const request = this.pending.get(message.id);
    if (!request) { this.emit('lateResponse', {id: message.id}); return; }
    this.pending.delete(message.id);
    if (message.error) {
      const cause = Object.assign(new Error(message.error.message || 'ACP RPC error'), {name: 'AcpRemoteError', code: message.error.code, data: message.error.data});
      request.reject(acpError(cause.code, cause.message, request.method, cause, {requestId: message.id, remote: message.error}));
    } else request.resolve(message.result);
  }
  write(message) {
    if (this.failure) throw this.failure;
    if (!this.child || this.child.stdin.destroyed) throw acpError('NOT_CONNECTED', 'ACP is not connected', 'write');
    const frame = JSON.stringify(message) + '\n';
    if (Buffer.byteLength(frame) > this.maxFrameBytes) throw acpError('FRAME_TOO_LARGE', 'Outgoing ACP frame exceeds limit', 'write');
    this.child.stdin.write(frame, cause => { if (cause) this.fail(acpError('WRITE_FAILED', 'Cannot write ACP frame', 'write', cause)); });
  }
  request(method, params = {}, {timeoutMs = this.timeoutMs} = {}) {
    if (this.failure) return Promise.reject(this.failure);
    return new Promise((resolve, reject) => {
      const id = ++this.sequence;
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(acpError('RPC_TIMEOUT', `Timed out waiting for ${method}; outcome unknown`, method, undefined, {requestId: id, timeoutMs, outcome: 'unknown'}));
      }, timeoutMs);
      this.pending.set(id, {method, resolve: v => {clearTimeout(timer); resolve(v);}, reject: e => {clearTimeout(timer); reject(e);}});
      try { this.write({jsonrpc: '2.0', id, method, params}); }
      catch (error) { this.pending.get(id)?.reject(acpError(error.code, error.message, method, error)); this.pending.delete(id); }
    });
  }
  notify(method, params) { this.write({jsonrpc: '2.0', method, params}); }
  async close() {
    if (!this.child || this.processClosed) return;
    this.child.stdin.end();
    const term = setTimeout(() => this.child.kill('SIGTERM'), 1000);
    const kill = setTimeout(() => this.child.kill('SIGKILL'), 2500);
    try { return await this.closed; } finally {clearTimeout(term); clearTimeout(kill);}
  }
}
module.exports = {AcpStdioClient, acpError};
