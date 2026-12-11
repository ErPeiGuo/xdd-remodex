// Official CLI commands only. Authentication remains in agy's own protected store.
const {execFile} = require('node:child_process');
const {acpError} = require('./acp-stdio-client');

function readCliJson(command, operation, {env = process.env, timeout = 20000} = {}) {
  return new Promise((resolve, reject) => {
    execFile(command, ['--output-format', 'json', operation],
      {env, timeout, maxBuffer: 2 * 1024 * 1024, windowsHide: true}, (cause, stdout, stderr) => {
        if (cause) return reject(acpError('AGY_COMMAND_FAILED', `agy ${operation}: ${cause.message}`,
          operation, cause, {stderr: stderr.slice(-65536), truncated: stderr.length > 65536}));
        let result;
        try { result = JSON.parse(stdout); }
        catch (cause) { return reject(acpError('PROTOCOL_ERROR', `agy ${operation} returned invalid JSON`, operation, cause)); }
        if (result.status !== 'SUCCESS' || !result.command?.data) {
          return reject(acpError('AGY_COMMAND_REJECTED', result.response || `agy ${operation} failed`, operation, undefined, result));
        }
        resolve(result.command.data);
      });
  });
}

function normalizeQuota(data) {
  if (!Array.isArray(data?.groups)) throw acpError('PROTOCOL_ERROR', 'agy usage omitted groups', 'usage');
  return data.groups.map(group => {
    if (typeof group.name !== 'string' || !Array.isArray(group.buckets)) {
      throw acpError('PROTOCOL_ERROR', 'Invalid agy quota group', 'usage');
    }
    return {name: group.name, description: group.description || '', buckets: group.buckets.map(bucket => {
      const remaining = bucket.remaining_fraction;
      if (typeof remaining !== 'number' || !Number.isFinite(remaining) || remaining < 0 || remaining > 1) {
        throw acpError('PROTOCOL_ERROR', 'Invalid agy remaining_fraction', 'usage', undefined, {bucketId: bucket.id});
      }
      const reset = Date.parse(bucket.reset_time);
      if (!Number.isFinite(reset)) throw acpError('PROTOCOL_ERROR', 'Invalid agy reset_time', 'usage');
      return {id: bucket.id, name: bucket.name, window: bucket.window, remainingFraction: remaining,
        resetAt: reset > 0 ? new Date(reset).toISOString() : null};
    })};
  });
}

function createAntigravityAccount({command, env, read = readCliJson, modelsCacheTtlMs = 60_000}) {
  const pending = new Map();
  let cachedModels = null, cachedModelsAt = 0;
  // Coalesce simultaneous reads, but a manual refresh always gets fresh CLI data.
  function query(operation) {
    if (!command) return Promise.reject(acpError('AGY_DISABLED', 'Configure REMODEX_AGY_BIN to enable Antigravity', operation));
    if (!pending.has(operation)) pending.set(operation, Promise.resolve().then(() => read(command, operation, {env}))
      .finally(() => pending.delete(operation)));
    return pending.get(operation);
  }
  return {
    async models() {
      if (!command) return {data: [], enabled: false};
      if (cachedModels && modelsCacheTtlMs > 0 && Date.now() - cachedModelsAt < modelsCacheTtlMs) return cachedModels;
      const data = await query('models');
      if (!Array.isArray(data.models) || data.models.some(m => typeof m.id !== 'string' || !m.id || typeof m.label !== 'string')) {
        throw acpError('PROTOCOL_ERROR', 'Invalid agy models response', 'models');
      }
      const normalized = {enabled: true, data: data.models.map(m => ({id: `antigravity/${m.id}`, model: `antigravity/${m.id}`,
        displayName: m.label, runtimeProvider: 'antigravity', description: '', isDefault: false,
        supportedReasoningEfforts: [], defaultReasoningEffort: null}))};
      cachedModels = normalized;
      cachedModelsAt = Date.now();
      return normalized;
    },
    async status() {
      if (!command) return {enabled: false, provider: 'antigravity'};
      return {enabled: true, provider: 'antigravity', authenticated: true, observedAt: new Date().toISOString(),
        accountSwitchSupported: false, groups: normalizeQuota(await query('usage'))};
    },
  };
}

module.exports = {createAntigravityAccount, normalizeQuota, readCliJson};
