// Shared ACP v1 client for the optional bridge provider and standalone probe.
const {EventEmitter} = require('node:events');
const path = require('node:path');
const {AcpStdioClient, acpError} = require('./acp-stdio-client');

class AntigravityAcpClient extends EventEmitter {
  constructor(options) {
    super();
    this.client = new AcpStdioClient(options);
    this.sessions = new Set();
    this.active = new Set();
    this.cancelled = new Set();
    this.permissions = new Map();
    this.client.on('notification', message => this.emit('notification', message));
    this.client.on('failure', error => {this.permissions.clear(); this.emit('failure', error);});
    this.client.on('request', (request, respond) => {
      if (request.method !== 'session/request_permission') {
        respond({error: {code: -32601, message: `Remodex does not implement ${request.method}`}});
        return;
      }
      // Reject requests outside the sessions this process explicitly opened.
      if (!this.sessions.has(request.params?.sessionId) || this.cancelled.has(request.params.sessionId)) {
        respond({result: {outcome: {outcome: 'cancelled'}}});
        return;
      }
      this.permissions.set(request.id, {params: request.params, respond});
      if (this.listenerCount('permission')) this.emit('permission', {id: request.id, ...request.params});
      else this.answerPermission(request.id, null);
    });
  }
  async initialize() {
    await this.client.start();
    this.info = await this.client.request('initialize', {
      protocolVersion: 1, clientInfo: {name: 'remodex-antigravity', version: '0.1.0'},
      clientCapabilities: {},
    });
    if (this.info?.protocolVersion !== 1) throw acpError('UNSUPPORTED_VERSION', 'Remodex supports ACP v1 only', 'initialize', undefined, this.info);
    return this.info;
  }
  supports(feature) {
    const caps = this.info?.agentCapabilities || {};
    return feature === 'load' ? caps.loadSession === true : caps.sessionCapabilities?.[feature] != null;
  }
  requireSession(sessionId) {
    if (!this.sessions.has(sessionId)) throw acpError('UNKNOWN_SESSION', 'Session is not opened by this client', 'session');
  }
  async newSession(cwd) {
    if (!path.isAbsolute(cwd)) throw acpError('INVALID_CWD', 'cwd must be absolute', 'session/new');
    const result = await this.client.request('session/new', {cwd, mcpServers: []});
    if (typeof result?.sessionId !== 'string' || !result.sessionId) throw acpError('PROTOCOL_ERROR', 'Missing sessionId', 'session/new');
    this.sessions.add(result.sessionId);
    return result;
  }
  async listSessions(params = {}) {
    if (!this.supports('list')) throw acpError('UNSUPPORTED_CAPABILITY', 'Agent did not advertise session/list', 'session/list');
    return this.client.request('session/list', params);
  }
  async restoreSession(sessionId, cwd, {replay = true} = {}) {
    const feature = replay ? 'load' : 'resume';
    const method = replay ? 'session/load' : 'session/resume';
    if (!this.supports(feature)) throw acpError('UNSUPPORTED_CAPABILITY', `Agent did not advertise ${method}`, method);
    if (!path.isAbsolute(cwd)) throw acpError('INVALID_CWD', 'cwd must be absolute', method);
    const result = await this.client.request(method, {sessionId, cwd, mcpServers: []});
    this.sessions.add(sessionId);
    return result;
  }
  async prompt(sessionId, text, {timeoutMs = 90000, signal} = {}) {
    this.requireSession(sessionId);
    if (signal?.aborted) throw signal.reason || new DOMException('Cancelled', 'AbortError');
    if (this.active.has(sessionId)) throw acpError('SESSION_BUSY', 'ACP client allows one prompt per session', 'session/prompt');
    this.active.add(sessionId);
    this.cancelled.delete(sessionId);
    let cancellationFailure, primary;
    const cancel = () => {try {this.cancel(sessionId);} catch (error) {cancellationFailure = error;}};
    signal?.addEventListener('abort', cancel, {once: true});
    try {
      const result = await this.client.request('session/prompt', {sessionId, prompt: Array.isArray(text) ? text : [{type: 'text', text}]}, {timeoutMs});
      if (signal?.aborted) throw signal.reason || new DOMException('Cancelled', 'AbortError');
      return result;
    } catch (error) {
      primary = error;
      if (signal?.aborted) {
        const reason = signal.reason || new DOMException('Cancelled', 'AbortError');
        if (reason !== error) (reason.suppressed ||= []).push(error);
        if (cancellationFailure) (reason.suppressed ||= []).push(cancellationFailure);
        primary = reason;
        throw reason;
      }
      if (error.code === 'RPC_TIMEOUT') {
        try {this.cancel(sessionId);} catch (secondary) {(error.suppressed ||= []).push(secondary);}
      }
      throw error;
    } finally {
      signal?.removeEventListener('abort', cancel);
      this.active.delete(sessionId);
      // Transport failure has already discarded pending server requests.
      if (!this.client.failure) {
        try {this.cancelPermissions(sessionId);} catch (cleanup) {
          if (primary) (primary.suppressed ||= []).push(cleanup);
          else throw cleanup;
        }
      }
      if (cancellationFailure) this.emit('failure', cancellationFailure);
    }
  }
  answerPermission(id, optionId) {
    const pending = this.permissions.get(id);
    if (!pending) throw acpError('STALE_PERMISSION', 'Permission request no longer pending', 'session/request_permission');
    if (optionId != null && !pending.params.options?.some(x => x.optionId === optionId)) throw acpError('INVALID_OPTION', 'Unknown permission option', 'session/request_permission');
    this.permissions.delete(id);
    return pending.respond({result: {outcome: optionId == null ? {outcome: 'cancelled'} : {outcome: 'selected', optionId}}});
  }
  cancelPermissions(sessionId) {
    for (const [id, pending] of this.permissions) if (pending.params.sessionId === sessionId) this.answerPermission(id, null);
  }
  cancel(sessionId) {
    this.requireSession(sessionId);
    this.cancelled.add(sessionId);
    this.client.notify('session/cancel', {sessionId});
    this.cancelPermissions(sessionId);
  }
  async close() {
    for (const id of this.active) {try {this.cancel(id);} catch (error) {this.emit('failure', error);}}
    await this.client.close();
  }
}
module.exports = {AntigravityAcpClient};
