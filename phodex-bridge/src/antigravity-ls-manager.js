// Manages automatic language_server <-> language_server per-session handoff for Antigravity Desktop:
// - Always prefers the official Desktop/Hub language_server (discovered via daemon/ls_*.json).
// - Tracks the official client's lsVersion so any bridge-managed private language_server boots
//   with the exact matching binary & --override_ide_version (falling back to newest semver in bin/).
// - Per-session handoff: when an official language_server appears, ALL idle sessions and new chats
//   immediately route to the official instance (<50ms). Only a session currently running an in-flight
//   turn on the private instance stays on the private instance until that turn finishes; once idle,
//   the private instance exits cleanly and LoadTrajectory is called on the official instance for every
//   modified cascade so Desktop reloads the latest state automatically.
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const net = require('node:net');
const {spawn} = require('node:child_process');
const {randomUUID} = require('node:crypto');
const {EventEmitter} = require('node:events');
const {discoverAliveOwners, readOwner, loadOwnerTrajectory, cancelOwnerCascade, normalizeNativeCatalog, normalizeCancelRow} = require('./antigravity-native-catalog');
const {acpError} = require('./acp-stdio-client');

const STAGE = 'antigravity/ls-manager';

function compareSemverDir(a, b) {
  const parse = s => (s.match(/(\d+)\.(\d+)\.(\d+)/) || [0, 0, 0, 0]).slice(1).map(Number);
  const pa = parse(a), pb = parse(b);
  for (let i = 0; i < 3; i++) if (pa[i] !== pb[i]) return pb[i] - pa[i];
  return b.localeCompare(a);
}

function extractVersionFromDir(dirName) {
  const m = String(dirName || '').match(/(\d+\.\d+\.\d+)/);
  return m ? m[1] : null;
}

function findLatestLanguageServerBinary({home = os.homedir(), env = process.env, preferredVersion = null} = {}) {
  const override = env.REMODEX_AGY_LS_BIN;
  if (override && fs.existsSync(override)) {
    return {binary: override, version: preferredVersion || extractVersionFromDir(path.basename(path.dirname(override)))};
  }
  const binRoot = path.join(home, '.antigravity-hub-server', 'bin');
  let entries;
  try { entries = fs.readdirSync(binRoot); } catch { return null; }
  const sorted = entries.sort(compareSemverDir);
  if (preferredVersion) {
    const exactMatch = sorted.find(dir => dir === preferredVersion || dir.startsWith(preferredVersion + '-'));
    if (exactMatch) {
      const candidate = path.join(binRoot, exactMatch, 'language_server');
      try {
        fs.accessSync(candidate, fs.constants.X_OK);
        return {binary: candidate, version: extractVersionFromDir(exactMatch) || preferredVersion};
      } catch {}
    }
  }
  for (const dir of sorted) {
    const candidate = path.join(binRoot, dir, 'language_server');
    try {
      fs.accessSync(candidate, fs.constants.X_OK);
      return {binary: candidate, version: extractVersionFromDir(dir)};
    } catch {}
  }
  return null;
}

function readLastObservedOfficialVersion(daemonDir) {
  try {
    const files = fs.readdirSync(daemonDir)
      .filter(f => /^ls_[\w-]+\.json$/.test(f))
      .map(f => {
        const full = path.join(daemonDir, f);
        return {full, mtime: fs.statSync(full).mtimeMs};
      })
      .sort((a, b) => b.mtime - a.mtime);
    for (const {full} of files) {
      try {
        const parsed = JSON.parse(fs.readFileSync(full, 'utf8'));
        if (typeof parsed?.lsVersion === 'string' && parsed.lsVersion.trim()) {
          return parsed.lsVersion.trim();
        }
      } catch {}
    }
  } catch {}
  return null;
}

function reserveLoopbackPort() {
  return new Promise((resolve, reject) => {
    const srv = net.createServer();
    srv.unref();
    srv.on('error', reject);
    srv.listen(0, '127.0.0.1', () => {
      const port = srv.address().port;
      srv.close(err => (err ? reject(err) : resolve(port)));
    });
  });
}

function createLanguageServerManager({
  appDataDir = 'antigravity',
  home = os.homedir(),
  env = process.env,
  daemonDir = path.join(home, '.gemini', appDataDir, 'daemon'),
  isAlive = pid => process.kill(pid, 0),
  read = readOwner,
  loadTrajectory = loadOwnerTrajectory,
  cancelCascade = cancelOwnerCascade,
  findBinary = ({preferredVersion} = {}) => findLatestLanguageServerBinary({home, env, preferredVersion}),
  spawnProcess = spawn,
  allocatePort = reserveLoopbackPort,
  onError = () => {},
  readyTimeoutMs = 10000,
  handoffPollMs = 150,
  rehydrateRetryMs = 200,
  rehydrateMaxAttempts = 3,
  enableWatch = true,
} = {}) {
  const emitter = new EventEmitter();
  let privateInstance = null; // {proc, owner: {pid, httpPort, csrfToken, lsVersion, managed: true}, exitPromise}
  let startingPrivate = null;
  let handoffPromise = null;
  let watcher = null;
  let watchTimer = null;
  let shuttingDown = false;
  let lastOfficialVersion = readLastObservedOfficialVersion(daemonDir);
  const dirtyCascadeIds = new Set();
  const drainingActiveSessions = new Set();

  function publicOwner(o) {
    if (!o) return null;
    return {pid: o.pid, httpPort: o.httpPort, lsVersion: o.lsVersion || null, managed: Boolean(o.managed)};
  }

  function getOfficialOwners() {
    const list = discoverAliveOwners({daemonDir, isAlive, stage: STAGE}) || [];
    for (const o of list) {
      if (o.lsVersion) lastOfficialVersion = o.lsVersion;
    }
    return list.map(o => ({...o, managed: false}));
  }

  function isPrivateAlive() {
    if (!privateInstance) return false;
    try {
      isAlive(privateInstance.owner.pid);
      return true;
    } catch {
      privateInstance = null;
      drainingActiveSessions.clear();
      return false;
    }
  }

  async function stopPrivateInstance() {
    const inst = privateInstance;
    if (!inst) return;
    privateInstance = null;
    drainingActiveSessions.clear();
    try { inst.proc.kill('SIGTERM'); } catch {}
    await Promise.race([
      inst.exitPromise,
      new Promise(resolve => setTimeout(() => {
        try { inst.proc.kill('SIGKILL'); } catch {}
        resolve();
      }, 3000)),
    ]);
  }

  async function rehydrateOnOfficial(officialOwner, expectedByCascade) {
    const converged = [];
    for (const [cascadeId, expectedStepCount] of expectedByCascade.entries()) {
      let ok = false;
      let lastError = null;
      let observedStepCount = null;
      for (let attempt = 1; attempt <= rehydrateMaxAttempts && !shuttingDown; attempt++) {
        try {
          const before = normalizeCancelRow(await read(officialOwner, {timeoutMs: 3000}), cascadeId);
          // Never disrupt a session that Desktop has already actively started.
          if (before?.status === 'active') {
            ok = true;
            break;
          }
          await loadTrajectory(officialOwner, cascadeId, {timeoutMs: 5000});
          const after = normalizeCancelRow(await read(officialOwner, {timeoutMs: 3000}), cascadeId);
          observedStepCount = after?.stepCount ?? null;
          if (expectedStepCount == null || (observedStepCount != null && observedStepCount >= expectedStepCount)) {
            ok = true;
            converged.push(cascadeId);
            break;
          }
        } catch (error) {
          lastError = error;
        }
        if (attempt < rehydrateMaxAttempts && rehydrateRetryMs > 0) {
          await new Promise(r => setTimeout(r, rehydrateRetryMs));
        }
      }
      if (!ok && !shuttingDown) {
        onError(acpError('HANDOFF_REHYDRATE_LAGGED', 'Official Antigravity language_server did not converge to the flushed step count after handoff',
          STAGE, lastError || undefined, {cascadeId, expectedStepCount, observedStepCount}));
      }
    }
    return converged;
  }

  async function inspectPrivateCatalog(inst) {
    const catalog = normalizeNativeCatalog(await read(inst.owner, {timeoutMs: 3000}));
    const activeIds = catalog.sessions.filter(s => s.status === 'active').map(s => s.sessionId);
    drainingActiveSessions.clear();
    for (const id of activeIds) drainingActiveSessions.add(id);
    return {catalog, activeIds};
  }

  async function performHandoffToOfficial() {
    if (handoffPromise) return handoffPromise;
    handoffPromise = (async () => {
      if (!isPrivateAlive()) return;
      const officialOwners = getOfficialOwners();
      if (!officialOwners.length) return;
      const official = officialOwners[0];

      // Verify official owner is actually accepting HTTP requests before handing off.
      // Desktop may write ls_*.json slightly before its loopback HTTP port finishes binding.
      let officialData;
      for (let probe = 1; probe <= 5 && !shuttingDown; probe++) {
        try {
          officialData = await read(official, {timeoutMs: 3000});
          break;
        } catch {
          try { isAlive(official.pid); } catch { return; }
          if (probe === 5) return;
          await new Promise(r => setTimeout(r, handoffPollMs));
        }
      }
      if (!officialData || shuttingDown) return;

      const inst = privateInstance;
      let activeIds = [];
      const expectedStepCounts = new Map();
      const captureExpectedSteps = catalog => {
        for (const id of dirtyCascadeIds) {
          const row = catalog?.sessions?.find(s => s.sessionId === id);
          if (row && Number.isInteger(row.stepCount)) {
            expectedStepCounts.set(id, Math.max(expectedStepCounts.get(id) || 0, row.stepCount));
          } else if (!expectedStepCounts.has(id)) {
            expectedStepCounts.set(id, null);
          }
        }
      };

      try {
        const snap = await inspectPrivateCatalog(inst);
        activeIds = snap.activeIds;
        captureExpectedSteps(snap.catalog);
      } catch {
        activeIds = [];
      }

      if (activeIds.length) {
        emitter.emit('ownerChanged', {mode: 'handoff', owner: publicOwner(official), drainingSessions: [...activeIds], rehydrated: []});
      }

      const cancelledForConflict = new Set();
      // Wait only for the active session(s) on private LS to finish & flush to disk.
      // If Desktop activates the same session mid-handoff, immediately yield by cancelling it on private LS.
      while (activeIds.length && inst && privateInstance === inst && isPrivateAlive() && !shuttingDown) {
        for (const id of activeIds) {
          if (cancelledForConflict.has(id)) continue;
          try {
            const officialRow = normalizeCancelRow(officialData, id);
            if (officialRow?.status === 'active') {
              cancelledForConflict.add(id);
              await cancelCascade(inst.owner, id, {timeoutMs: 3000});
            }
          } catch (error) {
            onError(error);
          }
        }
        await new Promise(r => setTimeout(r, handoffPollMs));
        try {
          const [snap, nextOfficial] = await Promise.all([
            inspectPrivateCatalog(inst),
            read(official, {timeoutMs: 3000}).catch(() => officialData),
          ]);
          officialData = nextOfficial;
          activeIds = snap.activeIds;
          captureExpectedSteps(snap.catalog);
        } catch {
          break;
        }
      }

      // Final snapshot right before shutdown so expected stepCounts reflect completed turns.
      if (inst && privateInstance === inst && isPrivateAlive() && dirtyCascadeIds.size) {
        try {
          const finalSnap = await inspectPrivateCatalog(inst);
          captureExpectedSteps(finalSnap.catalog);
        } catch {}
      }
      for (const id of dirtyCascadeIds) if (!expectedStepCounts.has(id)) expectedStepCounts.set(id, null);
      for (const id of cancelledForConflict) expectedStepCounts.delete(id);
      dirtyCascadeIds.clear();

      // Always wait for private LS to exit completely (OS flushes & closes .pb files) BEFORE LoadTrajectory!
      await stopPrivateInstance();
      let rehydrated = [];
      if (!shuttingDown && expectedStepCounts.size) {
        rehydrated = await rehydrateOnOfficial(official, expectedStepCounts);
      }
      emitter.emit('ownerChanged', {mode: 'official', owner: publicOwner(official), rehydrated});
    })().finally(() => { handoffPromise = null; });
    return handoffPromise;
  }

  async function startPrivateInstance() {
    if (shuttingDown) return null;
    if (isPrivateAlive()) return privateInstance.owner;
    if (startingPrivate) return startingPrivate;
    startingPrivate = (async () => {
      const resolved = findBinary({preferredVersion: lastOfficialVersion});
      const bin = typeof resolved === 'string' ? resolved : resolved?.binary;
      const version = typeof resolved === 'string' ? lastOfficialVersion : (resolved?.version || lastOfficialVersion);
      if (!bin) return null;
      const port = await allocatePort();
      const csrfToken = randomUUID();
      const args = [
        '--standalone',
        '--persistent_mode=false',
        '--override_ide_name', 'antigravity',
        '--subclient_type', 'hub',
        ...(version ? ['--override_ide_version', version] : []),
        '--override_user_agent_name', 'antigravity',
        '--http_server_port', String(port),
        '--https_server_port', '0',
        '--csrf_token', csrfToken,
        '--app_data_dir', appDataDir,
        '--api_server_url', 'https://generativelanguage.googleapis.com',
        '--cloud_code_endpoint', 'https://daily-cloudcode-pa.googleapis.com',
      ];
      const proc = spawnProcess(bin, args, {
        env: {...env},
        stdio: ['ignore', 'ignore', 'pipe'],
        windowsHide: true,
      });
      let stderrTail = '';
      proc.stderr?.on('data', chunk => {
        stderrTail = (stderrTail + chunk.toString('utf8')).slice(-4096);
      });
      const exitPromise = new Promise(resolve => {
        proc.once('exit', (code, signal) => {
          if (privateInstance?.proc === proc) { privateInstance = null; drainingActiveSessions.clear(); }
          resolve({code, signal});
        });
        proc.once('error', () => {
          if (privateInstance?.proc === proc) { privateInstance = null; drainingActiveSessions.clear(); }
          resolve({code: -1});
        });
      });
      const owner = {pid: proc.pid, httpPort: port, csrfToken, lsVersion: version || null, managed: true};
      const deadline = Date.now() + readyTimeoutMs;
      let ready = false;
      while (Date.now() < deadline && !shuttingDown) {
        if (proc.exitCode != null) break;
        try {
          await read(owner, {timeoutMs: 1000});
          ready = true;
          break;
        } catch {
          await new Promise(r => setTimeout(r, 120));
        }
      }
      if (!ready || shuttingDown) {
        try { proc.kill('SIGTERM'); } catch {}
        await exitPromise;
        if (shuttingDown) return null;
        const safeStderr = csrfToken ? stderrTail.split(csrfToken).join('[redacted]') : stderrTail;
        throw acpError('PRIVATE_LS_START_FAILED', 'Managed Antigravity language_server did not become ready', STAGE, undefined, {stderr: safeStderr});
      }
      privateInstance = {proc, owner, exitPromise};
      if (getOfficialOwners().length) {
        setImmediate(() => { performHandoffToOfficial().catch(onError); });
      } else {
        emitter.emit('ownerChanged', {mode: 'private', owner: publicOwner(owner)});
      }
      return owner;
    })().finally(() => { startingPrivate = null; });
    return startingPrivate;
  }

  function startWatchingDaemonDir() {
    if (!enableWatch || watcher || shuttingDown) return;
    try {
      if (!fs.existsSync(daemonDir)) return;
      watcher = fs.watch(daemonDir, (_event, filename) => {
        if (filename && !/^ls_[\w-]+\.json$/.test(filename)) return;
        if (watchTimer) clearTimeout(watchTimer);
        watchTimer = setTimeout(() => {
          watchTimer = null;
          if (shuttingDown) return;
          const official = getOfficialOwners();
          if (official.length && isPrivateAlive()) {
            performHandoffToOfficial().catch(onError);
          } else if (official.length) {
            emitter.emit('ownerChanged', {mode: 'official', owner: publicOwner(official[0]), rehydrated: []});
          }
        }, 80);
        watchTimer.unref?.();
      });
      watcher.unref?.();
      watcher.on('error', () => {
        try { watcher?.close(); } catch {}
        watcher = null;
      });
    } catch {}
  }

  startWatchingDaemonDir();

  return {
    on: (...args) => emitter.on(...args),
    off: (...args) => emitter.off(...args),
    markDirty(cascadeId) {
      if (typeof cascadeId === 'string' && cascadeId && isPrivateAlive()) {
        dirtyCascadeIds.add(cascadeId);
      }
    },
    getLastOfficialVersion() { return lastOfficialVersion; },
    getMode() {
      if (getOfficialOwners().length) return isPrivateAlive() ? 'handoff' : 'official';
      if (isPrivateAlive()) return 'private';
      return 'none';
    },
    async getOwners({allowStartPrivate = false, sessionId = null, forWrite = false, forCatalog = false} = {}) {
      if (shuttingDown) return [];
      startWatchingDaemonDir();
      const official = getOfficialOwners();
      if (official.length) {
        if (isPrivateAlive()) {
          // Ensure handoff is running in background.
          const handoff = performHandoffToOfficial();
          // Inspect active draining sessions once if handoff just started.
          if (!drainingActiveSessions.size && privateInstance) {
            try { await inspectPrivateCatalog(privateInstance); } catch {}
          }
          if (forCatalog && drainingActiveSessions.size && isPrivateAlive()) {
            // Merge BOTH official & private snapshots during handoff so draining active sessions
            // never flicker to false IDLE on mobile!
            return [...official, privateInstance.owner];
          }
          if (sessionId && (drainingActiveSessions.has(sessionId) || dirtyCascadeIds.has(sessionId))) {
            if (forWrite) {
              // Wait for private LS to finish & rehydrate this session on official before writing.
              await handoff;
              return official;
            }
            // Reads/stops/approvals for a draining or dirty session still reach private LS until rehydrated!
            return isPrivateAlive() ? [privateInstance.owner] : official;
          }
          if (!drainingActiveSessions.size) {
            // Private LS is idle: complete immediate handoff so official LS has rehydrated dirty cascades.
            await handoff;
            return official;
          }
          // Per-session handoff: idle sessions & new chats immediately use official LS (<50ms)!
          return official;
        }
        return official;
      }
      if (isPrivateAlive()) return [privateInstance.owner];
      if (!allowStartPrivate) return [];
      const started = await startPrivateInstance();
      if (!started) return [];
      const officialAfter = getOfficialOwners();
      if (officialAfter.length) {
        await performHandoffToOfficial();
        return officialAfter;
      }
      return [started];
    },
    async shutdown() {
      shuttingDown = true;
      if (watchTimer) { clearTimeout(watchTimer); watchTimer = null; }
      if (watcher) { try { watcher.close(); } catch {} watcher = null; }
      await stopPrivateInstance();
    },
  };
}

module.exports = {createLanguageServerManager, findLatestLanguageServerBinary, compareSemverDir, extractVersionFromDir};
