const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const {EventEmitter} = require('node:events');
const {createLanguageServerManager, compareSemverDir} = require('../src/antigravity-ls-manager');

const row = (status = 'CASCADE_RUN_STATUS_IDLE') => ({
  summary: 'Test',
  status,
  lastModifiedTime: '2026-12-08T01:00:00Z',
  createdTime: '2026-12-08T00:00:00Z',
  workspaces: [{workspaceFolderAbsoluteUri: 'file:///projects/demo'}],
});

test('compareSemverDir prefers newest version', () => {
  assert.deepEqual(['2.37.0-x64', '2.38.0-x64', '2.100.0-x64'].sort(compareSemverDir), ['2.100.0-x64', '2.38.0-x64', '2.37.0-x64']);
});

test('language_server manager spawns private LS when desktop offline, waits for running turn on handoff, rehydrates official LS, and switches back when official exits', async t => {
  const daemonDir = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-ls-mgr-'));
  t.after(() => fs.rmSync(daemonDir, {recursive: true, force: true}));

  const alive = new Set();
  const isAlive = pid => { if (!alive.has(pid)) throw Object.assign(new Error('gone'), {code: 'ESRCH'}); };
  let nextPid = 5000;
  let privateStatus = 'CASCADE_RUN_STATUS_RUNNING';
  const spawnedArgs = [];
  const rehydrated = [];
  const events = [];

  const spawnProcess = (_bin, args) => {
    spawnedArgs.push(args);
    const pid = ++nextPid;
    alive.add(pid);
    const proc = new EventEmitter();
    proc.pid = pid;
    proc.exitCode = null;
    proc.stderr = new EventEmitter();
    proc.kill = () => {
      if (proc.exitCode != null) return;
      proc.exitCode = 0;
      alive.delete(pid);
      setImmediate(() => proc.emit('exit', 0, null));
    };
    return proc;
  };

  const mgr = createLanguageServerManager({
    daemonDir,
    isAlive,
    findBinary: ({preferredVersion} = {}) => ({binary: `/fake/${preferredVersion || '2.38.0'}/language_server`, version: preferredVersion || '2.38.0'}),
    spawnProcess,
    allocatePort: async () => 45001,
    read: async owner => ({
      trajectorySummaries: {
        'conv-dirty': row(owner.managed ? privateStatus : 'CASCADE_RUN_STATUS_IDLE'),
        'conv-idle': row('CASCADE_RUN_STATUS_IDLE'),
      },
    }),
    loadTrajectory: async (owner, cascadeId) => {
      rehydrated.push({port: owner.httpPort, cascadeId});
      return {};
    },
    handoffPollMs: 10,
    enableWatch: false,
  });
  t.after(() => mgr.shutdown());
  mgr.on('ownerChanged', e => events.push(e));

  // 1. Desktop offline -> starts private LS with --persistent_mode=false and --override_ide_version
  const owners1 = await mgr.getOwners({allowStartPrivate: true});
  assert.equal(owners1.length, 1);
  assert.equal(owners1[0].managed, true);
  assert.ok(spawnedArgs[0].includes('--persistent_mode=false'));
  assert.ok(spawnedArgs[0].includes('--override_ide_version'));
  assert.equal(mgr.getMode(), 'private');
  mgr.markDirty('conv-dirty');
  mgr.markDirty('conv-idle');

  // 2. Official Desktop (lsVersion 2.39.0) appears while conv-dirty is RUNNING on private LS:
  //    - Clean idle session conv-clean immediately routes to official LS (<50ms, no wait!)
  //    - Active session conv-dirty stays on private LS for read/stop until IDLE
  //    - Once conv-dirty becomes IDLE, private LS shuts down and official LS rehydrates both.
  alive.add(9001);
  fs.writeFileSync(path.join(daemonDir, 'ls_official.json'), JSON.stringify({pid: 9001, httpPort: 49001, csrfToken: 'official-tok', lsVersion: '2.39.0'}));
  const cleanSessionOwners = await mgr.getOwners({allowStartPrivate: true, sessionId: 'conv-clean'});
  assert.equal(cleanSessionOwners[0].httpPort, 49001, 'Clean idle session should immediately switch to official LS');
  const activeSessionOwners = await mgr.getOwners({allowStartPrivate: false, sessionId: 'conv-dirty'});
  assert.equal(activeSessionOwners[0].managed, true, 'Running session should remain on private LS until IDLE');
  assert.equal(mgr.getLastOfficialVersion(), '2.39.0');

  privateStatus = 'CASCADE_RUN_STATUS_IDLE';
  for (let i = 0; i < 40 && !events.some(e => e.mode === 'official'); i++) await new Promise(r => setTimeout(r, 10));
  assert.equal(alive.has(5001), false, 'Private LS should shut down once draining session reaches IDLE');
  assert.ok(rehydrated.some(r => r.port === 49001 && r.cascadeId === 'conv-idle'));
  assert.ok(rehydrated.some(r => r.port === 49001 && r.cascadeId === 'conv-dirty'));
  assert.equal(mgr.getMode(), 'official');

  // 3. Official Desktop exits -> spawns private LS matching last observed official version 2.39.0!
  alive.delete(9001);
  const owners3 = await mgr.getOwners({allowStartPrivate: true});
  assert.equal(owners3.length, 1);
  assert.equal(owners3[0].managed, true);
  assert.equal(owners3[0].pid, 5002);
  assert.equal(owners3[0].lsVersion, '2.39.0');
  assert.ok(spawnedArgs[1].includes('2.39.0'));
});

test('handoff merges catalog owners to avoid false idle, waits for private exit before verified LoadTrajectory retry, and yields on Desktop split-brain conflict', async t => {
  const daemonDir = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-ls-cons-'));
  t.after(() => fs.rmSync(daemonDir, {recursive: true, force: true}));

  const alive = new Set();
  const isAlive = pid => { if (!alive.has(pid)) throw Object.assign(new Error('gone'), {code: 'ESRCH'}); };
  let nextPid = 6000;
  let privateSteps = {
    'conv-a': {status: 'CASCADE_RUN_STATUS_RUNNING', stepCount: 10},
    'conv-b': {status: 'CASCADE_RUN_STATUS_RUNNING', stepCount: 4},
    'conv-dirty-idle': {status: 'CASCADE_RUN_STATUS_IDLE', stepCount: 8},
  };
  let officialSteps = {
    'conv-a': {status: 'CASCADE_RUN_STATUS_IDLE', stepCount: 6},
    'conv-b': {status: 'CASCADE_RUN_STATUS_IDLE', stepCount: 4},
    'conv-dirty-idle': {status: 'CASCADE_RUN_STATUS_IDLE', stepCount: 5},
  };
  const cancelledOnPrivate = [];
  let loadCalls = 0;
  let privateExitedBeforeLoad = true;
  const errors = [];

  const spawnProcess = () => {
    const pid = ++nextPid;
    alive.add(pid);
    const proc = new EventEmitter();
    proc.pid = pid;
    proc.exitCode = null;
    proc.stderr = new EventEmitter();
    proc.kill = () => {
      if (proc.exitCode != null) return;
      proc.exitCode = 0;
      alive.delete(pid);
      setImmediate(() => proc.emit('exit', 0, null));
    };
    return proc;
  };

  const mgr = createLanguageServerManager({
    daemonDir,
    isAlive,
    findBinary: () => ({binary: '/fake/2.38.0/language_server', version: '2.38.0'}),
    spawnProcess,
    allocatePort: async () => 46001,
    read: async owner => {
      const src = owner.managed ? privateSteps : officialSteps;
      return {
        trajectorySummaries: Object.fromEntries(
          Object.entries(src).map(([k, v]) => [k, {...row(v.status), stepCount: v.stepCount}]),
        ),
      };
    },
    cancelCascade: async (owner, cascadeId) => {
      cancelledOnPrivate.push({pid: owner.pid, cascadeId});
      privateSteps[cascadeId].status = 'CASCADE_RUN_STATUS_IDLE';
      return {};
    },
    loadTrajectory: async (_owner, cascadeId) => {
      if (alive.has(6001)) privateExitedBeforeLoad = false;
      loadCalls++;
      // Simulate official LS needing 2 attempts to converge stepCount from 6 -> 10 for conv-a,
      // and converging conv-dirty-idle on first attempt.
      if (cascadeId === 'conv-a' && loadCalls >= 2) {
        officialSteps['conv-a'].stepCount = 10;
      }
      if (cascadeId === 'conv-dirty-idle') {
        officialSteps['conv-dirty-idle'].stepCount = 8;
      }
      return {};
    },
    onError: e => errors.push(e),
    handoffPollMs: 10,
    rehydrateRetryMs: 10,
    rehydrateMaxAttempts: 3,
    enableWatch: false,
  });
  t.after(() => mgr.shutdown());

  await mgr.getOwners({allowStartPrivate: true});
  mgr.markDirty('conv-a');
  mgr.markDirty('conv-b');
  mgr.markDirty('conv-dirty-idle');

  // Official appears AND user activates conv-b directly on Desktop (split-brain risk!)
  alive.add(9100);
  officialSteps['conv-b'].status = 'CASCADE_RUN_STATUS_RUNNING';
  fs.writeFileSync(path.join(daemonDir, 'ls_official.json'), JSON.stringify({pid: 9100, httpPort: 49100, csrfToken: 'tok'}));

  // Safeguard 1: forCatalog returns BOTH [official, private] so conv-a never flickers to false IDLE!
  const catalogOwners = await mgr.getOwners({allowStartPrivate: true, forCatalog: true});
  assert.equal(catalogOwners.length, 2);
  // Dirty-but-idle session still reads from private until rehydrated, while clean session routes to official immediately!
  const dirtyReadOwners = await mgr.getOwners({allowStartPrivate: true, sessionId: 'conv-dirty-idle'});
  assert.equal(dirtyReadOwners[0].pid, 6001);
  const cleanOwners = await mgr.getOwners({allowStartPrivate: true, sessionId: 'conv-clean', forWrite: true});
  assert.equal(cleanOwners[0].pid, 9100);
  // Dirty-but-idle write waits for handoff & rehydration so it never writes to stale official state!
  let dirtyWriteResolved = false;
  const dirtyWritePromise = mgr.getOwners({allowStartPrivate: true, sessionId: 'conv-dirty-idle', forWrite: true}).then(o => {
    dirtyWriteResolved = true;
    return o;
  });
  await new Promise(r => setTimeout(r, 15));
  assert.equal(dirtyWriteResolved, false);

  // Finish conv-a on private; conv-b should be auto-cancelled on private due to Desktop conflict!
  setTimeout(() => { privateSteps['conv-a'].status = 'CASCADE_RUN_STATUS_IDLE'; }, 25);
  const dirtyWriteOwners = await dirtyWritePromise;
  assert.equal(dirtyWriteOwners[0].pid, 9100);
  assert.equal(alive.has(6001), false);
  assert.equal(officialSteps['conv-dirty-idle'].stepCount, 8);

  // Safeguard 2: LoadTrajectory only ran AFTER private LS exited, and retried until stepCount converged to 10!
  assert.equal(privateExitedBeforeLoad, true);
  assert.equal(officialSteps['conv-a'].stepCount, 10);
  // Safeguard 3: conv-b was cancelled on private LS because Desktop activated it, with zero errors!
  assert.deepEqual(cancelledOnPrivate, [{pid: 6001, cascadeId: 'conv-b'}]);
  assert.equal(errors.length, 0);
});
