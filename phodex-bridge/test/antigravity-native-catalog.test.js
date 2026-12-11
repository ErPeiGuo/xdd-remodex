const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const {createNativeCatalogReader, createNativeCanceller, createNativeStepReader, createNativeInteractionResponder, createNativeSessionStarter, createNativeMessageSender, resolveDesktopPlanModel, normalizeNativeCatalog, normalizeWaitingSteps, buildCascadeUserInteraction, readOwner, cancelOwnerCascade, extractActiveBackgroundConversationIds, filterAwaitedBackgroundTasksForRow} = require('../src/antigravity-native-catalog');
const {diagnostic} = require('../src/ai-session-rpc');
const row = (status = 'CASCADE_RUN_STATUS_RUNNING', extra = {}) => ({summary:'Same title', status,
  lastModifiedTime:'2026-12-07T08:00:00Z', createdTime:'2026-12-01T00:00:00Z',
  lastUserInputTime:'2026-12-07T07:00:00Z', lastUserInputStepIndex: 3, annotations:{lastUserViewTime:'2026-12-07T07:30:00Z'},
  workspaces:[{workspaceFolderAbsoluteUri:'file:///projects/a%20b'}], ...extra});
test('owner catalog uses explicit execution state and real visits, omits internal trajectories', () => {
  const r = normalizeNativeCatalog({trajectorySummaries:{
    a:row('CASCADE_RUN_STATUS_RUNNING'),
    b:row('CASCADE_RUN_STATUS_CANCELING'),
    c:row('CASCADE_RUN_STATUS_BUSY'),
    d:row('CASCADE_RUN_STATUS_IDLE'),
    e:row('future-state'),
    internal:{},
  }}).sessions;
  assert.deepEqual(r.map(s=>s.status),['active','active','active','idle','notLoaded']);
  assert.equal(r[0].recencyAt,Date.parse('2026-12-07T07:30:00Z'));
  assert.equal(r[0].cwd,'/projects/a b');
  assert.equal(r[0].lastUserInputStepIndex, 3);
  assert.throws(()=>normalizeNativeCatalog({}),{code:'PROTOCOL_ERROR',stage:'antigravity/native-catalog'});
  assert.throws(()=>normalizeNativeCatalog({trajectorySummaries:{a:{...row(),workspaces:[]}}}), e=>e.code==='PROTOCOL_ERROR' && !!e.cause && e.data.sessionId==='a');
});
test('owner discovery skips exited owners but preserves corrupt metadata diagnostics without credentials', async t => {
  const daemonDir = fs.mkdtempSync(path.join(os.tmpdir(),'agy-owner-'));t.after(()=>fs.rmSync(daemonDir,{recursive:true,force:true}));
  const file = path.join(daemonDir,'ls_fixture.json');
  const read = createNativeCatalogReader({daemonDir,isAlive:()=>{throw Object.assign(new Error('exited'),{code:'ESRCH'});}});
  fs.writeFileSync(file,JSON.stringify({pid:99999,httpPort:1234,csrfToken:'private-fixture-secret'}));
  assert.equal(await read(),null);
  fs.writeFileSync(file,'{"csrfToken":"private-fixture-secret", broken}');
  await assert.rejects(read(), e=> {
    assert.equal(e.code,'NATIVE_DISCOVERY_FAILED');assert.equal(e.cause.name,'SyntaxError');
    assert.ok(e.cause.stack);assert.match(e.cause.message,/redacted/);
    assert.equal(JSON.stringify(diagnostic(e)).includes('private-fixture-secret'),false);return true;
  });
});
test('loopback read authenticates, preserves HTTP/protocol/timeout causes, and bounds bodies', async t => {
  let mode='ok';
  const server=http.createServer((req,res)=>{
    assert.equal(req.headers['x-codeium-csrf-token'],'fixture-token');
    assert.equal(req.url,'/exa.language_server_pb.LanguageServerService/GetAllCascadeTrajectories');
    if(mode==='timeout') return;
    if(mode==='denied'){res.writeHead(403);res.end('denied '.repeat(1000));return;}
    res.end(mode==='invalid'?'bad json':JSON.stringify({trajectorySummaries:{a:row()}}));
  });
  await new Promise(r=>server.listen(0,'127.0.0.1',r));t.after(()=>{server.closeAllConnections();server.close();});
  const owner={httpPort:server.address().port,csrfToken:'fixture-token'};
  assert.ok((await readOwner(owner)).trajectorySummaries.a);
  mode='denied';await assert.rejects(readOwner(owner),e=>e.code==='NATIVE_HTTP_ERROR'&&e.data.httpStatus===403&&e.data.truncated&&e.data.body.length===4096);
  mode='invalid';await assert.rejects(readOwner(owner),e=>e.code==='PROTOCOL_ERROR'&&e.cause.name==='SyntaxError');
  mode='timeout';await assert.rejects(readOwner(owner,{timeoutMs:25}),e=>e.code==='RPC_TIMEOUT'&&e.cause.data.timeoutMs===25&&e.stage==='antigravity/native-catalog');
});

test('cancelOwnerCascade sends CancelCascadeInvocation with CSRF header and preserves auth/protocol/timeout/reset errors without leaking token', async t => {
  let mode = 'ok';
  const bodies = [];
  const server = http.createServer((req, res) => {
    assert.equal(req.headers['x-codeium-csrf-token'], 'secret-cancel-token');
    assert.equal(req.headers['connect-protocol-version'], '1');
    assert.equal(req.url, '/exa.language_server_pb.LanguageServerService/CancelCascadeInvocation');
    let raw = '';
    req.on('data', chunk => { raw += chunk; });
    req.on('end', () => {
      bodies.push(JSON.parse(raw));
      if (mode === 'timeout') return;
      if (mode === 'reset') { req.socket.destroy(); return; }
      if (mode === '401') { res.writeHead(401); res.end('unauthorized'); return; }
      if (mode === '403') { res.writeHead(403); res.end('forbidden '.repeat(600)); return; }
      if (mode === '500') { res.writeHead(500); res.end('boom'); return; }
      if (mode === 'invalid') { res.end('not json'); return; }
      res.end('{}');
    });
  });
  await new Promise(r => server.listen(0, '127.0.0.1', r));
  t.after(() => { server.closeAllConnections(); server.close(); });
  const owner = {httpPort: server.address().port, csrfToken: 'secret-cancel-token'};

  assert.deepEqual(await cancelOwnerCascade(owner, 'conv-123'), {});
  assert.deepEqual(bodies[0], {cascadeId: 'conv-123'});

  mode = '401';
  await assert.rejects(cancelOwnerCascade(owner, 'conv-123'), e => {
    assert.equal(e.code, 'NATIVE_AUTH_FAILED');
    assert.equal(e.stage, 'antigravity/native-cancel/submit');
    assert.equal(e.data.httpStatus, 401);
    assert.equal(e.data.authError, true);
    assert.equal(e.data.notSubmitted, undefined);
    assert.equal(JSON.stringify(diagnostic(e)).includes('secret-cancel-token'), false);
    return true;
  });

  mode = '403';
  await assert.rejects(cancelOwnerCascade(owner, 'conv-123'), e =>
    e.code === 'NATIVE_AUTH_FAILED' && e.data.httpStatus === 403 && e.data.truncated && e.data.body.length === 4096);

  mode = '500';
  await assert.rejects(cancelOwnerCascade(owner, 'conv-123'), e =>
    e.code === 'NATIVE_HTTP_ERROR' && e.data.httpStatus === 500 && e.stage === 'antigravity/native-cancel/submit');

  mode = 'invalid';
  await assert.rejects(cancelOwnerCascade(owner, 'conv-123'), e =>
    e.code === 'PROTOCOL_ERROR' && e.cause.name === 'SyntaxError' && e.stage === 'antigravity/native-cancel/submit');

  mode = 'timeout';
  await assert.rejects(cancelOwnerCascade(owner, 'conv-123', {timeoutMs: 25}), e =>
    e.code === 'RPC_TIMEOUT' && e.cause.data.outcomeUnknown === true && e.data.notSubmitted === undefined);

  mode = 'reset';
  await assert.rejects(cancelOwnerCascade(owner, 'conv-123'), e =>
    e.stage === 'antigravity/native-cancel/submit' && !!e.cause && e.data.notSubmitted === undefined);
});

test('createNativeCanceller targets only the unique active owner, handles multi-owner ambiguity, generation guard, exit and bounded confirmation', async t => {
  const daemonDir = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-cancel-'));
  t.after(() => fs.rmSync(daemonDir, {recursive: true, force: true}));
  const writeOwner = (name, pid, port) => fs.writeFileSync(path.join(daemonDir, name), JSON.stringify({pid, httpPort: port, csrfToken: 'tok-' + pid}));
  writeOwner('ls_owner1.json', 1001, 41001);
  writeOwner('ls_owner2.json', 1002, 41002);

  const alive = new Set([1001, 1002]);
  const isAlive = pid => { if (!alive.has(pid)) throw Object.assign(new Error('gone'), {code: 'ESRCH'}); };
  const canceledPorts = [];
  let state1 = row('CASCADE_RUN_STATUS_IDLE');
  let state2 = row('CASCADE_RUN_STATUS_RUNNING', {waitingSteps: [{stepIndex: 4}]});

  const canceller = createNativeCanceller({
    daemonDir, isAlive, confirmTimeoutMs: 60, confirmPollMs: 10,
    read: async owner => ({trajectorySummaries: {target: owner.httpPort === 41001 ? state1 : state2}}),
    cancel: async (owner, cascadeId) => {
      canceledPorts.push({port: owner.httpPort, cascadeId});
      state2 = row('CASCADE_RUN_STATUS_IDLE', {interrupted: true, latestExecutorTerminationReason: 'EXECUTOR_TERMINATION_REASON_USER_CANCELED'});
      return {};
    },
  });

  // 1. Only owner 2 is active (even with waitingSteps) -> cancels ONLY owner 2 and confirms stopped.
  const res = await canceller('target', {expectedExecution: {lastUserInputTime: '2026-12-07T07:00:00Z', lastUserInputStepIndex: 3}});
  assert.deepEqual(canceledPorts, [{port: 41002, cascadeId: 'target'}]);
  assert.equal(res.status, 'stopped');
  assert.equal(res.confirmed, true);
  assert.equal(res.submitted, true);

  // 2. Already idle -> no cancel RPC sent.
  const already = await canceller('target');
  assert.equal(already.status, 'alreadyIdle');
  assert.equal(already.confirmed, true);
  assert.equal(already.submitted, false);
  assert.equal(canceledPorts.length, 1);

  // 3. Ambiguous: both owners report active -> refuses with notSubmitted: true.
  state1 = row('CASCADE_RUN_STATUS_RUNNING');
  state2 = row('CASCADE_RUN_STATUS_RUNNING');
  await assert.rejects(canceller('target'), e =>
    e.code === 'AMBIGUOUS_DESKTOP_OWNER' && e.data.notSubmitted === true && e.data.activeOwnerCount === 2);
  assert.equal(canceledPorts.length, 1);

  // 4. Execution changed (newer turn started) -> refuses with EXECUTION_CHANGED, notSubmitted: true.
  state1 = row('CASCADE_RUN_STATUS_IDLE');
  state2 = row('CASCADE_RUN_STATUS_RUNNING', {lastUserInputTime: '2026-12-07T07:05:00Z', lastUserInputStepIndex: 9});
  await assert.rejects(canceller('target', {expectedExecution: {lastUserInputTime: '2026-12-07T07:00:00Z', lastUserInputStepIndex: 3}}), e =>
    e.code === 'EXECUTION_CHANGED' && e.data.notSubmitted === true);
  assert.equal(canceledPorts.length, 1);

  // 5. Unknown status -> refuses with DESKTOP_STATE_UNKNOWN, does not fake idle.
  state1 = row('future-unknown');
  state2 = row('future-unknown');
  await assert.rejects(canceller('target'), e =>
    e.code === 'DESKTOP_STATE_UNKNOWN' && e.data.notSubmitted === true);

  // 6. Accepted but stays CANCELING past confirmTimeoutMs -> confirmed: false (does not fake idle).
  state1 = row('CASCADE_RUN_STATUS_IDLE');
  state2 = row('CASCADE_RUN_STATUS_RUNNING');
  const slowCanceller = createNativeCanceller({
    daemonDir, isAlive, confirmTimeoutMs: 30, confirmPollMs: 10,
    read: async owner => ({trajectorySummaries: {target: owner.httpPort === 41001 ? state1 : state2}}),
    cancel: async () => { state2 = row('CASCADE_RUN_STATUS_CANCELING'); return {}; },
  });
  const accepted = await slowCanceller('target');
  assert.equal(accepted.status, 'accepted');
  assert.equal(accepted.confirmed, false);
  assert.equal(accepted.nativeStatus, 'CASCADE_RUN_STATUS_CANCELING');

  // 7. Owner exits during confirm -> accepted with confirmed: false and diagnostic, never faking idle.
  state2 = row('CASCADE_RUN_STATUS_RUNNING');
  const exitCanceller = createNativeCanceller({
    daemonDir, isAlive, confirmTimeoutMs: 30, confirmPollMs: 5,
    read: async owner => ({trajectorySummaries: {target: owner.httpPort === 41001 ? state1 : state2}}),
    cancel: async () => { alive.delete(1002); return {}; },
  });
  const exited = await exitCanceller('target');
  assert.equal(exited.status, 'accepted');
  assert.equal(exited.confirmed, false);
  assert.equal(exited.reason, 'owner_exited');
  assert.equal(exited.confirmDiagnostic.code, 'NATIVE_OWNER_EXITED');
});

test('desktop waiting steps normalize cleanly and createNativeInteractionResponder targets only the unique active owner', async t => {
  const daemonDir = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-interact-'));
  t.after(() => fs.rmSync(daemonDir, {recursive: true, force: true}));
  fs.writeFileSync(path.join(daemonDir, 'ls_a.json'), JSON.stringify({pid: 2001, httpPort: 42001, csrfToken: 'tok-a'}));
  fs.writeFileSync(path.join(daemonDir, 'ls_b.json'), JSON.stringify({pid: 2002, httpPort: 42002, csrfToken: 'tok-b'}));
  const waitingStep = {
    stepIndex: 7,
    step: {
      type: 'CORTEX_STEP_TYPE_RUN_COMMAND',
      status: 'CORTEX_STEP_STATUS_WAITING',
      requestedInteraction: {runCommand: {}},
      runCommand: {proposedCommandLine: 'ls -la'},
    },
  };
  const normalized = normalizeWaitingSteps([
    waitingStep,
    {stepIndex: 8, step: {type: 'CORTEX_STEP_TYPE_RUN_COMMAND', status: 'CORTEX_STEP_STATUS_DONE', requestedInteraction: {runCommand: {}}}},
  ]);
  assert.equal(normalized.length, 1);
  assert.equal(normalized[0].interactionKind, 'runCommand');
  assert.equal(normalized[0].command, 'ls -la');
  assert.deepEqual(
    buildCascadeUserInteraction({trajectoryId: 'traj-1', stepIndex: 7, allow: true, waitingStep: normalized[0]}),
    {trajectoryId: 'traj-1', stepIndex: 7, runCommand: {confirm: true, proposedCommandLine: 'ls -la', submittedCommandLine: 'ls -la'}},
  );
  assert.throws(
    () => buildCascadeUserInteraction({trajectoryId: 'traj-1', stepIndex: 7, allow: true, waitingStep: {interactionKind: 'unknown'}}),
    e => e.code === 'UNSUPPORTED_INTERACTION' && e.data.notSubmitted === true,
  );

  const submitted = [];
  const responder = createNativeInteractionResponder({
    daemonDir,
    isAlive: () => {},
    read: async owner => ({
      trajectorySummaries: {
        'conv-1': owner.httpPort === 42002
          ? row('CASCADE_RUN_STATUS_RUNNING', {trajectoryId: 'traj-1', waitingSteps: [waitingStep]})
          : row('CASCADE_RUN_STATUS_IDLE'),
      },
    }),
    respond: async (owner, cascadeId, interaction) => {
      submitted.push({port: owner.httpPort, cascadeId, interaction});
      return {};
    },
  });

  const ok = await responder('conv-1', {stepIndex: 7, allow: true});
  assert.equal(ok.submitted, true);
  assert.equal(submitted.length, 1);
  assert.equal(submitted[0].port, 42002);
  assert.equal(submitted[0].interaction.runCommand.confirm, true);

  await assert.rejects(responder('conv-1', {stepIndex: 99, allow: true}), e => e.code === 'STALE_APPROVAL' && e.data.notSubmitted === true);

  const stepReader = createNativeStepReader({
    daemonDir,
    isAlive: () => {},
    read: async owner => ({
      trajectorySummaries: {
        'conv-1': owner.httpPort === 42002 ? row('CASCADE_RUN_STATUS_RUNNING') : row('CASCADE_RUN_STATUS_IDLE'),
      },
    }),
    readSteps: async (owner, cascadeId, offset) => ({
      steps: [{type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE', status: 'CORTEX_STEP_STATUS_RUNNING', plannerResponse: {response: `from-${owner.httpPort}-${cascadeId}-${offset}`}}],
    }),
  });
  const readRes = await stepReader('conv-1', 3);
  assert.equal(readRes.steps[0].plannerResponse.response, 'from-42002-conv-1-3');
});

test('native session starter and message sender use live desktop owner when running and return null for ACP fallback when closed', async t => {
  const daemonDir = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-send-'));
  t.after(() => fs.rmSync(daemonDir, {recursive: true, force: true}));
  assert.equal(resolveDesktopPlanModel({
    defaultOverrideModelConfig: {modelOrAlias: {model: 'MODEL_DEFAULT'}},
    clientModelConfigs: [{label: 'Gemini 4 Neon (Medium)', modelOrAlias: {model: 'MODEL_M533'}}],
  }, 'antigravity/gemini-4-neon-medium'), 'MODEL_M533');
  assert.equal(resolveDesktopPlanModel({
    defaultOverrideModelConfig: {modelOrAlias: {model: 'MODEL_DEFAULT'}},
    clientModelConfigs: [],
  }, null), 'MODEL_DEFAULT');

  // No alive owners -> returns null so runtime falls back to ACP.
  const starterOffline = createNativeSessionStarter({daemonDir, isAlive: () => { throw Object.assign(new Error('gone'), {code: 'ESRCH'}); }});
  const senderOffline = createNativeMessageSender({daemonDir, isAlive: () => { throw Object.assign(new Error('gone'), {code: 'ESRCH'}); }});
  assert.equal(await starterOffline('/projects/demo'), null);
  assert.equal(await senderOffline('conv-1', [{type: 'text', text: 'hi'}]), null);

  // Alive owner -> starts cascade and sends message with resolved planModel.
  fs.writeFileSync(path.join(daemonDir, 'ls_live.json'), JSON.stringify({pid: 3001, httpPort: 43001, csrfToken: 'tok-live'}));
  const sentCalls = [];
  const starter = createNativeSessionStarter({
    daemonDir, isAlive: () => {},
    start: async (owner, cwd) => ({cascadeId: `new-for-${owner.httpPort}-${path.basename(cwd)}`}),
  });
  const sender = createNativeMessageSender({
    daemonDir, isAlive: () => {},
    readModels: async () => ({
      defaultOverrideModelConfig: {modelOrAlias: {model: 'MODEL_DEFAULT'}},
      clientModelConfigs: [{label: 'Gemini 4 Neon (Medium)', modelOrAlias: {model: 'MODEL_M533'}}],
    }),
    send: async (owner, cascadeId, blocks, opts) => { sentCalls.push({port: owner.httpPort, cascadeId, blocks, opts}); return {}; },
  });
  assert.deepEqual(await starter('/projects/demo'), {sessionId: 'new-for-43001-demo'});
  const sent = await sender('conv-1', [{type: 'text', text: 'hello'}], {model: 'antigravity/gemini-4-neon-medium', fullAccess: true});
  assert.deepEqual(sent, {submitted: true, planModel: 'MODEL_M533'});
  assert.equal(sentCalls.length, 1);
  assert.equal(sentCalls[0].opts.fullAccess, true);
  assert.equal(sentCalls[0].opts.responseLanguage, 'zh-CN');
});

test('normalizeNativeQuotaSummary and normalizeNativeModels decode language_server quota and model payloads cleanly', () => {
  const {normalizeNativeQuotaSummary, normalizeNativeModels} = require('../src/antigravity-native-catalog');
  const groups = normalizeNativeQuotaSummary({
    response: {
      groups: [
        {
          displayName: 'Gemini Models',
          description: 'Gemini 4',
          buckets: [
            {bucketId: 'gemini-weekly', displayName: 'Weekly Limit Remaining', window: 'weekly', remainingFraction: 0.85, resetTime: '2026-12-14T02:11:57Z'},
            {bucketId: 'gemini-5h', displayName: 'Five Hour Limit Remaining', window: '5h', remainingFraction: 1},
          ],
        },
      ],
    },
  });
  assert.equal(groups.length, 1);
  assert.equal(groups[0].name, 'Gemini Models');
  assert.equal(groups[0].buckets[0].id, 'gemini-weekly');
  assert.equal(groups[0].buckets[0].remainingFraction, 0.85);
  assert.equal(groups[0].buckets[0].resetAt, '2026-12-14T02:11:57.000Z');
  assert.equal(groups[0].buckets[1].resetAt, null);
  assert.throws(() => normalizeNativeQuotaSummary({response: {}}), e => e.code === 'PROTOCOL_ERROR');
  assert.throws(() => normalizeNativeQuotaSummary({response: {groups: [{displayName: 'G', buckets: [{remainingFraction: 1.5}]}]}}), e => e.code === 'PROTOCOL_ERROR');

  const models = normalizeNativeModels({
    defaultOverrideModelConfig: {modelOrAlias: {model: 'MODEL_M532'}},
    clientModelSorts: [{name: 'Recommended', groups: [{modelLabels: ['Gemini 4 Neon (High)', 'Claude Opus 5.5 (Low)']}]}],
    clientModelConfigs: [
      {label: 'Claude Opus 5.5 (Low)', modelId: 'claude-opus-5-5-low', modelOrAlias: {model: 'MODEL_M400'}},
      {label: 'Gemini 4 Neon (High)', modelId: 'gemini-4-neon-high', modelOrAlias: {model: 'MODEL_M532'}, tagDescription: 'Deep reasoning'},
    ],
  });
  assert.equal(models.enabled, true);
  assert.deepEqual(models.data.map(m => m.id), ['antigravity/gemini-4-neon-high', 'antigravity/claude-opus-5-5-low']);
  assert.equal(models.data[0].isDefault, true);
  assert.equal(models.data[1].isDefault, false);
});

test('sendOwnerMessage encodes image blocks in SendUserCascadeMessage media field (inlineData + mimeType + description)', async t => {
  const {sendOwnerMessage} = require('../src/antigravity-native-catalog');
  let receivedBody = null;
  let receivedPath = null;
  const server = http.createServer((req, res) => {
    receivedPath = req.url;
    const chunks = [];
    req.on('data', c => chunks.push(c));
    req.on('end', () => {
      receivedBody = JSON.parse(Buffer.concat(chunks).toString('utf8'));
      res.writeHead(200, {'Content-Type': 'application/json'});
      res.end('{}');
    });
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  t.after(() => server.close());
  const {port} = server.address();

  await sendOwnerMessage(
    {pid: process.pid, httpPort: port, csrfToken: 'tok-media'},
    'cascade-media-1',
    [
      {type: 'image', mimeType: 'image/png', data: 'iVBORw0KGgo=', description: 'screenshot.png'},
      {type: 'text', text: '看看这张截图'},
    ],
    {planModel: 'MODEL_M533', responseLanguage: 'zh-CN'},
  );

  assert.equal(receivedPath, '/exa.language_server_pb.LanguageServerService/SendUserCascadeMessage');
  assert.equal(receivedBody.cascadeId, 'cascade-media-1');
  assert.deepEqual(receivedBody.items, [{text: '看看这张截图'}]);
  assert.equal(receivedBody.images, undefined);
  assert.deepEqual(receivedBody.media, [
    {mimeType: 'image/png', inlineData: 'iVBORw0KGgo=', description: 'screenshot.png'},
  ]);
});

test('ListBackgroundTasks promotes non-daemon background tasks to active, ignores daemon servers, and degrades safely on RPC error', async t => {
  const daemonDir = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-bg-'));
  t.after(() => fs.rmSync(daemonDir, {recursive: true, force: true}));
  fs.writeFileSync(path.join(daemonDir, 'ls_bg.json'), JSON.stringify({pid: process.pid, httpPort: 44001, csrfToken: 'tok-bg'}));

  const bgIds = extractActiveBackgroundConversationIds({
    tasks: [
      {conversationId: 'conv-worker', task: {taskId: 't1', toolName: 'run_command'}},
      {conversationId: 'conv-explicit-false', task: {taskId: 't2', isDaemon: false}},
      {conversationId: 'conv-daemon', task: {taskId: 't3', isDaemon: true}},
      {conversationId: 'conv-done', status: 'DONE', task: {taskId: 't4', isDaemon: false}},
    ],
  });
  assert.deepEqual([...bgIds].sort(), ['conv-explicit-false', 'conv-worker']);

  let bgMode = 'mixed';
  const catalogReader = createNativeCatalogReader({
    daemonDir,
    isAlive: () => {},
    read: async () => ({
      trajectorySummaries: {
        'conv-worker': row('CASCADE_RUN_STATUS_IDLE'),
        'conv-daemon': row('CASCADE_RUN_STATUS_IDLE'),
      },
    }),
    readBackgroundTasks: async () => {
      if (bgMode === 'error') throw new Error('ListBackgroundTasks unimplemented');
      return {
        tasks: [
          {conversationId: 'conv-worker', task: {taskId: 't1', toolName: 'run_command'}},
          {conversationId: 'conv-daemon', task: {taskId: 't2', isDaemon: true}},
        ],
      };
    },
  });

  const catalog = await catalogReader();
  const workerRow = catalog.sessions.find(s => s.sessionId === 'conv-worker');
  const daemonRow = catalog.sessions.find(s => s.sessionId === 'conv-daemon');
  assert.equal(workerRow.status, 'active');
  assert.equal(workerRow.hasBackgroundTask, true);
  assert.equal(daemonRow.status, 'idle');
  assert.equal(daemonRow.hasBackgroundTask, false);

  const stepReader = createNativeStepReader({
    daemonDir,
    isAlive: () => {},
    read: async () => ({trajectorySummaries: {'conv-worker': row('CASCADE_RUN_STATUS_IDLE')}}),
    readBackgroundTasks: async () => ({tasks: [{conversationId: 'conv-worker', task: {isDaemon: false}}]}),
    readSteps: async () => ({steps: []}),
  });
  const stepRes = await stepReader('conv-worker', 0);
  assert.equal(stepRes.row.status, 'active');
  assert.equal(stepRes.row.hasBackgroundTask, true);

  bgMode = 'error';
  const degraded = await catalogReader();
  assert.equal(degraded.sessions.find(s => s.sessionId === 'conv-worker').status, 'idle');
  assert.equal(degraded.sessions.find(s => s.sessionId === 'conv-worker').hasBackgroundTask, false);
});

test('ListBackgroundTasks ignores orphaned bypassed or previous-turn tasks while keeping active trailing tasks', async t => {
  const daemonDir = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-bg-filter-'));
  t.after(() => fs.rmSync(daemonDir, {recursive: true, force: true}));
  fs.writeFileSync(path.join(daemonDir, 'ls_123.json'), JSON.stringify({pid: process.pid, httpPort: 44002, csrfToken: 't'}));

  const bypassedRow = row('CASCADE_RUN_STATUS_IDLE', {lastUserInputStepIndex: 2082, stepCount: 2142});
  const prevTurnRow = row('CASCADE_RUN_STATUS_IDLE', {lastUserInputStepIndex: 20, stepCount: 25});
  const trailingRow = row('CASCADE_RUN_STATUS_IDLE', {lastUserInputStepIndex: 2100, stepCount: 2135});

  assert.deepEqual(
    filterAwaitedBackgroundTasksForRow(bypassedRow, [{taskId: 't-bypassed', stepIndex: 2087}]),
    [],
  );
  assert.deepEqual(
    filterAwaitedBackgroundTasksForRow(prevTurnRow, [{taskId: 't-prev', stepIndex: 10}]),
    [],
  );
  assert.deepEqual(
    filterAwaitedBackgroundTasksForRow(trailingRow, [{taskId: 't-tail', stepIndex: 2133}]),
    [{taskId: 't-tail', stepIndex: 2133}],
  );

  const catalogReader = createNativeCatalogReader({
    daemonDir,
    isAlive: () => {},
    read: async () => ({
      trajectorySummaries: {
        'conv-bypassed': bypassedRow,
        'conv-prev-turn': prevTurnRow,
        'conv-trailing-active': trailingRow,
      },
    }),
    readBackgroundTasks: async () => ({
      tasks: [
        {conversationId: 'conv-bypassed', task: {taskId: 't-bypassed', stepIndex: 2087, isDaemon: false}},
        {conversationId: 'conv-prev-turn', task: {taskId: 't-prev', stepIndex: 10, isDaemon: false}},
        {conversationId: 'conv-trailing-active', task: {taskId: 't-tail', stepIndex: 2133, isDaemon: false}},
      ],
    }),
  });

  const catalog = await catalogReader();
  const bypassed = catalog.sessions.find(s => s.sessionId === 'conv-bypassed');
  const prevTurn = catalog.sessions.find(s => s.sessionId === 'conv-prev-turn');
  const trailing = catalog.sessions.find(s => s.sessionId === 'conv-trailing-active');
  assert.equal(bypassed.status, 'idle');
  assert.equal(bypassed.hasBackgroundTask, false);
  assert.equal(prevTurn.status, 'idle');
  assert.equal(prevTurn.hasBackgroundTask, false);
  assert.equal(trailing.status, 'active');
  assert.equal(trailing.hasBackgroundTask, true);
  assert.deepEqual(trailing.backgroundTaskStepIndices, [2133]);
});
