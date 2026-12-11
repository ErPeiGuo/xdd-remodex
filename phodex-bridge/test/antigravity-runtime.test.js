const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const {createAntigravityRuntime, promptBlocks} = require('../src/antigravity-runtime');
const {AntigravityPocRuntime} = require('../src/antigravity-poc-runtime');
const {createAntigravityAccount, normalizeQuota} = require('../src/antigravity-account');

function setup(t, mode = 'normal', extra = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-runtime-'));
  const events = [], errors = [], waiters = [];
  const options = {command: process.execPath, stateDir: dir, discover: false, desktopDataDir: null, onNotification(message) {
    events.push(structuredClone(message));
    for (const waiter of [...waiters]) if (waiter.method === message.method) {waiters.splice(waiters.indexOf(waiter), 1); waiter.resolve(message);}
  }, onError(error) {errors.push(error);},
  createClient: () => new AntigravityPocRuntime({command: process.execPath,
    args: [path.join(__dirname, 'fixtures/acp-agent.js'), mode], timeoutMs: 2000}), ...extra};
  const runtime = createAntigravityRuntime(options);
  t.after(async () => {await runtime.shutdown(); fs.rmSync(dir, {recursive: true, force: true});});
  const next = method => new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`missing ${method}`)), 4000);
    waiters.push({method, resolve(message) {clearTimeout(timer); resolve(message);}});
  });
  return {runtime, events, errors, options, next, dir};
}
async function start(runtime) {return (await runtime.handleRequest({method: 'thread/start', params: {runtimeProvider: 'antigravity', cwd: __dirname}})).thread;}
function turn(runtime, id, text = 'hello') {return runtime.handleRequest({method: 'turn/start', params: {threadId: id, input: [{type: 'text', text}]}});}

test('adapter streams stable IDs, restores its own history after restart and uses stable item cursors', async t => {
  const {runtime, options, next, events} = setup(t);
  const thread = await start(runtime);
  assert.equal(thread.id, 'antigravity:session-1');
  let done = next('turn/completed'); await turn(runtime, thread.id); await done;
  const page = await runtime.handleRequest({method: 'thread/items/list', params: {threadId: thread.id, limit: 1}});
  assert.equal(page.data[0].item.text, '你好'); assert.ok(page.nextCursor);
  const delta = events.find(m => m.method === 'item/agentMessage/delta');
  assert.equal(delta.params.itemId, page.data[0].item.id);
  // A new turn must not shift the older-page cursor.
  done = next('turn/completed'); await turn(runtime, thread.id, 'second'); await done;
  const older = await runtime.handleRequest({method: 'thread/items/list', params: {threadId: thread.id, cursor: page.nextCursor}});
  assert.equal(older.data.length, 1); assert.equal(older.data[0].item.type, 'userMessage');
  await runtime.shutdown();
  const restored = createAntigravityRuntime(options); t.after(() => restored.shutdown());
  const read = await restored.handleRequest({method: 'thread/resume', params: {threadId: thread.id}});
  assert.equal(read.thread.turns.length, 2);
  assert.equal(read.thread.turns[0].items[1].id, delta.params.itemId);
  assert.equal(restored.listThreadCatalog().active.length, 1);
});
test('approval stays pending until exact user decision; late responses are owned and harmless', async t => {
  const {runtime, next} = setup(t, 'permission');
  const thread = await start(runtime);
  const approval = next('item/commandExecution/requestApproval'), done = next('turn/completed');
  await turn(runtime, thread.id);
  const request = await approval;
  assert.equal(request.params.threadId, thread.id);
  assert.equal(runtime.handleClientResponse({id: request.id, result: {decision: 'accept'}}), true);
  assert.equal((await done).params.turn.status, 'completed');
  assert.equal(runtime.ownsClientResponse({id: request.id}), true);
  assert.equal(runtime.handleClientResponse({id: request.id, result: {decision: 'accept'}}), false);
});
test('cancel resolves approval and does not invent success', async t => {
  const {runtime, next} = setup(t, 'permission'); const thread = await start(runtime);
  const approval = next('item/commandExecution/requestApproval'), done = next('turn/completed');
  const accepted = await turn(runtime, thread.id); const request = await approval;
  await assert.rejects(
    runtime.handleRequest({method: 'turn/interrupt', params: {threadId: thread.id, turnId: 'agy-turn:wrong'}}),
    e => e.code === 'STALE_TURN_ID' && e.data.notSubmitted === true,
  );
  const interruptRes = await runtime.handleRequest({method: 'turn/interrupt', params: {threadId: thread.id, turnId: accepted.turn.id}});
  assert.equal(interruptRes.status, 'accepted');
  assert.equal(interruptRes.confirmed, false);
  assert.equal(interruptRes.scope, 'acp');
  assert.equal(interruptRes.turnId, accepted.turn.id);
  assert.equal((await done).params.turn.status, 'interrupted');
  assert.equal(runtime.handleClientResponse({id: request.id, result: {decision: 'accept'}}), false);
});
test('busy turns cannot be resubmitted or settings changed; timeout retains unknown outcome and cause', async t => {
  const {runtime, next} = setup(t, 'wait', {promptTimeoutMs: 100}); const thread = await start(runtime);
  const done = next('turn/completed'); await turn(runtime, thread.id);
  await assert.rejects(turn(runtime, thread.id), {code: 'SESSION_BUSY'});
  const completion = await done;
  assert.equal(completion.params.turn.status, 'failed');
  assert.equal(completion.params.turn.error.diagnostic.code, 'RPC_TIMEOUT');
  assert.equal(completion.params.turn.error.diagnostic.data.outcome, 'unknown');
});
test('process crash preserves original exit code, stage and stderr in history', async t => {
  const {runtime, next} = setup(t, 'crash'); const thread = await start(runtime);
  const done = next('turn/completed'); await turn(runtime, thread.id); await done;
  const {thread: read} = await runtime.handleRequest({method: 'thread/read', params: {threadId: thread.id}});
  const d = read.turns[0].error.diagnostic;
  assert.equal(d.stage, 'session/prompt'); assert.equal(d.cause.data.exitCode, 7);
  assert.match(d.cause.data.stderr, /original upstream failure/);
});
test('routing isolates AGY IDs, disabled models are empty, unsupported edits fail without touching Codex', async t => {
  const {runtime} = setup(t);
  assert.equal(runtime.shouldHandleRequest({method: 'turn/start', params: {threadId: 'codex-id'}}), false);
  assert.equal(runtime.shouldHandleRequest({method: 'thread/start', params: {model: 'antigravity/model'}}), true);
  const thread = await start(runtime);
  await assert.rejects(runtime.handleRequest({method: 'remodex/message/editResend', params: {threadId: thread.id}}), {code: -32601});
  await assert.rejects(runtime.handleRequest({method: 'thread/resume', params: {threadId: thread.id, cwd: '/different'}}), {code: 'CWD_MISMATCH'});
  assert.deepEqual(await createAntigravityAccount({}).models(), {data: [], enabled: false});
});
test('corrupt storage is reported and never silently replaced with an empty successful catalog', async t => {
  const {runtime, dir} = setup(t);
  fs.writeFileSync(path.join(dir, 'a'.repeat(64) + '.json'), '{broken');
  assert.throws(() => runtime.listThreadCatalog(), e => e.code === 'STORAGE_FAILED' && e.cause.name === 'SyntaxError');
  await assert.rejects(start(runtime), {code: 'STORAGE_FAILED'});
});
test('quota reads exact remaining fractions, treats epoch reset as unknown, rejects malformed data', async () => {
  const data = {groups: [{name: 'Gemini', buckets: [{id: 'weekly', name: 'Weekly', window: 'weekly', remaining_fraction: .25, reset_time: '1970-01-01T00:00:00Z'}]}]};
  let calls = 0;
  const account = createAntigravityAccount({command: 'agy', read: async () => {calls++; return data;}});
  const [a, b] = await Promise.all([account.status(), account.status()]);
  assert.equal(calls, 1); assert.deepEqual(a.groups, b.groups);
  assert.equal(a.groups[0].buckets[0].remainingFraction, .25);
  assert.equal(a.groups[0].buckets[0].resetAt, null);
  assert.equal(a.accountSwitchSupported, false);
  assert.throws(() => normalizeQuota({}), {code: 'PROTOCOL_ERROR'});
  data.groups[0].buckets[0].remaining_fraction = '0';
  assert.throws(() => normalizeQuota(data), {code: 'PROTOCOL_ERROR'});
});
test('image mapping is explicit and never silently drops unsupported attachment types', () => {
  assert.deepEqual(promptBlocks([{type: 'image', url: 'data:image/png;base64,YQ=='}]), [{type: 'image', mimeType: 'image/png', data: 'YQ=='}]);
  assert.throws(() => promptBlocks([{type: 'localImage', path: '/tmp/a'}]), {code: 'UNSUPPORTED_INPUT'});
});

test('full-access AGY sessions auto-approve ACP permissions without prompting and persist across settings updates', async t => {
  const {runtime, events, next} = setup(t, 'permission');
  const created = (await runtime.handleRequest({
    method: 'thread/start',
    params: {runtimeProvider: 'antigravity', cwd: __dirname, approvalPolicy: 'never', sandboxPolicy: {type: 'dangerFullAccess'}},
  })).thread;
  assert.equal(created.approvalPolicy, 'never');
  assert.equal(created.sandboxPolicy.type, 'dangerFullAccess');
  const done = next('turn/completed');
  await turn(runtime, created.id);
  assert.equal((await done).params.turn.status, 'completed');
  assert.equal(events.some(e => e.method === 'item/commandExecution/requestApproval'), false);

  // Switch to on-request via thread/settings/update -> subsequent turn prompts for approval.
  const updated = await runtime.handleRequest({
    method: 'thread/settings/update',
    params: {threadId: created.id, approvalPolicy: 'on-request', sandboxPolicy: {type: 'workspaceWrite'}},
  });
  assert.equal(updated.threadSettings.approvalPolicy, 'on-request');
  assert.equal(updated.threadSettings.sandboxPolicy.type, 'workspaceWrite');
  const approval = next('item/commandExecution/requestApproval');
  const done2 = next('turn/completed');
  await turn(runtime, created.id, 'need approval now');
  const req = await approval;
  assert.equal(runtime.handleClientResponse({id: req.id, result: {decision: 'accept'}}), true);
  assert.equal((await done2).params.turn.status, 'completed');
});
