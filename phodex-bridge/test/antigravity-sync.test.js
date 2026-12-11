const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const {createAntigravityRuntime} = require('../src/antigravity-runtime');
const {AntigravityAcpClient} = require('../src/antigravity-acp-client');
const {createHistoryReplay, reconcileHistory} = require('../src/antigravity-history');
const message = (role, text) => ({sessionUpdate: role + '_message_chunk', content: {type: 'text', text}});
const session = (id, cwd = '/projects/same') => ({sessionId: id, cwd, title: 'Same title', updatedAt: '2026-12-07T01:00:00Z',
  updates: [message('user', 'old question'), message('agent', 'old answer')]});
function setup(t, extra = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-sync-'));
  const events = [], errors = [];
  const write = (source, data) => fs.writeFileSync(path.join(dir, source + '.json'), JSON.stringify(data));
  write('cli', {sessions: [session('same-id'), session('second-id', '/other/same')]});
  write('desktop', {sessions: [session('same-id')]});
  const options = {command: process.execPath, stateDir: path.join(dir, 'state'), desktopDataDir: 'antigravity', readNativeCatalog: async () => null,
    onNotification: event => events.push(structuredClone(event)), onError: error => errors.push(error),
    createClient: options => new AntigravityAcpClient({command: process.execPath, timeoutMs: 2000,
      args: [path.join(__dirname, 'fixtures/acp-history-agent.js'), path.join(dir, (options.args.includes('antigravity') ? 'desktop' : 'cli') + '.json')]}), ...extra};
  const runtime = createAntigravityRuntime(options);
  t.after(async () => {await runtime.shutdown(); fs.rmSync(dir, {recursive: true, force: true});});
  const read = (id, method = 'thread/read', params = {}) => runtime.handleRequest({method, params: {threadId: id, ...params}});
  return {runtime, options, events, errors, write, read, dir};
}
test('explicitly hidden validation chats stay out of lists/events while native caches and safety bindings remain', async t => {
  const hidden = 'antigravity:same-id';
  const {runtime, events, read, dir, options} = setup(t, {hiddenThreadIds: [hidden]});
  await runtime.refreshThreadCatalog();
  assert.equal(runtime.listThreadCatalog().active.some(s => s.id === hidden), false);
  assert.equal(runtime.listThreadCatalog({includeHidden: true}).active.some(s => s.id === hidden), true);
  assert.ok(runtime.listThreadCatalog().active.some(s => s.id === 'antigravity:desktop:same-id'));
  assert.equal(events.some(e => e.method === 'thread/started' && e.params.thread.id === hidden), false);
  await assert.rejects(read(hidden), e => e.code === 'SESSION_EXCLUDED' && e.data.notSubmitted === true);
  const before = fs.readdirSync(path.join(dir, 'state'));
  runtime.notifyHiddenThreads(); runtime.notifyHiddenThreads();
  assert.equal(events.filter(e => e.method === 'thread/deleted').length, 1);
  assert.deepEqual(events.at(-1).params, {threadId: hidden, reason: 'excluded_from_sync'});
  runtime.resetCatalogNotifications(); runtime.notifyHiddenThreads();
  assert.equal(events.filter(e => e.method === 'thread/deleted').length, 2);
  assert.deepEqual(fs.readdirSync(path.join(dir, 'state')), before);
  await runtime.shutdown();
  const restored = createAntigravityRuntime({...options, hiddenThreadIds: []});
  t.after(() => restored.shutdown());
  assert.ok(restored.listThreadCatalog().active.some(s => s.id === hidden));
});
test('native catalogs paginate, isolate same IDs/titles by source and preserve project paths', async t => {
  const {runtime, events} = setup(t);
  await runtime.refreshThreadCatalog();
  const rows = runtime.listThreadCatalog().active;
  assert.deepEqual(rows.map(r => r.id), ['antigravity:same-id', 'antigravity:second-id', 'antigravity:desktop:same-id']);
  assert.deepEqual(rows.map(r => r.cwd), ['/projects/same', '/other/same', '/projects/same']);
  assert.equal(events.filter(e => e.method === 'thread/started').length, 3);
  await runtime.refreshThreadCatalog({force: true});
  assert.equal(events.filter(e => e.method === 'thread/started').length, 3);
});
test('loads native history, preserves IDs/cursors across desktop appends and restart, resumes the native session', async t => {
  const {runtime, options, events, write, read} = setup(t);
  const id = 'antigravity:desktop:same-id';
  const old = (await read(id)).thread;
  assert.equal(old.turns[0].status, 'unknown'); // ACP did not supply a historical turn outcome.
  assert.equal(old.turns[0].items[1].text, 'old answer');
  assert.equal(events.some(e => e.method === 'item/completed'), false); // Replay is not a fresh streamed message.
  const firstPage = await read(id, 'thread/items/list', {limit: 1});
  const extended = session('same-id'); extended.updatedAt = '2026-12-07T02:00:00Z';
  extended.updates.push(message('user', 'desktop followup'), message('agent', 'new answer'));
  write('desktop', {sessions: [extended]});
  await runtime.refreshThreadCatalog({force: true});
  const current = (await read(id)).thread;
  assert.equal(current.turns.length, 2);
  assert.deepEqual(current.turns[0], old.turns[0]);
  assert.equal((await read(id, 'thread/items/list', {cursor: firstPage.nextCursor})).data[0].item.type, 'userMessage');
  await runtime.shutdown();
  const restored = createAntigravityRuntime(options); t.after(() => restored.shutdown());
  const resumed = await restored.handleRequest({method: 'thread/resume', params: {threadId: id}});
  assert.deepEqual(resumed.thread.turns, current.turns);
  const done = new Promise(resolve => {
    const original = options.onNotification;
    // Use the source's real stream event, without polling the stored history.
    options.onNotification = event => {original(event); if (event.method === 'turn/completed') resolve(event);};
  });
  // A separate instance lets the callback be set before source construction.
  await restored.shutdown();
  const continuing = createAntigravityRuntime(options); t.after(() => continuing.shutdown());
  await continuing.handleRequest({method: 'turn/start', params: {threadId: id, input: [{type: 'text', text: 'phone followup'}]}});
  const completed = await done;
  assert.equal(completed.params.threadId, id);
  assert.equal(completed.params.turn.status, 'completed');
  assert.equal(events.find(e => e.method === 'item/agentMessage/delta').params.delta, 'continued native session');
});
test('partial failed replay does not replace cached history and retains remote code/cause/stage', async t => {
  const {runtime, write, read, dir} = setup(t);
  const id = 'antigravity:desktop:same-id'; await read(id);
  const before = fs.readdirSync(path.join(dir, 'state/desktop')).map(f => fs.readFileSync(path.join(dir, 'state/desktop', f), 'utf8'));
  const changed = session('same-id'); changed.updatedAt = '2026-12-07T03:00:00Z'; changed.updates = [message('user', 'partial')];
  write('desktop', {sessions: [changed], loadError: {code: -32042, message: 'fixture native load failed', data: {phase: 'decode-history'}}});
  await runtime.refreshThreadCatalog({force: true});
  await assert.rejects(read(id), error => error.code === -32042 && error.stage === 'session/load' && error.cause.data.phase === 'decode-history');
  const saved = JSON.parse(fs.readFileSync(path.join(dir, 'state/desktop', fs.readdirSync(path.join(dir, 'state/desktop'))[0]), 'utf8'));
  assert.deepEqual(saved.turns, JSON.parse(before[0]).turns);
  assert.equal(saved.historyVersion, '2026-12-07T01:00:00Z');
});
test('failed source keeps known rows while healthy source imports, and local archive/title survive refresh', async t => {
  const {runtime, write, read} = setup(t);
  await runtime.refreshThreadCatalog();
  await read('antigravity:desktop:same-id', 'thread/name/set', {name: 'Phone title'});
  await read('antigravity:desktop:same-id', 'thread/archive');
  write('cli', {sessions: [], listError: {code: -32001, message: 'fixture permission denied', data: {reason: 'access'}}});
  write('desktop', {sessions: [session('same-id'), session('new-id')]});
  await assert.rejects(runtime.refreshThreadCatalog({force: true}), error => error.code === 'CATALOG_SYNC_FAILED' && error.cause.code === -32001 && error.cause.cause.data.reason === 'access');
  const catalog = runtime.listThreadCatalog();
  assert.equal(catalog.active.length, 3);
  assert.equal(catalog.archived[0].name, 'Phone title');
});
test('catalog/history readers do not interrupt another running native session or replace its live turn', async t => {
  const {runtime, write, read, events} = setup(t);
  write('cli', {sessions: [session('same-id')], wait: true});
  await runtime.refreshThreadCatalog();
  const id = 'antigravity:same-id';
  await read(id);
  await runtime.handleRequest({method: 'turn/start', params: {threadId: id, input: [{type: 'text', text: 'running'}]}});
  write('cli', {sessions: [session('same-id'), session('discovered')]});
  await runtime.refreshThreadCatalog({force: true});
  await read('antigravity:discovered');
  assert.equal(events.some(e => e.method === 'turn/completed'), false);
  const active = (await read(id)).thread;
  assert.equal(active.turns.at(-1).status, 'inProgress');
  assert.equal(active.turns.at(-1).items[0].content[0].text, 'running');
  await read(id, 'turn/interrupt');
  await runtime.shutdown();
  assert.equal(events.find(e => e.method === 'turn/completed').params.turn.status, 'interrupted');
});
test('history decoder retains tools, images and reasoning; bounds replay without truncating successful history', () => {
  const replay = createHistoryReplay('antigravity:desktop:one');
  replay.receive(message('user', 'question'));
  replay.receive({sessionUpdate: 'user_message_chunk', content: {type: 'image', mimeType: 'image/png', data: 'YQ=='}});
  replay.receive({sessionUpdate: 'agent_thought_chunk', content: {type: 'text', text: 'thought'}});
  replay.receive({sessionUpdate: 'tool_call', toolCallId: 'call-1', kind: 'execute', title: 'ls', status: 'in_progress'});
  replay.receive({sessionUpdate: 'tool_call_update', toolCallId: 'call-1', status: 'failed', rawOutput: {exit_code: 2, output: 'original error'}});
  replay.receive(message('agent', 'answer'));
  assert.equal(replay.error, null);
  assert.equal(replay.turns[0].items[0].content[1].url, 'data:image/png;base64,YQ==');
  assert.equal(replay.turns[0].items[1].text, 'thought');
  assert.equal(replay.turns[0].items[2].exitCode, 2);
  assert.equal(replay.turns[0].items[2].acp.rawOutput.output, 'original error');
  const limited = createHistoryReplay('id', 10); limited.receive(message('user', 'large'));
  assert.equal(limited.error.code, 'HISTORY_LIMIT'); assert.equal(limited.error.data.truncated, false);
  assert.throws(() => reconcileHistory(replay.turns, []), {code: 'STALE_HISTORY'});
});

test('native owner pins and visits survive restart, updates are not visits, running state is authoritative', async t => {
  const {AGY_PINNED_SECTION_ID} = require('../src/antigravity-runtime');
  let rows=[{...session('owner'),status:'active',recencyAt:Date.parse('2026-12-07T00:00:00Z')}];
  const {runtime,options,events,read}=setup(t,{desktopDataDir:null,pollIntervalMs:0,readNativeCatalog:async()=>({sessions:rows})});
  await runtime.refreshThreadCatalog();
  const id='antigravity:owner';
  const get=()=>runtime.listThreadCatalog().active.find(t=>t.id===id);
  assert.equal(get().status.type,'active');
  assert.equal(get().sectionId,null);
  await assert.rejects(read(id,'turn/interrupt'),e=>e.code==='EXTERNAL_SESSION_RUNNING'&&e.data.notSubmitted);
  await read(id,'thread/section/move',{sectionId:AGY_PINNED_SECTION_ID});
  const before=get().recencyAt;
  rows=[{...rows[0],updatedAt:'2026-12-07T03:00:00Z',status:'idle'}];
  await runtime.refreshThreadCatalog({force:true});
  assert.equal(get().recencyAt,before);assert.equal(get().status.type,'idle');
  assert.equal(get().sectionId,AGY_PINNED_SECTION_ID);
  await read(id,'remodex/antigravity/thread/visit');
  const visited=get().recencyAt;assert.ok(visited>before);
  assert.ok(events.some(e=>e.method==='thread/recency/changed'));
  await runtime.shutdown();
  const restored=createAntigravityRuntime(options);t.after(()=>restored.shutdown());
  assert.equal(restored.listThreadCatalog().active[0].recencyAt,visited);
  assert.equal(restored.listThreadCatalog().active[0].sectionId,AGY_PINNED_SECTION_ID);
  assert.equal(restored.listThreadCatalog().active[0].status.type,'notLoaded');
  await restored.handleRequest({method:'thread/section/move',params:{threadId:id,sectionId:null}});
  assert.equal(restored.listThreadCatalog().active[0].sectionId,null);
  await assert.rejects(restored.handleRequest({method:'thread/section/move',params:{threadId:id,sectionId:'custom'}}),{code:'UNSUPPORTED_SECTION'});
});
test('native polling delivers running transitions and failures as unknown, retains original failure evidence', async t => {
  let status='active', failure=null;
  const {runtime,events,errors}=setup(t,{desktopDataDir:null,pollIntervalMs:15,readNativeCatalog:async()=>{
    if(failure)throw failure;return {sessions:[{...session('polled'),status}]};
  }});
  await runtime.refreshThreadCatalog();
  const wait=async predicate=>{for(let i=0;i<100&&!predicate();i++)await new Promise(r=>setTimeout(r,10));assert.ok(predicate());};
  status='idle';await wait(()=>events.some(e=>e.method==='thread/status/changed'&&e.params.status.type==='idle'));
  status='active';await wait(()=>events.filter(e=>e.method==='thread/status/changed'&&e.params.status.type==='active').length===2);
  failure=Object.assign(new Error('owner unavailable',{cause:Object.assign(new Error('socket reset'),{code:'ECONNRESET'})}),{code:'NATIVE_REQUEST_FAILED',stage:'antigravity/native-catalog'});
  await wait(()=>errors.length>0);
  const unknown=events.find(e=>e.method==='thread/status/changed'&&e.params.status.type==='notLoaded');
  assert.equal(unknown.params.diagnostic.cause.code,'ECONNRESET');
  assert.equal(runtime.listThreadCatalog().active[0].status.type,'notLoaded');
  failure=null;await wait(()=>runtime.listThreadCatalog().active[0].status.type==='active');
  await runtime.shutdown();
  const count=events.length;await new Promise(r=>setTimeout(r,40));assert.equal(events.length,count);
});

test('failed pin persistence keeps prior membership and preserves storage cause/stage', async t => {
  const {runtime,read,dir}=setup(t,{desktopDataDir:null,pollIntervalMs:0,readNativeCatalog:async()=>({sessions:[{...session('pin-storage'),status:'idle'}]})});
  await runtime.refreshThreadCatalog();
  const state=path.join(dir,'state');fs.renameSync(state,state+'-saved');fs.writeFileSync(state,'blocks directory');
  await assert.rejects(read('antigravity:pin-storage','thread/section/move',{sectionId:'01984de2-8f74-7c91-a3b2-5c5e937cf318'}),e=>e.code==='STORAGE_FAILED'&&e.stage==='persist'&&!!e.cause.code&&!!e.cause.stack);
  assert.equal(runtime.listThreadCatalog().active[0].sectionId,null);
});

test('desktop cancel confirms stop, coalesces duplicate clicks, isolates CLI/Desktop same UUID, and blocks stale mobile turnId', async t => {
  const calls = [];
  let releaseCancel;
  let mode = 'confirmed';
  const desktopRows = [{...session('same-id'), status: 'active', nativeStatus: 'CASCADE_RUN_STATUS_RUNNING',
    lastUserInputTime: '2026-12-07T07:00:00Z', lastUserInputStepIndex: 5}];
  const cliRows = [{...session('same-id'), status: 'active', nativeStatus: 'CASCADE_RUN_STATUS_RUNNING'}];
  let desktopCatalog = desktopRows;
  const {runtime, events, read} = setup(t, {
    pollIntervalMs: 0,
    readNativeCatalog: async () => ({sessions: desktopCatalog}),
    cancelNativeSession: async (nativeId, meta) => {
      calls.push({nativeId, appDataDir: meta.appDataDir, threadId: meta.threadId, expectedExecution: meta.expectedExecution});
      if (mode === 'slow') {
        await new Promise(resolve => { releaseCancel = resolve; });
        return {status: 'accepted', confirmed: false, submitted: true, nativeStatus: 'CASCADE_RUN_STATUS_CANCELING'};
      }
      desktopCatalog = [{...session('same-id'), status: 'idle', nativeStatus: 'CASCADE_RUN_STATUS_IDLE'}];
      return {status: 'stopped', confirmed: true, submitted: true, nativeStatus: 'CASCADE_RUN_STATUS_IDLE'};
    },
  });
  await runtime.refreshThreadCatalog();
  const desktopId = 'antigravity:desktop:same-id';
  const cliId = 'antigravity:same-id';
  assert.equal(runtime.listThreadCatalog().active.find(r => r.id === desktopId).status.type, 'active');

  // Stale mobile turnId must NEVER cancel an active desktop run.
  await assert.rejects(
    read(desktopId, 'turn/interrupt', {turnId: 'agy-turn:stale-mobile-turn'}),
    e => e.code === 'STALE_TURN_ID' && e.data.notSubmitted === true,
  );
  assert.equal(calls.length, 0);

  // Duplicate taps coalesce into a single cancelNativeSession call and stay active when confirmed=false.
  mode = 'slow';
  const p1 = read(desktopId, 'turn/interrupt');
  const p2 = read(desktopId, 'turn/interrupt');
  assert.equal(calls.length, 1);
  assert.equal(calls[0].nativeId, 'same-id');
  assert.equal(calls[0].appDataDir, 'antigravity');
  assert.equal(calls[0].threadId, desktopId);
  assert.deepEqual(calls[0].expectedExecution, {lastUserInputTime: '2026-12-07T07:00:00Z', lastUserInputStepIndex: 5});
  releaseCancel();
  const [r1, r2] = await Promise.all([p1, p2]);
  assert.equal(r1.status, 'accepted');
  assert.equal(r1.confirmed, false);
  assert.equal(r2.status, 'accepted');
  assert.equal(r2.confirmed, false);
  assert.equal(runtime.listThreadCatalog().active.find(r => r.id === desktopId).status.type, 'active');

  // Confirmed desktop cancel transitions ONLY desktop thread to idle and emits thread/status/changed.
  mode = 'confirmed';
  const stopped = await read(desktopId, 'turn/interrupt');
  assert.equal(stopped.status, 'stopped');
  assert.equal(stopped.confirmed, true);
  assert.equal(stopped.scope, 'desktop');
  assert.equal(runtime.listThreadCatalog().active.find(r => r.id === desktopId).status.type, 'idle');
  assert.equal(runtime.listThreadCatalog().active.find(r => r.id === cliId).status.type, 'active');
  assert.ok(events.some(e => e.method === 'thread/status/changed' && e.params.threadId === desktopId && e.params.status.type === 'idle'));
  assert.equal(events.some(e => e.method === 'thread/status/changed' && e.params.threadId === cliId && e.params.status.type === 'idle'), false);
});

test('AGY supports queueing with idempotency, deletion, and automatic drain after desktop completes; mirrors live desktop steps and routes desktop approvals', async t => {
  const approvalReplies = [];
  let desktopStatus = 'active';
  let waitingSteps = [{
    stepIndex: 6,
    stepType: 'CORTEX_STEP_TYPE_RUN_COMMAND',
    interactionKind: 'runCommand',
    command: 'echo hi',
    proposedCommandLine: 'echo hi',
    reason: 'Run command: echo hi',
  }];
  let liveSteps = [
    {type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE', status: 'CORTEX_STEP_STATUS_RUNNING', plannerResponse: {thinking: 'plan 1', response: 'hello '}},
    {type: 'CORTEX_STEP_TYPE_RUN_COMMAND', status: 'CORTEX_STEP_STATUS_RUNNING', runCommand: {commandLine: 'echo hi', cwd: '/projects/same'}},
  ];
  const {runtime, events, read} = setup(t, {
    enableCliSource: false,
    pollIntervalMs: 0,
    stepPollIntervalMs: 15,
    readNativeCatalog: async () => ({
      sessions: [{
        ...session('same-id'),
        status: desktopStatus,
        nativeStatus: desktopStatus === 'active' ? 'CASCADE_RUN_STATUS_RUNNING' : 'CASCADE_RUN_STATUS_IDLE',
        lastUserInputStepIndex: 5,
        trajectoryId: 'traj-live',
        waitingSteps: desktopStatus === 'active' ? waitingSteps : [],
      }],
    }),
    readNativeSteps: async (nativeId, offset) => ({
      steps: liveSteps,
      stepOffset: offset,
      row: {sessionId: nativeId, status: desktopStatus, lastUserInputStepIndex: 5, trajectoryId: 'traj-live', waitingSteps: desktopStatus === 'active' ? waitingSteps : []},
    }),
    respondNativeInteraction: async (nativeId, payload) => {
      approvalReplies.push({nativeId, ...payload});
      waitingSteps = [];
      return {submitted: true};
    },
  });

  await runtime.refreshThreadCatalog();
  const desktopId = 'antigravity:desktop:same-id';

  // 1. Desktop waiting step surfaced as approval request and routed back on mobile accept.
  const approvalEvent = events.find(e => e.method === 'item/commandExecution/requestApproval' && e.params.threadId === desktopId);
  assert.ok(approvalEvent, 'Expected desktop waiting step to emit approval request');
  assert.equal(runtime.ownsClientResponse({id: approvalEvent.id}), true);
  assert.equal(runtime.handleClientResponse({id: approvalEvent.id, result: {decision: 'accept'}}), true);
  await new Promise(r => setTimeout(r, 20));
  assert.equal(approvalReplies.length, 1);
  assert.equal(approvalReplies[0].stepIndex, 6);
  assert.equal(approvalReplies[0].allow, true);
  assert.ok(events.some(e => e.method === 'serverRequest/resolved' && e.params.requestId === approvalEvent.id));

  // 2. Live desktop step streaming delivers reasoning + agent delta + commandExecution.
  const wait = async pred => { for (let i = 0; i < 80 && !pred(); i++) await new Promise(r => setTimeout(r, 10)); assert.ok(pred()); };
  await wait(() => events.some(e => e.method === 'item/agentMessage/delta' && e.params.delta === 'hello '));
  assert.ok(events.some(e => e.method === 'item/reasoning/textDelta' && e.params.delta === 'plan 1'));
  // Under default zh-CN mode, pure-English server thinking stays in textDelta and does not flood the live Chinese summary.
  assert.equal(events.some(e => e.method === 'item/reasoning/summaryTextDelta' && e.params.delta === 'plan 1'), false);
  liveSteps = [
    {type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE', status: 'CORTEX_STEP_STATUS_DONE', plannerResponse: {thinking: 'plan 1', response: 'hello world'}},
    {type: 'CORTEX_STEP_TYPE_RUN_COMMAND', status: 'CORTEX_STEP_STATUS_DONE', runCommand: {commandLine: 'echo hi', cwd: '/projects/same', exitCode: 0, combinedOutput: {full: 'hi\n'}}},
  ];
  await wait(() => events.some(e => e.method === 'item/agentMessage/delta' && e.params.delta === 'world'));

  // 3. Queueing while desktop is active: idempotent add, list, delete, and auto-drain on desktop idle.
  const q1 = await read(desktopId, 'remodex/queue/add', {clientUserMessageId: 'c-1', input: [{type: 'text', text: 'queued follow-up'}]});
  const q1Dup = await read(desktopId, 'remodex/queue/add', {clientUserMessageId: 'c-1', input: [{type: 'text', text: 'queued follow-up'}]});
  assert.equal(q1.queuedSubmissionId, q1Dup.queuedSubmissionId);
  const q2 = await read(desktopId, 'remodex/queue/add', {clientUserMessageId: 'c-2', input: [{type: 'text', text: 'to delete'}]});
  assert.equal((await read(desktopId, 'thread/queue/list')).data.length, 2);
  assert.deepEqual(await read(desktopId, 'thread/queue/delete', {queuedSubmissionId: q2.queuedSubmissionId}), {deleted: true});
  assert.equal((await read(desktopId, 'thread/queue/list')).data.length, 1);

  // Desktop completes -> mirror emits turn/completed AND queued follow-up automatically starts & completes!
  desktopStatus = 'idle';
  await runtime.refreshThreadCatalog({force: true});
  await wait(() => events.some(e => e.method === 'turn/completed' && e.params.threadId === desktopId && e.params.turnId.startsWith('agy-turn:')));
  assert.equal((await read(desktopId, 'thread/queue/list')).data.length, 0);
});

test('native turn/start resolves exact new step offset, emits userMessage immediately, never replays previous turns, and aligns live IDs with history sync', async t => {
  const allSteps = [
    {type: 'CORTEX_STEP_TYPE_USER_INPUT', status: 'CORTEX_STEP_STATUS_DONE', userInput: {items: [{text: 'old prompt'}]}, metadata: {createdAt: '2026-12-08T01:00:00Z'}},
    {type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE', status: 'CORTEX_STEP_STATUS_DONE', plannerResponse: {response: 'old reply'}, metadata: {createdAt: '2026-12-08T01:00:05Z'}},
  ];
  let status = 'idle';
  let lastUserStep = 0;
  let updatedAt = '2026-12-08T01:00:05Z';
  const {runtime, events, read} = setup(t, {
    enableCliSource: false,
    pollIntervalMs: 0,
    stepPollIntervalMs: 15,
    readNativeCatalog: async () => ({
      sessions: [{
        ...session('same-id'),
        updatedAt,
        status,
        nativeStatus: status === 'active' ? 'CASCADE_RUN_STATUS_RUNNING' : 'CASCADE_RUN_STATUS_IDLE',
        lastUserInputStepIndex: lastUserStep,
        stepCount: allSteps.length,
      }],
    }),
    sendNativeMessage: async (_nativeId, blocks) => {
      allSteps.push({
        type: 'CORTEX_STEP_TYPE_USER_INPUT',
        status: 'CORTEX_STEP_STATUS_DONE',
        userInput: {items: [{text: blocks[0].text}]},
        metadata: {createdAt: '2026-12-08T02:00:00Z'},
      });
      lastUserStep = 2;
      status = 'active';
      updatedAt = '2026-12-08T02:00:00Z';
      return {submitted: true, planModel: 'MODEL_DEFAULT'};
    },
    readNativeSteps: async (nativeId, offset) => ({
      steps: allSteps.slice(offset),
      stepOffset: offset,
      row: {
        sessionId: nativeId,
        status,
        nativeStatus: status === 'active' ? 'CASCADE_RUN_STATUS_RUNNING' : 'CASCADE_RUN_STATUS_IDLE',
        lastUserInputStepIndex: lastUserStep,
        stepCount: allSteps.length,
      },
    }),
  });

  await runtime.refreshThreadCatalog();
  const desktopId = 'antigravity:desktop:same-id';
  events.length = 0;

  const started = await read(desktopId, 'turn/start', {input: [{type: 'text', text: 'continue publish'}]});
  const expectedTurnId = `${desktopId}:step:2`;
  const expectedUserId = `${expectedTurnId}:step:2:user`;
  assert.equal(started.turn.id, expectedTurnId);

  const userCompletedEvents = events.filter(e => e.method === 'item/completed' && e.params.item?.type === 'userMessage');
  assert.equal(userCompletedEvents.length, 1);
  assert.equal(userCompletedEvents[0].params.turnId, expectedTurnId);
  assert.equal(userCompletedEvents[0].params.item.id, expectedUserId);
  assert.equal(userCompletedEvents[0].params.item.content[0].text, 'continue publish');

  // Agent replies at step 3 and finishes.
  allSteps.push({
    type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE',
    status: 'CORTEX_STEP_STATUS_DONE',
    plannerResponse: {response: 'Published!'},
    metadata: {createdAt: '2026-12-08T02:00:04Z'},
  });
  status = 'idle';
  updatedAt = '2026-12-08T02:00:04Z';

  const wait = async pred => { for (let i = 0; i < 80 && !pred(); i++) await new Promise(r => setTimeout(r, 10)); assert.ok(pred()); };
  await wait(() => events.some(e => e.method === 'turn/completed' && e.params.turnId === expectedTurnId));

  // Old reply from step 1 was NEVER replayed as live delta, and userMessage was never emitted twice.
  assert.equal(events.some(e => e.method === 'item/agentMessage/delta' && e.params.delta.includes('old reply')), false);
  assert.ok(events.some(e => e.method === 'item/agentMessage/delta' && e.params.turnId === expectedTurnId && e.params.itemId === `${expectedTurnId}:step:3:message` && e.params.delta === 'Published!'));
  assert.equal(events.filter(e => e.method === 'item/completed' && e.params.item?.type === 'userMessage').length, 1);

  // Subsequent history sync produces the EXACT SAME turnId & itemIds and strictly ordered items!
  await runtime.refreshThreadCatalog({force: true});
  const page = await read(desktopId, 'thread/items/list', {sortDirection: 'asc', limit: 30});
  assert.equal(page.data.length, 4);
  assert.equal(page.data[2].turnId, expectedTurnId);
  assert.equal(page.data[2].item.id, expectedUserId);
  assert.equal(page.data[3].turnId, expectedTurnId);
  assert.equal(page.data[3].item.id, `${expectedTurnId}:step:3:message`);
  assert.ok(page.data[3].startedAtMs > page.data[2].startedAtMs);
});

test('AGY surfaces context compaction, live steps checklist (turn/plan/updated), focus/task boundary, fileChange edits, and tool steps', async t => {
  const liveSteps = [
    {type: 'CORTEX_STEP_TYPE_USER_INPUT', status: 'CORTEX_STEP_STATUS_DONE', userInput: {items: [{text: 'audit cloud sync'}]}},
    {type: 'CORTEX_STEP_TYPE_GENERIC', status: 'CORTEX_STEP_STATUS_DONE', generic: {result: {stepRenderInfo: {title: 'Auditing cloud sync UI', hidden: true}}}},
    {type: 'CORTEX_STEP_TYPE_GENERIC', status: 'CORTEX_STEP_STATUS_DONE', generic: {result: {stepRenderInfo: {
      title: 'Step 1',
      markdown: '- [x] Inspect code\n- [>] Patch bug\n- [ ] Run tests\n',
      hidden: true,
    }}}},
    {type: 'CORTEX_STEP_TYPE_CHECKPOINT', status: 'CORTEX_STEP_STATUS_RUNNING', checkpoint: {}},
    {type: 'CORTEX_STEP_TYPE_VIEW_FILE', status: 'CORTEX_STEP_STATUS_DONE', viewFile: {absolutePathUri: 'file:///projects/same/src/app.kt', startLine: 1, endLine: 40}},
    {type: 'CORTEX_STEP_TYPE_CODE_ACTION', status: 'CORTEX_STEP_STATUS_DONE', codeAction: {
      actionSpec: {editFile: {path: {absoluteUri: 'file:///projects/same/src/app.kt'}}},
      actionResult: {edit: {absoluteUri: 'file:///projects/same/src/app.kt'}},
      diffStats: {additions: 12, deletions: 3},
    }},
    {type: 'CORTEX_STEP_TYPE_GENERIC', status: 'CORTEX_STEP_STATUS_DONE', generic: {result: {stepRenderInfo: {titlePrefix: 'Checked task', titleParts: [{text: 'build'}]}}}} ,
    {type: 'CORTEX_STEP_TYPE_ERROR_MESSAGE', status: 'CORTEX_STEP_STATUS_DONE', errorMessage: {error: {shortError: 'HTTP 503 temporary capacity'}}},
  ];
  let status = 'active';
  const {runtime, events, read} = setup(t, {
    enableCliSource: false,
    pollIntervalMs: 0,
    stepPollIntervalMs: 15,
    readNativeCatalog: async () => ({
      sessions: [{
        ...session('same-id'),
        status,
        nativeStatus: status === 'active' ? 'CASCADE_RUN_STATUS_RUNNING' : 'CASCADE_RUN_STATUS_IDLE',
        lastUserInputStepIndex: 0,
        stepCount: liveSteps.length,
      }],
    }),
    readNativeSteps: async (nativeId, offset) => ({
      steps: liveSteps.slice(offset),
      stepOffset: offset,
      row: {sessionId: nativeId, status, lastUserInputStepIndex: 0, stepCount: liveSteps.length},
    }),
  });

  await runtime.refreshThreadCatalog();
  const desktopId = 'antigravity:desktop:same-id';
  const wait = async pred => { for (let i = 0; i < 80 && !pred(); i++) await new Promise(r => setTimeout(r, 10)); assert.ok(pred()); };

  await wait(() => events.some(e => e.method === 'turn/plan/updated'));
  const planEvent = events.find(e => e.method === 'turn/plan/updated');
  assert.deepEqual(planEvent.params.plan, [
    {step: 'Inspect code', status: 'completed'},
    {step: 'Patch bug', status: 'inProgress'},
    {step: 'Run tests', status: 'pending'},
  ]);
  assert.ok(events.some(e => e.method === 'item/completed' && e.params.item?.type === 'reasoning' && e.params.item?.summary?.[0] === 'Auditing cloud sync UI'));
  assert.ok(events.some(e => e.method === 'item/reasoning/summaryTextDelta' && e.params.delta === '正在压缩上下文…'));
  assert.ok(events.some(e => e.method === 'item/completed' && e.params.item?.type === 'fileChange' && e.params.item?.changes?.[0]?.path === 'src/app.kt' && e.params.item?.changes?.[0]?.additions === 12));
  assert.ok(events.some(e => e.method === 'item/completed' && e.params.item?.type === 'commandExecution' && e.params.item?.command === 'view_file src/app.kt L1-40'));
  assert.ok(events.some(e => e.method === 'item/completed' && e.params.item?.type === 'commandExecution' && e.params.item?.command === 'Checked task build'));
  assert.ok(events.some(e => e.method === 'item/completed' && e.params.item?.type === 'commandExecution' && e.params.item?.status === 'failed' && e.params.item?.command === 'HTTP 503 temporary capacity'));

  // While still active, thread/items/list carries the latest transient plan and running compaction status.
  const activeHistory = await read(desktopId, 'thread/items/list', {sortDirection: 'asc', limit: 30});
  assert.ok(activeHistory.data.some(d => d.item.type === 'plan'));
  const activeCompact = activeHistory.data.find(d => d.item.id?.endsWith(':compact'));
  assert.equal(activeCompact?.item?.status, 'inProgress');
  const activeTurns = await read(desktopId, 'thread/read', {includeTurns: true});
  const projectedCompact = activeTurns.thread.turns[0].items.find(i => i.type === 'contextCompaction');
  assert.equal(projectedCompact?.status, 'inProgress');

  // Transition checkpoint to DONE and finish turn -> no duplicate item/completed(plan), and completed history drops transient plan while keeping compaction/edits/tools.
  liveSteps[3].status = 'CORTEX_STEP_STATUS_DONE';
  status = 'idle';
  await runtime.refreshThreadCatalog({force: true});
  assert.equal(events.some(e => e.method === 'item/completed' && e.params.threadId === desktopId && e.params.item?.type === 'plan'), false);
  const history = await read(desktopId, 'thread/items/list', {sortDirection: 'asc', limit: 30});
  const types = history.data.map(d => d.item.type);
  assert.equal(types.includes('plan'), false);
  assert.ok(types.includes('contextCompaction'));
  assert.equal(history.data.find(d => d.item.type === 'contextCompaction')?.item?.status, 'completed');
  assert.ok(types.includes('fileChange'));
  assert.ok(types.includes('commandExecution'));
});

test('AGY askQuestion waiting step routes through item/tool/requestUserInput (never auto-approved), translates selected/writeIn/skipped/cancelled back to HandleCascadeUserInteraction, and renders in history', async t => {
  const {normalizeWaitingSteps, buildCascadeUserInteraction} = require('../src/antigravity-native-catalog');
  const rawWaiting = [{
    stepIndex: 513,
    step: {
      type: 'CORTEX_STEP_TYPE_ASK_QUESTION',
      status: 'CORTEX_STEP_STATUS_WAITING',
      requestedInteraction: {
        askQuestion: {
          questions: [
            {question: 'Pick mode', options: [{id: '1', text: 'Plan'}, {id: '2', text: 'Execute'}]},
            {question: 'Deploy scope', options: [{id: '1', text: 'Local only'}, {id: '2', text: 'Production'}]},
            {question: 'Optional note', options: [{id: '1', text: 'Yes'}, {id: '2', text: 'No'}]},
          ],
        },
      },
    },
  }];
  const waitingSteps = normalizeWaitingSteps(rawWaiting);
  assert.equal(waitingSteps.length, 1);
  assert.equal(waitingSteps[0].interactionKind, 'askQuestion');
  assert.equal(waitingSteps[0].questions.length, 3);

  const built = buildCascadeUserInteraction({
    trajectoryId: 'traj-q',
    stepIndex: 513,
    waitingStep: waitingSteps[0],
    askQuestion: {
      answers: {
        q0: {answers: ['Execute']},
        q1: {answers: ['custom staging cluster']},
        q2: {answers: ['用户选择跳过此问题。']},
      },
    },
  });
  assert.deepEqual(built.askQuestion.responses, [
    {question: 'Pick mode', options: [{id: '1', text: 'Plan'}, {id: '2', text: 'Execute'}], selectedOptionIds: ['2']},
    {question: 'Deploy scope', options: [{id: '1', text: 'Local only'}, {id: '2', text: 'Production'}], writeInResponse: 'custom staging cluster'},
    {question: 'Optional note', options: [{id: '1', text: 'Yes'}, {id: '2', text: 'No'}], skipped: true},
  ]);
  const builtCancel = buildCascadeUserInteraction({
    trajectoryId: 'traj-q',
    stepIndex: 513,
    waitingStep: waitingSteps[0],
    askQuestion: {cancelled: true},
  });
  assert.deepEqual(builtCancel.askQuestion, {cancelled: true});

  const replies = [];
  let status = 'active';
  const historySteps = [
    {type: 'CORTEX_STEP_TYPE_USER_INPUT', status: 'CORTEX_STEP_STATUS_DONE', userInput: {items: [{text: 'start'}]}},
    {
      type: 'CORTEX_STEP_TYPE_ASK_QUESTION',
      status: 'CORTEX_STEP_STATUS_DONE',
      completedInteractions: [{
        response: {
          askQuestion: {
            responses: built.askQuestion.responses,
          },
        },
      }],
    },
  ];
  const {runtime, events, read} = setup(t, {
    enableCliSource: false,
    pollIntervalMs: 0,
    stepPollIntervalMs: 0,
    readNativeCatalog: async () => ({
      sessions: [{
        ...session('same-id'),
        status,
        nativeStatus: status === 'active' ? 'CASCADE_RUN_STATUS_RUNNING' : 'CASCADE_RUN_STATUS_IDLE',
        lastUserInputStepIndex: 0,
        trajectoryId: 'traj-q',
        waitingSteps: status === 'active' ? waitingSteps : [],
      }],
    }),
    readNativeSteps: async (nativeId, offset) => ({
      steps: historySteps.slice(offset),
      stepOffset: offset,
      row: {sessionId: nativeId, status, lastUserInputStepIndex: 0, trajectoryId: 'traj-q', waitingSteps: []},
    }),
    respondNativeInteraction: async (nativeId, payload) => {
      replies.push({nativeId, ...payload});
      return {submitted: true};
    },
  });

  await runtime.refreshThreadCatalog();
  const desktopId = 'antigravity:desktop:same-id';
  // Even if the user had previously switched this session to full-access, askQuestion MUST prompt!
  const qReq = events.find(e => e.method === 'item/tool/requestUserInput' && e.params.threadId === desktopId);
  assert.ok(qReq, 'Expected askQuestion to emit item/tool/requestUserInput');
  assert.equal(qReq.params.questions.length, 3);
  assert.equal(qReq.params.questions[0].id, 'q0');
  assert.equal(qReq.params.questions[0].options[1].label, 'Execute');
  assert.equal(replies.length, 0);

  // Route phone response back to AGY interaction responder.
  assert.equal(runtime.ownsClientResponse({id: qReq.id}), true);
  assert.equal(runtime.handleClientResponse({
    id: qReq.id,
    result: {
      answers: {
        q0: {answers: ['Execute']},
        q1: {answers: ['custom staging cluster']},
        q2: {answers: ['用户选择跳过此问题。']},
      },
    },
  }), true);
  await new Promise(r => setTimeout(r, 20));
  assert.equal(replies.length, 1);
  assert.equal(replies[0].stepIndex, 513);
  assert.equal(replies[0].askQuestion.cancelled, false);
  assert.deepEqual(replies[0].askQuestion.answers.q0.answers, ['Execute']);

  // History renders answered Q&A cleanly.
  status = 'idle';
  await runtime.refreshThreadCatalog({force: true});
  const history = await read(desktopId, 'thread/items/list', {sortDirection: 'asc', limit: 30});
  const qItem = history.data.find(d => d.item.id.endsWith(':question'));
  assert.ok(qItem);
  assert.match(qItem.item.text, /Pick mode/);
  assert.match(qItem.item.text, /Execute/);
  assert.match(qItem.item.text, /custom staging cluster/);
  assert.match(qItem.item.text, /本次未作答/);
});

test('AGY keeps Chinese mobile titles against pure-English auto-summaries, accepts Chinese summaries, and respects manual renames', async t => {
  let nativeTitle = 'Cloud Sync Interface Audit';
  let catalogReady = false;
  const {runtime, read} = setup(t, {
    pollIntervalMs: 0,
    stepPollIntervalMs: 0,
    startNativeSession: async () => ({sessionId: 'cn-chat'}),
    sendNativeMessage: async () => ({submitted: true, planModel: 'MODEL_DEFAULT'}),
    readNativeCatalog: async () => ({
      sessions: catalogReady ? [{
        ...session('cn-chat'),
        title: nativeTitle,
        status: 'idle',
        nativeStatus: 'CASCADE_RUN_STATUS_IDLE',
      }] : [],
    }),
  });

  const started = await runtime.handleRequest({method: 'thread/start', params: {runtimeProvider: 'antigravity', cwd: '/projects/same'}});
  const desktopId = started.thread.id;
  assert.equal(desktopId, 'antigravity:desktop:cn-chat');

  await read(desktopId, 'turn/start', {input: [{type: 'text', text: '帮我审计云同步界面'}]});
  assert.equal(runtime.listThreadCatalog().active.find(r => r.id === desktopId).title, '帮我审计云同步界面');

  // 1. Pure-English auto-generated title from Antigravity must NOT overwrite our Chinese mobile title.
  catalogReady = true;
  await runtime.refreshThreadCatalog({force: true});
  assert.equal(runtime.listThreadCatalog().active.find(r => r.id === desktopId).title, '帮我审计云同步界面');

  // 2. Chinese summary from Antigravity DOES upgrade the title cleanly.
  nativeTitle = '云同步界面设计审计';
  await runtime.refreshThreadCatalog({force: true});
  assert.equal(runtime.listThreadCatalog().active.find(r => r.id === desktopId).title, '云同步界面设计审计');

  // 3. Manual rename via thread/name/set always takes highest priority over subsequent native summaries.
  await read(desktopId, 'thread/name/set', {name: '我的云同步专项'});
  nativeTitle = '另一个自动标题';
  await runtime.refreshThreadCatalog({force: true});
  assert.equal(runtime.listThreadCatalog().active.find(r => r.id === desktopId).title, '我的云同步专项');
});

test('AGY keeps live summary in Chinese (focus priority + English thinking suppression) and reports live & historical turn timings', async t => {
  let status = 'active';
  const t0 = '2026-12-08T02:00:00.000Z';
  const t1 = '2026-12-08T02:00:04.000Z';
  const t2 = '2026-12-08T02:00:12.500Z';
  let steps = [
    {
      type: 'CORTEX_STEP_TYPE_USER_INPUT',
      status: 'CORTEX_STEP_STATUS_DONE',
      userInput: {items: [{text: '检查一下耗时显示'}]},
      metadata: {createdAt: t0},
    },
    {
      type: 'CORTEX_STEP_TYPE_GENERIC',
      status: 'CORTEX_STEP_STATUS_DONE',
      generic: {stepRenderInfo: {hidden: true, title: '正在排查耗时计时器逻辑'}},
      metadata: {createdAt: t1},
    },
    {
      type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE',
      status: 'CORTEX_STEP_STATUS_RUNNING',
      plannerResponse: {thinking: 'Inspecting TurnActivityTiming.kt in Android'},
      metadata: {createdAt: t1},
    },
  ];
  const {runtime, events, read} = setup(t, {
    enableCliSource: false,
    pollIntervalMs: 0,
    stepPollIntervalMs: 15,
    readNativeCatalog: async () => ({
      sessions: [{
        ...session('timing-cn'),
        status,
        nativeStatus: status === 'active' ? 'CASCADE_RUN_STATUS_RUNNING' : 'CASCADE_RUN_STATUS_IDLE',
        lastUserInputStepIndex: 0,
        lastUserInputTime: t0,
        stepCount: steps.length,
        updatedAt: status === 'active' ? t1 : t2,
      }],
    }),
    readNativeSteps: async (nativeId, offset) => ({
      steps: steps.slice(offset),
      stepOffset: offset,
      row: {
        sessionId: nativeId,
        status,
        lastUserInputStepIndex: 0,
        lastUserInputTime: t0,
        stepCount: steps.length,
      },
    }),
  });

  await runtime.refreshThreadCatalog();
  const desktopId = 'antigravity:desktop:timing-cn';
  const wait = async pred => { for (let i = 0; i < 80 && !pred(); i++) await new Promise(r => setTimeout(r, 10)); assert.ok(pred()); };

  await wait(() => events.some(e => e.method === 'item/completed' && e.params.item?.id?.endsWith(':focus') && e.params.item.summary?.[0] === '正在排查耗时计时器逻辑'));

  // 1. turn/started carries startedAt (epoch ms), and thread/turns/list(itemsView=notLoaded) exposes the live inProgress turn header.
  const turnStarted = events.find(e => e.method === 'turn/started' && e.params.threadId === desktopId);
  assert.ok(turnStarted);
  assert.equal(turnStarted.params.turn.startedAt, Date.parse(t0));
  const liveTurns = await read(desktopId, 'thread/turns/list', {itemsView: 'notLoaded', limit: 16});
  assert.equal(liveTurns.data.length, 1);
  assert.equal(liveTurns.data[0].status, 'inProgress');
  assert.equal(liveTurns.data[0].startedAt, Date.parse(t0));
  assert.deepEqual(liveTurns.data[0].items, []);

  // 2. Pure-English thinking does NOT emit summaryTextDelta; updating focus reuses the single :focus itemId.
  assert.equal(events.some(e => e.method === 'item/reasoning/summaryTextDelta' && /Inspecting/.test(e.params.delta)), false);
  steps = [
    ...steps.slice(0, 2),
    {
      type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE',
      status: 'CORTEX_STEP_STATUS_DONE',
      plannerResponse: {thinking: 'Inspecting TurnActivityTiming.kt in Android', response: '已修复。'},
      metadata: {createdAt: t1, finishedGeneratingAt: t2},
    },
    {
      type: 'CORTEX_STEP_TYPE_GENERIC',
      status: 'CORTEX_STEP_STATUS_DONE',
      generic: {stepRenderInfo: {hidden: true, title: '补齐 bridge 耗时字段并验证'}},
      metadata: {createdAt: t2},
    },
    {
      type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE',
      status: 'CORTEX_STEP_STATUS_DONE',
      plannerResponse: {thinking: '已确认字段名应为 startedAt 和 durationMs'},
      metadata: {createdAt: t2},
    },
  ];
  await wait(() => events.some(e => e.method === 'item/completed' && e.params.threadId === desktopId && e.params.item?.id?.endsWith(':focus') && e.params.item.summary?.[0] === '补齐 bridge 耗时字段并验证'));
  const focusIds = new Set(events.filter(e => e.method === 'item/completed' && e.params.threadId === desktopId && e.params.item?.id?.endsWith(':focus')).map(e => e.params.item.id));
  assert.equal(focusIds.size, 1);
  // Chinese planner thinking DOES emit summaryTextDelta.
  assert.ok(events.some(e => e.method === 'item/reasoning/summaryTextDelta' && e.params.delta.includes('已确认字段名')));

  // 3. Completing emits turn/completed with startedAt, completedAt, durationMs; historical turns/list computes exact duration from step metadata.
  status = 'idle';
  await runtime.refreshThreadCatalog({force: true});
  const turnCompleted = events.find(e => e.method === 'turn/completed' && e.params.threadId === desktopId);
  assert.ok(turnCompleted);
  assert.equal(turnCompleted.params.turn.startedAt, Date.parse(t0));
  assert.ok(typeof turnCompleted.params.turn.completedAt === 'number' && turnCompleted.params.turn.completedAt >= Date.parse(t0));
  assert.equal(turnCompleted.params.turn.durationMs, turnCompleted.params.turn.completedAt - turnCompleted.params.turn.startedAt);

  const histTurns = await read(desktopId, 'thread/turns/list', {itemsView: 'notLoaded', limit: 16});
  assert.equal(histTurns.data.length, 1);
  assert.equal(histTurns.data[0].status, 'completed');
  assert.equal(histTurns.data[0].startedAt, Date.parse(t0));
  assert.equal(histTurns.data[0].completedAt, Date.parse(t2));
  assert.equal(histTurns.data[0].durationMs, 12500);
  assert.deepEqual(histTurns.data[0].items, []);

  // Full thinking (including English) is still preserved in history details.
  const histItems = await read(desktopId, 'thread/items/list', {sortDirection: 'asc', limit: 30});
  assert.ok(histItems.data.some(d => d.item.type === 'reasoning' && d.item.summary?.[0] === 'Inspecting TurnActivityTiming.kt in Android'));
});

test('AGY desktop language_server mode works with no REMODEX_AGY_BIN, never invokes agy CLI, and honors REMODEX_AGY_ENABLED=0', async t => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-pure-ls-'));
  t.after(() => fs.rmSync(dir, {recursive: true, force: true}));
  const fakeLsManager = {
    on() {},
    async getOwners() { return []; },
    markDirty() {},
    async shutdown() {},
  };
  const runtime = createAntigravityRuntime({
    command: undefined,
    env: {},
    stateDir: path.join(dir, 'state'),
    desktopDataDir: 'antigravity',
    lsManager: fakeLsManager,
    pollIntervalMs: 0,
    stepPollIntervalMs: 0,
    readNativeCatalog: async () => ({
      sessions: [{...session('pure-ls'), status: 'idle', nativeStatus: 'CASCADE_RUN_STATUS_IDLE'}],
    }),
    startNativeSession: async () => ({sessionId: 'pure-ls-new'}),
  });
  t.after(() => runtime.shutdown());

  // Refreshes cleanly with zero CLI source errors and no REMODEX_AGY_BIN.
  await runtime.refreshThreadCatalog({force: true});
  const rows = runtime.listThreadCatalog().active;
  assert.deepEqual(rows.map(r => r.id), ['antigravity:desktop:pure-ls']);
  const started = await runtime.handleRequest({method: 'thread/start', params: {runtimeProvider: 'antigravity', cwd: '/projects/same'}});
  assert.equal(started.thread.id, 'antigravity:desktop:pure-ls-new');

  // Explicit opt-out via REMODEX_AGY_ENABLED=0 disables account and models cleanly.
  const disabled = createAntigravityRuntime({
    command: undefined,
    env: {REMODEX_AGY_ENABLED: '0'},
    stateDir: path.join(dir, 'state-disabled'),
    desktopDataDir: 'antigravity',
    lsManager: fakeLsManager,
    pollIntervalMs: 0,
    stepPollIntervalMs: 0,
  });
  t.after(() => disabled.shutdown());
  assert.equal((await disabled.handleRequest({method: 'remodex/antigravity/account/read'})).enabled, false);
  assert.deepEqual(await disabled.handleRequest({method: 'remodex/antigravity/models'}), {data: [], enabled: false});
});

test('AGY history sync restores latest update_focus cleanly during active background runs without English summary clutter', async t => {
  const t0 = '2026-12-09T05:30:00.000Z';
  const t1 = '2026-12-09T05:30:02.000Z';
  const t2 = '2026-12-09T05:30:05.000Z';
  const t3 = '2026-12-09T05:30:09.000Z';
  let status = 'active';
  const steps = [
    {type: 'CORTEX_STEP_TYPE_USER_INPUT', status: 'CORTEX_STEP_STATUS_DONE', metadata: {createdAt: t0}, userInput: {items: [{text: '后台执行任务'}]}},
    {type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE', status: 'CORTEX_STEP_STATUS_DONE', metadata: {createdAt: t1}, plannerResponse: {thinking: 'Inspecting background worker state'}},
    {type: 'CORTEX_STEP_TYPE_GENERIC', status: 'CORTEX_STEP_STATUS_DONE', metadata: {createdAt: t1}, generic: {stepRenderInfo: {hidden: true, title: '正在检查后台任务状态'}}},
    {type: 'CORTEX_STEP_TYPE_GENERIC', status: 'CORTEX_STEP_STATUS_DONE', metadata: {createdAt: t2}, generic: {stepRenderInfo: {hidden: true, title: '正在运行桥接回归测试'}}},
    {type: 'CORTEX_STEP_TYPE_GENERIC', status: 'CORTEX_STEP_STATUS_DONE', metadata: {createdAt: t2}, generic: {stepRenderInfo: {title: 'Steps', markdown: '- [x] 检查日志\n- [>] 跑单测'}}},
  ];
  const {runtime, read} = setup(t, {
    pollIntervalMs: 0,
    stepPollIntervalMs: 0,
    readNativeCatalog: async () => ({
      sessions: [{
        ...session('bg-focus'),
        status,
        nativeStatus: status === 'active' ? 'CASCADE_RUN_STATUS_RUNNING' : 'CASCADE_RUN_STATUS_IDLE',
        lastUserInputStepIndex: 0,
        updatedAt: '2026-12-09T05:30:05.000Z',
      }],
    }),
    readNativeSteps: async (nativeId, offset) => ({
      steps: steps.slice(offset),
      stepOffset: offset,
      row: {sessionId: nativeId, status, lastUserInputStepIndex: 0, waitingSteps: []},
    }),
  });

  await runtime.refreshThreadCatalog({force: true});
  const desktopId = 'antigravity:desktop:bg-focus';

  // Mid-run open via thread/read gets only the latest update_focus with stable :focus ID and omits pure-English thinking from live summary.
  const midRead = await read(desktopId, 'thread/read', {includeTurns: true});
  assert.equal(midRead.thread.turns.length, 1);
  const activeTurn = midRead.thread.turns[0];
  assert.equal(activeTurn.status, 'inProgress');
  const focusItems = activeTurn.items.filter(it => it.id.endsWith(':focus'));
  assert.equal(focusItems.length, 1);
  assert.equal(focusItems[0].id, `${activeTurn.id}:focus`);
  assert.deepEqual(focusItems[0].summary, ['正在运行桥接回归测试']);
  const engReasoning = activeTurn.items.find(it => it.type === 'reasoning' && it.text === 'Inspecting background worker state');
  assert.ok(engReasoning);
  assert.deepEqual(engReasoning.summary, []);

  // Subsequent focus update during the same active run replaces the single :focus item cleanly on next read (even if catalog updatedAt hasn't changed yet).
  steps.push({
    type: 'CORTEX_STEP_TYPE_GENERIC',
    status: 'CORTEX_STEP_STATUS_DONE',
    metadata: {createdAt: t3},
    generic: {stepRenderInfo: {hidden: true, title: '正在打包并验证最终结果'}},
  });
  const secondMidRead = await read(desktopId, 'thread/read', {includeTurns: true});
  const updatedFocus = secondMidRead.thread.turns[0].items.filter(it => it.id.endsWith(':focus'));
  assert.equal(updatedFocus.length, 1);
  assert.equal(updatedFocus[0].id, `${activeTurn.id}:focus`);
  assert.deepEqual(updatedFocus[0].summary, ['正在打包并验证最终结果']);

  // Once idle, turn completes, transient plan is omitted, and history still retains full reasoning and latest focus.
  status = 'idle';
  await runtime.refreshThreadCatalog({force: true});
  const doneRead = await read(desktopId, 'thread/read', {includeTurns: true});
  const doneTurn = doneRead.thread.turns[0];
  assert.equal(doneTurn.status, 'completed');
  assert.equal(doneTurn.items.some(it => it.type === 'plan'), false);
  const doneFocus = doneTurn.items.filter(it => it.id.endsWith(':focus'));
  assert.equal(doneFocus.length, 1);
  assert.deepEqual(doneFocus[0].summary, ['正在打包并验证最终结果']);
  assert.ok(doneTurn.items.some(it => it.type === 'reasoning' && it.summary?.[0] === 'Inspecting background worker state'));
});

test('AGY turn/start echoes original localImage upload path while forwarding inline image blocks, and history extracts userInput media', async t => {
  const sentPayloads = [];
  const uploadedPath = '/root/.codex/remodex_uploads/11111111-1111-1111-1111-111111111111/photo.jpg';
  const savedMediaUri = '/root/.gemini/antigravity/brain/img-echo/.user_uploaded/media_1.jpg';
  const steps = [
    {
      type: 'CORTEX_STEP_TYPE_USER_INPUT',
      status: 'CORTEX_STEP_STATUS_DONE',
      userInput: {
        items: [{text: '帮我看这张图'}],
        media: [{uri: savedMediaUri, mimeType: 'image/jpeg'}],
      },
    },
  ];
  const {runtime, events, read} = setup(t, {
    enableCliSource: false,
    pollIntervalMs: 0,
    stepPollIntervalMs: 0,
    readNativeCatalog: async () => ({
      sessions: [{...session('img-echo'), status: 'idle', nativeStatus: 'CASCADE_RUN_STATUS_IDLE', stepCount: 0}],
    }),
    readNativeSteps: async (nativeId, offset) => ({
      steps: steps.slice(offset),
      stepOffset: offset,
      row: {sessionId: nativeId, status: 'idle', lastUserInputStepIndex: 0, stepCount: steps.length},
    }),
    sendNativeMessage: async (nativeId, blocks) => {
      sentPayloads.push({nativeId, blocks});
      return {submitted: true};
    },
  });

  await runtime.refreshThreadCatalog({force: true});
  const desktopId = 'antigravity:desktop:img-echo';
  const inlineInput = [
    {type: 'image', url: 'data:image/jpeg;base64,AQID'},
    {type: 'text', text: '帮我看这张图'},
  ];
  const originalInput = [
    {type: 'localImage', path: uploadedPath},
    {type: 'text', text: '帮我看这张图'},
  ];
  await runtime.handleRequest({
    method: 'turn/start',
    params: {threadId: desktopId, input: inlineInput},
    _originalInput: originalInput,
  });

  assert.equal(sentPayloads.length, 1);
  assert.deepEqual(sentPayloads[0].blocks, [
    {type: 'image', mimeType: 'image/jpeg', data: 'AQID'},
    {type: 'text', text: '帮我看这张图'},
  ]);
  const echoedUser = events.find(e => e.method === 'item/completed' && e.params.item?.type === 'userMessage');
  assert.ok(echoedUser);
  assert.deepEqual(echoedUser.params.item.content, originalInput);

  // History read extracts media uri as localImage alongside text.
  const hist = await read(desktopId, 'thread/read', {includeTurns: true});
  const histUser = hist.thread.turns[0].items.find(i => i.type === 'userMessage');
  assert.deepEqual(histUser.content, [
    {type: 'localImage', path: savedMediaUri, mimeType: 'image/jpeg'},
    {type: 'text', text: '帮我看这张图'},
  ]);
});

test('AGY thread/items/list bounds each descending page to 3 dialogue turns and skips resync on cursor pages', async t => {
  let stepReads = 0;
  const steps = [];
  for (let i = 1; i <= 10; i++) {
    steps.push(
      {type: 'CORTEX_STEP_TYPE_USER_INPUT', status: 'CORTEX_STEP_STATUS_DONE', userInput: {items: [{text: `问题 ${i}`}]}},
      {type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE', status: 'CORTEX_STEP_STATUS_DONE', plannerResponse: {response: `回答 ${i}`}},
    );
  }
  const {runtime, read} = setup(t, {
    pollIntervalMs: 0,
    stepPollIntervalMs: 0,
    readNativeCatalog: async () => ({
      sessions: [{...session('paged-turns'), status: 'active', nativeStatus: 'CASCADE_RUN_STATUS_RUNNING', stepCount: steps.length}],
    }),
    readNativeSteps: async (nativeId, offset) => {
      stepReads++;
      return {steps: steps.slice(offset), stepOffset: offset, row: {sessionId: nativeId, status: 'active', stepCount: steps.length}};
    },
  });

  await runtime.refreshThreadCatalog({force: true});
  const desktopId = 'antigravity:desktop:paged-turns';
  const page1 = await read(desktopId, 'thread/items/list', {limit: 30, sortDirection: 'desc'});
  assert.equal(new Set(page1.data.map(r => r.turnId)).size, 3);
  assert.equal(page1.data.length, 6);
  assert.ok(page1.nextCursor);
  const readsAfterPage1 = stepReads;

  // Older cursor page reuses already-synced snapshot without rescanning all steps from language_server.
  const page2 = await read(desktopId, 'thread/items/list', {limit: 30, sortDirection: 'desc', cursor: page1.nextCursor});
  assert.equal(stepReads, readsAfterPage1);
  assert.equal(new Set(page2.data.map(r => r.turnId)).size, 3);
  assert.equal(page2.data.length, 6);
  assert.ok(page2.nextCursor);
  // Zero overlap between page1 and page2.
  const page1Keys = new Set(page1.data.map(r => `${r.turnId}/${r.item.id}`));
  assert.equal(page2.data.some(r => page1Keys.has(`${r.turnId}/${r.item.id}`)), false);
});

test('AGY desktop history sync preserves deterministic step IDs without duplicates and honors forceRefresh', async t => {
  let stepReads = 0;
  let updatedAt = '2026-12-10T03:00:00Z';
  let steps = [
    {type: 'CORTEX_STEP_TYPE_USER_INPUT', status: 'CORTEX_STEP_STATUS_DONE', userInput: {items: [{text: '检查代码'}]}},
    {type: 'CORTEX_STEP_TYPE_VIEW_FILE', status: 'CORTEX_STEP_STATUS_DONE', viewFile: {absolutePathUri: 'file:///workspace/a.js'}},
    {type: 'CORTEX_STEP_TYPE_RUN_COMMAND', status: 'CORTEX_STEP_STATUS_DONE', runCommand: {commandLine: 'npm test'}},
    {type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE', status: 'CORTEX_STEP_STATUS_DONE', plannerResponse: {response: '第一版结果'}},
  ];
  const {runtime, read} = setup(t, {
    pollIntervalMs: 0,
    stepPollIntervalMs: 0,
    readNativeCatalog: async () => ({
      sessions: [{...session('force-refresh-det'), updatedAt, status: 'idle', nativeStatus: 'CASCADE_RUN_STATUS_IDLE', stepCount: steps.length}],
    }),
    readNativeSteps: async (nativeId, offset) => {
      stepReads++;
      return {steps: steps.slice(offset), stepOffset: offset, row: {sessionId: nativeId, status: 'idle', stepCount: steps.length}};
    },
  });

  await runtime.refreshThreadCatalog({force: true});
  const desktopId = 'antigravity:desktop:force-refresh-det';
  const first = await read(desktopId, 'thread/read', {includeTurns: true});
  const firstIds = first.thread.turns[0].items.map(it => it.id);
  assert.equal(new Set(firstIds).size, firstIds.length);
  const readsAfterFirst = stepReads;

  // Normal read with unchanged updatedAt reuses cached snapshot.
  await read(desktopId, 'thread/read', {includeTurns: true});
  assert.equal(stepReads, readsAfterFirst);

  // Even when updatedAt hasn't changed, explicit forceRefresh re-reads from language_server and keeps unique step IDs.
  steps = [
    ...steps,
    {type: 'CORTEX_STEP_TYPE_RUN_COMMAND', status: 'CORTEX_STEP_STATUS_DONE', runCommand: {commandLine: 'git status'}},
    {type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE', status: 'CORTEX_STEP_STATUS_DONE', plannerResponse: {response: '刷新后的新结果'}},
  ];
  const forced = await read(desktopId, 'thread/read', {includeTurns: true, forceRefresh: true});
  assert.equal(stepReads, readsAfterFirst + 1);
  const forcedIds = forced.thread.turns[0].items.map(it => it.id);
  assert.equal(new Set(forcedIds).size, forcedIds.length);
  assert.ok(forced.thread.turns[0].items.some(it => it.type === 'agentMessage' && it.text === '刷新后的新结果'));
});

test('AGY turn/interrupt with matching native turnId cancels the active mobile-started native turn', async t => {
  const cancelCalls = [];
  let running = false;
  const steps = [];
  const {runtime, events, read} = setup(t, {
    enableCliSource: false,
    pollIntervalMs: 0,
    stepPollIntervalMs: 0,
    readNativeCatalog: async () => ({
      sessions: [{
        ...session('native-stop'),
        status: running ? 'active' : 'idle',
        nativeStatus: running ? 'CASCADE_RUN_STATUS_RUNNING' : 'CASCADE_RUN_STATUS_IDLE',
        lastUserInputStepIndex: steps.length ? 0 : null,
        stepCount: steps.length,
      }],
    }),
    sendNativeMessage: async (nativeId, blocks) => {
      running = true;
      steps.push({type: 'CORTEX_STEP_TYPE_USER_INPUT', status: 'CORTEX_STEP_STATUS_DONE', userInput: {items: [{text: blocks[0]?.text || ''}]}});
      return {submitted: true, planModel: 'MODEL_M533'};
    },
    readNativeSteps: async (nativeId, offset) => ({
      steps: steps.slice(offset),
      stepOffset: offset,
      row: {sessionId: nativeId, status: running ? 'active' : 'idle', lastUserInputStepIndex: 0, stepCount: steps.length},
    }),
    cancelNativeSession: async (nativeId, meta) => {
      cancelCalls.push({nativeId, meta});
      running = false;
      return {status: 'stopped', confirmed: true, submitted: true, nativeStatus: 'CASCADE_RUN_STATUS_IDLE'};
    },
  });

  await runtime.refreshThreadCatalog({force: true});
  const desktopId = 'antigravity:desktop:native-stop';
  const started = await read(desktopId, 'turn/start', {input: [{type: 'text', text: '误发的消息'}]});
  const turnId = started.turn.id;
  assert.equal(turnId, `${desktopId}:step:0`);

  // Stale/wrong turnId is still rejected.
  await assert.rejects(
    read(desktopId, 'turn/interrupt', {turnId: `${desktopId}:step:999`}),
    e => e.code === 'STALE_TURN_ID' && e.data?.notSubmitted === true,
  );
  assert.equal(cancelCalls.length, 0);

  // Matching active native turnId succeeds and finalizes the mirror as interrupted.
  const stopped = await read(desktopId, 'turn/interrupt', {turnId});
  assert.equal(stopped.confirmed, true);
  assert.equal(stopped.status, 'stopped');
  assert.equal(cancelCalls.length, 1);
  assert.ok(events.some(e => e.method === 'turn/completed' && e.params?.turnId === turnId && e.params?.turn?.status === 'interrupted'));
});

test('AGY stays active across background task idle window, projects generic run_command, and avoids duplicate replay on wakeup continuation', async t => {
  const steps = [
    {type: 'CORTEX_STEP_TYPE_USER_INPUT', status: 'CORTEX_STEP_STATUS_DONE', userInput: {items: [{text: '跑完完整测试并汇报'}]}},
    {
      type: 'CORTEX_STEP_TYPE_GENERIC',
      status: 'CORTEX_STEP_STATUS_RUNNING',
      metadata: {
        toolCall: {
          id: 'call_bg_1',
          name: 'run_command',
          argumentsJson: JSON.stringify({CommandLine: './gradlew testReleaseUnitTest', toolSummary: 'Run unit tests'}),
        },
      },
      taskDetails: {id: 'task-1', progress: 'Compiling Kotlin sources...'},
    },
  ];
  let hasBackgroundTask = true;
  let summaryStatus = 'idle';
  const {runtime, events, read} = setup(t, {
    enableCliSource: false,
    pollIntervalMs: 0,
    stepPollIntervalMs: 0,
    readNativeCatalog: async () => ({
      sessions: [{
        ...session('bg-wakeup'),
        status: hasBackgroundTask ? 'active' : summaryStatus,
        nativeStatus: summaryStatus === 'active' ? 'CASCADE_RUN_STATUS_RUNNING' : 'CASCADE_RUN_STATUS_IDLE',
        hasBackgroundTask,
        lastUserInputStepIndex: 0,
        stepCount: steps.length,
        updatedAt: '2026-12-10T10:00:00Z',
      }],
    }),
    readNativeSteps: async (nativeId, offset) => ({
      steps: steps.slice(offset),
      stepOffset: offset,
      row: {
        sessionId: nativeId,
        status: hasBackgroundTask ? 'active' : summaryStatus,
        nativeStatus: summaryStatus === 'active' ? 'CASCADE_RUN_STATUS_RUNNING' : 'CASCADE_RUN_STATUS_IDLE',
        hasBackgroundTask,
        lastUserInputStepIndex: 0,
        stepCount: steps.length,
      },
    }),
  });

  await runtime.refreshThreadCatalog({force: true});
  const desktopId = 'antigravity:desktop:bg-wakeup';
  assert.equal(runtime.listThreadCatalog().active[0].status.type, 'active');

  // Calling thread/turns/list while active returns an inProgress turn even before step polling runs.
  const turnsWhileWaiting = await read(desktopId, 'thread/turns/list', {limit: 1});
  assert.equal(turnsWhileWaiting.data[0].status, 'inProgress');

  // Flip summary row to idle WITHOUT hasBackgroundTask, while step[1] is STILL CORTEX_STEP_STATUS_RUNNING:
  // refreshThreadCatalog must refuse premature completion!
  hasBackgroundTask = false;
  await runtime.refreshThreadCatalog({force: true});
  assert.equal(runtime.listThreadCatalog().active[0].status.type, 'active');
  assert.equal(events.some(e => e.method === 'turn/completed'), false);
  const startedCmd = events.find(e => e.method === 'item/started' && e.params?.item?.type === 'commandExecution');
  assert.ok(startedCmd);
  assert.equal(startedCmd.params.item.command, './gradlew testReleaseUnitTest');
  assert.equal(startedCmd.params.item.aggregatedOutput, 'Compiling Kotlin sources...');

  // Simulate reactive wakeup appending SYSTEM_MESSAGE + final PLANNER_RESPONSE and finishing step[1].
  steps[1].status = 'CORTEX_STEP_STATUS_DONE';
  steps[1].taskDetails.progress = 'BUILD SUCCESSFUL';
  steps.push(
    {type: 'CORTEX_STEP_TYPE_SYSTEM_MESSAGE', status: 'CORTEX_STEP_STATUS_DONE'},
    {type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE', status: 'CORTEX_STEP_STATUS_DONE', plannerResponse: {response: '测试全部通过！'}},
  );
  // refreshThreadCatalog sees idle and drains trailing steps BEFORE emitting turn/completed, then persists turns.
  await runtime.refreshThreadCatalog({force: true});
  assert.equal(runtime.listThreadCatalog().active[0].status.type, 'idle');
  assert.equal(events.filter(e => e.method === 'turn/completed').length, 1);
  assert.ok(events.some(e => e.method === 'item/completed' && e.params?.item?.type === 'agentMessage' && e.params.item.text === '测试全部通过！'));
  const finalRead = await read(desktopId, 'thread/read', {includeTurns: true});
  assert.ok(finalRead.thread.turns[0].items.some(it => it.type === 'agentMessage' && it.text === '测试全部通过！'));
  assert.ok(finalRead.thread.turns[0].items.some(it => it.type === 'commandExecution' && it.command === './gradlew testReleaseUnitTest' && it.aggregatedOutput === 'BUILD SUCCESSFUL'));
});

test('AGY finalized turn does not replay older steps when reactivated under the same lastUserInputStepIndex', async t => {
  const steps = [
    {type: 'CORTEX_STEP_TYPE_USER_INPUT', status: 'CORTEX_STEP_STATUS_DONE', userInput: {items: [{text: '第一波'}]}},
    {type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE', status: 'CORTEX_STEP_STATUS_DONE', plannerResponse: {response: '阶段一回复'}},
  ];
  let status = 'active';
  const offsetsRequested = [];
  const {runtime, events, read} = setup(t, {
    enableCliSource: false,
    pollIntervalMs: 0,
    stepPollIntervalMs: 15,
    readNativeCatalog: async () => ({
      sessions: [{
        ...session('same-base-wake'),
        status,
        nativeStatus: status === 'active' ? 'CASCADE_RUN_STATUS_RUNNING' : 'CASCADE_RUN_STATUS_IDLE',
        lastUserInputStepIndex: 0,
        stepCount: steps.length,
        updatedAt: `2026-12-10T10:00:0${steps.length}Z`,
      }],
    }),
    readNativeSteps: async (nativeId, offset) => {
      offsetsRequested.push(offset);
      return {
        steps: steps.slice(offset),
        stepOffset: offset,
        row: {
          sessionId: nativeId,
          status,
          nativeStatus: status === 'active' ? 'CASCADE_RUN_STATUS_RUNNING' : 'CASCADE_RUN_STATUS_IDLE',
          lastUserInputStepIndex: 0,
          stepCount: steps.length,
        },
      };
    },
  });

  await runtime.refreshThreadCatalog({force: true});
  const wait = async pred => { for (let i = 0; i < 100 && !pred(); i++) await new Promise(r => setTimeout(r, 10)); assert.ok(pred()); };
  await wait(() => events.some(e => e.method === 'item/completed' && e.params?.item?.text === '阶段一回复'));
  status = 'idle';
  await runtime.refreshThreadCatalog({force: true});
  await wait(() => events.filter(e => e.method === 'turn/completed').length === 1);

  const stage1Count = events.filter(e => e.method === 'item/completed' && e.params?.item?.text === '阶段一回复').length;
  assert.equal(stage1Count, 1);

  // Later wakeup continues at index 2 under the same lastUserInputStepIndex=0.
  offsetsRequested.length = 0;
  steps.push({type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE', status: 'CORTEX_STEP_STATUS_DONE', plannerResponse: {response: '阶段二补发'}});
  status = 'active';
  await runtime.refreshThreadCatalog({force: true});
  await wait(() => events.some(e => e.method === 'item/completed' && e.params?.item?.text === '阶段二补发'));

  // Resumed from offset 2 rather than re-scanning from 0 or re-emitting stage 1.
  assert.equal(offsetsRequested[0], 2);
  assert.equal(events.filter(e => e.method === 'item/completed' && e.params?.item?.text === '阶段一回复').length, 1);
  status = 'idle';
  await runtime.refreshThreadCatalog({force: true});
  const after = await read('antigravity:desktop:same-base-wake', 'thread/read', {includeTurns: true});
  assert.ok(after.thread.turns[0].items.some(it => it.text === '阶段二补发'));
});

test('AGY desktop mirror coalesces multi-step focus/plan updates in one scan and skips settled steps while earlier step runs', async t => {
  const steps = [
    {type: 'CORTEX_STEP_TYPE_USER_INPUT', status: 'CORTEX_STEP_STATUS_DONE', userInput: {items: [{text: '检查并执行'}]}},
    {type: 'CORTEX_STEP_TYPE_RUN_COMMAND', status: 'CORTEX_STEP_STATUS_RUNNING', runCommand: {commandLine: 'grep -rn foo .', cwd: '/projects/same'}},
    {type: 'CORTEX_STEP_TYPE_GENERIC', status: 'CORTEX_STEP_STATUS_DONE', metadata: {toolCall: {name: 'update_focus', argumentsJson: JSON.stringify({focus: '步骤一焦点'})}}},
    {type: 'CORTEX_STEP_TYPE_GENERIC', status: 'CORTEX_STEP_STATUS_DONE', metadata: {toolCall: {name: 'update_steps', argumentsJson: JSON.stringify({steps: [{title: '一步', status: 'in_progress'}]})}}},
    {type: 'CORTEX_STEP_TYPE_GENERIC', status: 'CORTEX_STEP_STATUS_DONE', metadata: {toolCall: {name: 'update_focus', argumentsJson: JSON.stringify({focus: '步骤二焦点'})}}},
    {type: 'CORTEX_STEP_TYPE_GENERIC', status: 'CORTEX_STEP_STATUS_DONE', metadata: {toolCall: {name: 'update_steps', argumentsJson: JSON.stringify({steps: [{title: '一步', status: 'done'}, {title: '二步', status: 'in_progress'}]})}}},
    {type: 'CORTEX_STEP_TYPE_GENERIC', status: 'CORTEX_STEP_STATUS_DONE', metadata: {toolCall: {name: 'update_focus', argumentsJson: JSON.stringify({focus: '最新当前焦点'})}}},
  ];
  let pollCount = 0;
  const {runtime, events} = setup(t, {
    enableCliSource: false,
    pollIntervalMs: 0,
    stepPollIntervalMs: 15,
    readNativeCatalog: async () => ({
      sessions: [{
        ...session('no-flicker'),
        status: 'active',
        nativeStatus: 'CASCADE_RUN_STATUS_RUNNING',
        lastUserInputStepIndex: 0,
        stepCount: steps.length,
        updatedAt: `2026-12-10T11:00:0${steps.length}Z`,
      }],
    }),
    readNativeSteps: async (nativeId, offset) => {
      pollCount += 1;
      return {
        steps: steps.slice(offset),
        stepOffset: offset,
        row: {
          sessionId: nativeId,
          status: 'active',
          nativeStatus: 'CASCADE_RUN_STATUS_RUNNING',
          lastUserInputStepIndex: 0,
          stepCount: steps.length,
        },
      };
    },
  });

  await runtime.refreshThreadCatalog({force: true});
  const wait = async pred => { for (let i = 0; i < 100 && !pred(); i++) await new Promise(r => setTimeout(r, 10)); assert.ok(pred()); };
  await wait(() => events.some(e => e.method === 'item/completed' && e.params?.item?.id?.endsWith(':focus') && e.params.item.summary?.[0] === '最新当前焦点'));
  await wait(() => events.some(e => e.method === 'turn/plan/updated'));

  const initialFocusEvents = events.filter(e => e.method === 'item/completed' && e.params?.item?.id?.endsWith(':focus'));
  const initialPlanEvents = events.filter(e => e.method === 'turn/plan/updated');
  assert.deepEqual(initialFocusEvents.map(e => e.params.item.summary[0]), ['最新当前焦点']);
  assert.equal(initialPlanEvents.length, 1);
  assert.deepEqual(initialPlanEvents[0].params.plan, [
    {step: '一步', status: 'completed'},
    {step: '二步', status: 'inProgress'},
  ]);

  // Step[1] stays RUNNING across multiple subsequent polls; already-settled focus/plan steps must never re-emit or flicker.
  const pollsBefore = pollCount;
  await wait(() => pollCount >= pollsBefore + 3);
  assert.equal(events.filter(e => e.method === 'item/completed' && e.params?.item?.id?.endsWith(':focus')).length, 1);
  assert.equal(events.filter(e => e.method === 'turn/plan/updated').length, 1);

  // Adding a brand-new focus step emits only the new focus cleanly.
  steps.push({
    type: 'CORTEX_STEP_TYPE_GENERIC',
    status: 'CORTEX_STEP_STATUS_DONE',
    metadata: {toolCall: {name: 'update_focus', argumentsJson: JSON.stringify({focus: '后续新焦点'})}},
  });
  await wait(() => events.some(e => e.method === 'item/completed' && e.params?.item?.summary?.[0] === '后续新焦点'));
  assert.deepEqual(
    events.filter(e => e.method === 'item/completed' && e.params?.item?.id?.endsWith(':focus')).map(e => e.params.item.summary[0]),
    ['最新当前焦点', '后续新焦点'],
  );
});

test('AGY desktop mirror settles IDLE conversation with orphaned background task and bypassed RUNNING step after all-done checklist + reply', async t => {
  const steps = [
    {type: 'CORTEX_STEP_TYPE_USER_INPUT', status: 'CORTEX_STEP_STATUS_DONE', userInput: {items: [{text: '执行桌面重构与验证'}]}},
    {type: 'CORTEX_STEP_TYPE_RUN_COMMAND', status: 'CORTEX_STEP_STATUS_RUNNING', runCommand: {commandLine: 'grep -rn foo /data/projects', cwd: '/projects/same'}},
    {type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE', status: 'CORTEX_STEP_STATUS_DONE', plannerResponse: {thinking: '绕过卡住命令继续推进'}},
    {type: 'CORTEX_STEP_TYPE_GENERIC', status: 'CORTEX_STEP_STATUS_DONE', metadata: {toolCall: {name: 'update_focus', argumentsJson: JSON.stringify({focus: '完成重构与测试验证'})}}},
  ];
  for (let i = 0; i < 16; i += 1) {
    steps.push({type: 'CORTEX_STEP_TYPE_GENERIC', status: 'CORTEX_STEP_STATUS_DONE', metadata: {toolCall: {name: 'view_file', argumentsJson: JSON.stringify({Path: `/projects/same/file${i}.kt`})}}});
  }
  const concludedSteps = [
    ...steps,
    {
      type: 'CORTEX_STEP_TYPE_GENERIC',
      status: 'CORTEX_STEP_STATUS_DONE',
      metadata: {
        toolCall: {
          name: 'update_steps',
          argumentsJson: JSON.stringify({
            steps: [
              {title: '审阅现状', status: 'done'},
              {title: '重构代码', status: 'done'},
              {title: '补充单测', status: 'done'},
              {title: '真机验证', status: 'done'},
            ],
          }),
        },
      },
    },
    {type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE', status: 'CORTEX_STEP_STATUS_DONE', plannerResponse: {response: '全部完成，已真机验证。'}},
  ];

  // Live session finishes while an orphaned early RUN_COMMAND remains RUNNING and ListBackgroundTasks flags hasBackgroundTask.
  const activeSteps = [...steps];
  let liveNativeStatus = 'CASCADE_RUN_STATUS_RUNNING';
  const {runtime, events, read} = setup(t, {
    enableCliSource: false,
    pollIntervalMs: 0,
    stepPollIntervalMs: 0,
    readNativeCatalog: async () => ({
      sessions: [
        {
          ...session('carplay-live-bg'),
          status: 'active',
          nativeStatus: liveNativeStatus,
          hasBackgroundTask: true,
          backgroundTaskStepIndices: [1],
          lastUserInputStepIndex: 0,
          stepCount: activeSteps.length,
          updatedAt: '2026-12-10T11:30:00Z',
        },
        {
          ...session('carplay-cold-bg'),
          status: 'active',
          nativeStatus: 'CASCADE_RUN_STATUS_IDLE',
          hasBackgroundTask: true,
          backgroundTaskStepIndices: [1],
          lastUserInputStepIndex: 0,
          stepCount: concludedSteps.length,
          updatedAt: '2026-12-10T11:31:00Z',
        },
      ],
    }),
    readNativeSteps: async (nativeId, offset) => {
      const srcSteps = nativeId === 'carplay-cold-bg' ? concludedSteps : activeSteps;
      const ns = nativeId === 'carplay-cold-bg' ? 'CASCADE_RUN_STATUS_IDLE' : liveNativeStatus;
      return {
        steps: srcSteps.slice(offset),
        stepOffset: offset,
        row: {
          sessionId: nativeId,
          status: 'active',
          nativeStatus: ns,
          hasBackgroundTask: true,
          backgroundTaskStepIndices: [1],
          lastUserInputStepIndex: 0,
          stepCount: srcSteps.length,
        },
      };
    },
  });

  await runtime.refreshThreadCatalog({force: true});
  const liveRow1 = runtime.listThreadCatalog().active.find(r => r.id === 'antigravity:desktop:carplay-live-bg');
  const coldRow1 = runtime.listThreadCatalog().active.find(r => r.id === 'antigravity:desktop:carplay-cold-bg');
  assert.equal(liveRow1.status.type, 'active');
  // Cold session that already concluded on desktop is classified as idle on first discovery despite orphaned background flag.
  assert.equal(coldRow1.status.type, 'idle');

  // Now live session finishes on desktop with CASCADE_RUN_STATUS_IDLE while orphaned hasBackgroundTask stays true.
  activeSteps.splice(0, activeSteps.length, ...concludedSteps);
  liveNativeStatus = 'CASCADE_RUN_STATUS_IDLE';
  await runtime.refreshThreadCatalog({force: true});
  const liveRow2 = runtime.listThreadCatalog().active.find(r => r.id === 'antigravity:desktop:carplay-live-bg');
  assert.equal(liveRow2.status.type, 'idle');
  assert.equal(events.filter(e => e.method === 'turn/completed' && e.params?.threadId === 'antigravity:desktop:carplay-live-bg').length, 1);

  const threadRead = await read('antigravity:desktop:carplay-live-bg', 'thread/read', {includeTurns: true});
  assert.equal(threadRead.thread.status.type, 'idle');
  assert.equal(threadRead.thread.turns[0].status, 'completed');
  assert.equal(threadRead.thread.turns[0].items.some(it => it.status === 'inProgress'), false);
  assert.ok(threadRead.thread.turns[0].items.some(it => it.type === 'agentMessage' && it.text === '全部完成，已真机验证。'));

  // Subsequent catalog polls with the same signature keep both conversations idle without re-triggering.
  await runtime.refreshThreadCatalog({force: true});
  assert.equal(runtime.listThreadCatalog().active.find(r => r.id === 'antigravity:desktop:carplay-live-bg').status.type, 'idle');
  assert.equal(runtime.listThreadCatalog().active.find(r => r.id === 'antigravity:desktop:carplay-cold-bg').status.type, 'idle');
  assert.equal(events.filter(e => e.method === 'turn/completed' && e.params?.threadId === 'antigravity:desktop:carplay-live-bg').length, 1);
});

test('AGY tail-windowed sync loads only tail window, incrementally tracks updates, expands cleanly across 600 steps to step 0, and never emits pseudo turnIds', async t => {
  const steps = [];
  const makeTurnSteps = (turnNum, {withCodeEdit = true, extraThink = false} = {}) => {
    const out = [
      {type: 'CORTEX_STEP_TYPE_USER_INPUT', status: 'CORTEX_STEP_STATUS_DONE', userInput: {items: [{text: `问题 ${turnNum}`}]}},
      {type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE', status: 'CORTEX_STEP_STATUS_DONE', plannerResponse: {thinking: `分析问题 ${turnNum}`}},
      {type: 'CORTEX_STEP_TYPE_RUN_COMMAND', status: 'CORTEX_STEP_STATUS_DONE', runCommand: {commandLine: `cmd-${turnNum}`, cwd: '/projects/same', exitCode: 0}},
    ];
    if (withCodeEdit) {
      out.push({
        type: 'CORTEX_STEP_TYPE_CODE_ACTION',
        status: 'CORTEX_STEP_STATUS_DONE',
        codeAction: {actionResult: {edit: {absoluteUri: 'file:///projects/same/App.kt'}}},
      });
    }
    if (extraThink) {
      out.push(
        {type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE', status: 'CORTEX_STEP_STATUS_DONE', plannerResponse: {thinking: `二次确认 ${turnNum}`}},
        {type: 'CORTEX_STEP_TYPE_RUN_COMMAND', status: 'CORTEX_STEP_STATUS_DONE', runCommand: {commandLine: `verify-${turnNum}`, cwd: '/projects/same', exitCode: 0}},
      );
    }
    out.push({
      type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE',
      status: 'CORTEX_STEP_STATUS_DONE',
      plannerResponse: {response: `回答 ${turnNum}`},
    });
    return out;
  };
  for (let n = 1; n <= 120; n++) {
    steps.push(...makeTurnSteps(n));
  }
  assert.equal(steps.length, 600);

  let updatedAt = '2026-12-10T12:00:00Z';
  let lastUserInputStepIndex = 595;
  const stepOffsetsRequested = [];
  const {runtime, read} = setup(t, {
    enableCliSource: false,
    pollIntervalMs: 0,
    stepPollIntervalMs: 0,
    readNativeCatalog: async () => ({
      sessions: [{
        ...session('windowed-600'),
        status: 'idle',
        nativeStatus: 'CASCADE_RUN_STATUS_IDLE',
        lastUserInputStepIndex,
        stepCount: steps.length,
        updatedAt,
      }],
    }),
    readNativeSteps: async (nativeId, offset) => {
      stepOffsetsRequested.push(offset);
      return {
        steps: steps.slice(offset),
        stepOffset: offset,
        row: {
          sessionId: nativeId,
          status: 'idle',
          nativeStatus: 'CASCADE_RUN_STATUS_IDLE',
          lastUserInputStepIndex,
          stepCount: steps.length,
        },
      };
    },
  });

  await runtime.refreshThreadCatalog({force: true});
  const desktopId = 'antigravity:desktop:windowed-600';

  // 1) Metadata-only thread/read(includeTurns: false) must never read steps from language_server.
  stepOffsetsRequested.length = 0;
  const metaRead = await read(desktopId, 'thread/read', {includeTurns: false});
  assert.equal(metaRead.thread.id, desktopId);
  assert.deepEqual(stepOffsetsRequested, []);

  // 2) Initial thread/items/list fetches only a recent tail window (never offset=0).
  const page1 = await read(desktopId, 'thread/items/list', {limit: 30, sortDirection: 'desc'});
  assert.equal(stepOffsetsRequested.length, 1);
  assert.ok(stepOffsetsRequested[0] >= 400, `expected tail offset >= 400, got ${stepOffsetsRequested[0]}`);
  assert.ok(page1.nextCursor);
  const tailMsg = page1.data[0];
  assert.equal(tailMsg.item.type, 'agentMessage');
  assert.equal(tailMsg.item.text, '回答 120');
  assert.equal(tailMsg.turnId, `${desktopId}:step:595`);
  assert.equal(tailMsg.item.id, `${desktopId}:step:595:step:599:message`);

  // 3) Unchanged subsequent read triggers 0 step reads.
  stepOffsetsRequested.length = 0;
  await read(desktopId, 'thread/items/list', {limit: 30, sortDirection: 'desc'});
  assert.deepEqual(stepOffsetsRequested, []);

  // 4) Appending turn 121 triggers incremental tail sync starting from recent turn offset (never 0).
  const turn121Start = steps.length;
  steps.push(...makeTurnSteps(121, {extraThink: true}));
  lastUserInputStepIndex = turn121Start;
  updatedAt = '2026-12-10T12:01:00Z';
  const latestPage = await read(desktopId, 'thread/items/list', {limit: 30, sortDirection: 'desc'});
  assert.equal(stepOffsetsRequested.length, 1);
  assert.ok(stepOffsetsRequested[0] >= 580, `expected incremental offset >= 580, got ${stepOffsetsRequested[0]}`);
  assert.equal(latestPage.data[0].item.text, '回答 121');
  assert.equal(latestPage.data[0].turnId, `${desktopId}:step:${turn121Start}`);

  // 5) Paginate backward all the way to step 0 without duplicates, omissions, or pseudo turnIds.
  const collectedDescending = [...latestPage.data];
  let cursor = latestPage.nextCursor;
  const seenCursors = new Set();
  for (let guard = 0; guard < 50 && cursor != null; guard++) {
    assert.equal(seenCursors.has(cursor), false, `cursor repeated: ${cursor}`);
    seenCursors.add(cursor);
    const nextPage = await read(desktopId, 'thread/items/list', {limit: 30, sortDirection: 'desc', cursor});
    assert.ok(nextPage.data.length > 0);
    collectedDescending.push(...nextPage.data);
    cursor = nextPage.nextCursor;
  }
  assert.equal(cursor, null);

  const ascending = [...collectedDescending].reverse();
  const keys = ascending.map(r => `${r.turnId}/${r.item.id}`);
  assert.equal(new Set(keys).size, keys.length);

  // Compare exact turn boundaries and item IDs against a full read(includeTurns: true).
  const fullRead = await read(desktopId, 'thread/read', {includeTurns: true});
  assert.equal(fullRead.thread.turns.length, 121);
  const fullKeys = fullRead.thread.turns.flatMap(t => t.items.map(it => `${t.id}/${it.id}`));
  assert.deepEqual(keys, fullKeys);
});

test('AGY thread/items/list with limit=120 keeps 3 complete heavy-tool turns aligned to userMessage', async t => {
  const steps = [];
  for (let i = 1; i <= 8; i++) {
    steps.push({
      type: 'CORTEX_STEP_TYPE_USER_INPUT',
      status: 'CORTEX_STEP_STATUS_DONE',
      userInput: {items: [{text: `重工具问题 ${i}`}]},
    });
    for (let j = 1; j <= 35; j++) {
      steps.push({
        type: 'CORTEX_STEP_TYPE_RUN_COMMAND',
        status: 'CORTEX_STEP_STATUS_DONE',
        runCommand: {commandLine: `echo step-${i}-${j}`, exitCode: 0},
      });
    }
    steps.push({
      type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE',
      status: 'CORTEX_STEP_STATUS_DONE',
      plannerResponse: {response: `重工具回答 ${i}`},
    });
  }

  const {runtime, read} = setup(t, {
    pollIntervalMs: 0,
    stepPollIntervalMs: 0,
    readNativeCatalog: async () => ({
      sessions: [{
        ...session('heavy-tools-8'),
        status: 'idle',
        nativeStatus: 'CASCADE_RUN_STATUS_IDLE',
        stepCount: steps.length,
        lastUserInputStepIndex: steps.length - 37,
      }],
    }),
    readNativeSteps: async (nativeId, offset) => ({
      steps: steps.slice(offset),
      stepOffset: offset,
      row: {
        sessionId: nativeId,
        status: 'idle',
        stepCount: steps.length,
      },
    }),
  });

  await runtime.refreshThreadCatalog({force: true});
  const desktopId = 'antigravity:desktop:heavy-tools-8';

  const page1 = await read(desktopId, 'thread/items/list', {limit: 120, sortDirection: 'desc'});
  assert.equal(new Set(page1.data.map(r => r.turnId)).size, 3);
  assert.equal(page1.data.filter(r => r.item.type === 'userMessage').length, 3);
  assert.equal(page1.data.filter(r => r.item.type === 'agentMessage').length, 3);
  assert.equal(page1.data[page1.data.length - 1].item.type, 'userMessage');
  assert.ok(page1.nextCursor);

  const page2 = await read(desktopId, 'thread/items/list', {limit: 120, sortDirection: 'desc', cursor: page1.nextCursor});
  assert.equal(new Set(page2.data.map(r => r.turnId)).size, 3);
  assert.equal(page2.data.filter(r => r.item.type === 'userMessage').length, 3);
  assert.equal(page2.data.filter(r => r.item.type === 'agentMessage').length, 3);
  assert.equal(page2.data[page2.data.length - 1].item.type, 'userMessage');
  assert.ok(page2.nextCursor);

  const page3 = await read(desktopId, 'thread/items/list', {limit: 120, sortDirection: 'desc', cursor: page2.nextCursor});
  assert.equal(new Set(page3.data.map(r => r.turnId)).size, 2);
  assert.equal(page3.data.filter(r => r.item.type === 'userMessage').length, 2);
  assert.equal(page3.data.filter(r => r.item.type === 'agentMessage').length, 2);
  assert.equal(page3.nextCursor, null);

  const allDescending = [...page1.data, ...page2.data, ...page3.data];
  const allKeys = allDescending.map(r => `${r.turnId}/${r.item.id}`);
  assert.equal(new Set(allKeys).size, allKeys.length);

  const fullRead = await read(desktopId, 'thread/read', {includeTurns: true});
  const fullKeys = fullRead.thread.turns.flatMap(turn => turn.items.map(it => `${turn.id}/${it.id}`)).reverse();
  assert.deepEqual(allKeys, fullKeys);
});
