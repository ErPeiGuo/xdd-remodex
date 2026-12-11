const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const {
  createAntigravityPredictor,
  formatTurnsForPrediction,
  parsePredictionJson,
} = require('../src/antigravity-prediction');
const {resolveLowEffortPredictionModel} = require('../src/antigravity-native-catalog');
const {createAntigravityRuntime} = require('../src/antigravity-runtime');

test('resolveLowEffortPredictionModel maps each session model family to its Low thinking tier', () => {
  const configs = {
    defaultOverrideModelConfig: {modelOrAlias: {model: 'MODEL_M533'}},
    clientModelConfigs: [
      {label: 'Gemini 4 Neon (High)', modelId: 'gemini-4-neon-high', modelOrAlias: {model: 'MODEL_M532'}},
      {label: 'Gemini 4 Neon (Low)', modelId: 'gemini-4-neon-low', modelOrAlias: {model: 'MODEL_M534'}},
      {label: 'Gemini 4 Hydrogen (High)', modelId: 'gemini-4-hydrogen-high', modelOrAlias: {model: 'MODEL_M525'}},
      {label: 'Gemini 4 Hydrogen (Low)', modelId: 'gemini-4-hydrogen-low', modelOrAlias: {model: 'MODEL_M527'}},
      {label: 'Gemini 4 Carbon (High)', modelId: 'gemini-4-carbon-high', modelOrAlias: {model: 'MODEL_M427'}},
      {label: 'Gemini 4 Carbon (Low)', modelId: 'gemini-4-carbon-low', modelOrAlias: {model: 'MODEL_M438'}},
      {label: 'Orchestrator (Neon)', modelId: 'orchestrator-neon', modelOrAlias: {model: 'MODEL_M537'}},
      {label: 'Claude Opus 5.5 (High)', modelId: 'claude-opus-5-5-high', modelOrAlias: {model: 'MODEL_M402'}},
      {label: 'Claude Opus 5.5 (Low)', modelId: 'claude-opus-5-5-low', modelOrAlias: {model: 'MODEL_M400'}},
    ],
  };

  assert.equal(resolveLowEffortPredictionModel(configs, 'antigravity/gemini-4-neon-high'), 'MODEL_M534');
  assert.equal(resolveLowEffortPredictionModel(configs, 'antigravity/gemini-4-carbon-high'), 'MODEL_M438');
  assert.equal(resolveLowEffortPredictionModel(configs, 'antigravity/claude-opus-5-5-high'), 'MODEL_M400');
  assert.equal(resolveLowEffortPredictionModel(configs, 'antigravity/orchestrator-neon'), 'MODEL_M534');
  assert.equal(resolveLowEffortPredictionModel(configs, null), 'MODEL_M527');
});

test('formatTurnsForPrediction extracts concise recent dialogue and omits tools/thinking', () => {
  const turns = [
    {
      id: 't1',
      status: 'completed',
      items: [
        {type: 'userMessage', content: [{type: 'localImage', path: '/tmp/a.png'}, {type: 'text', text: '帮我看下截图'}]},
        {type: 'reasoning', text: 'internal thought'},
        {type: 'commandExecution', command: 'ls -la', aggregatedOutput: 'huge output'},
        {type: 'agentMessage', text: '截图显示停止按钮报错，我已修好，要现在热更新吗？'},
      ],
    },
  ];
  const prompt = formatTurnsForPrediction(turns);
  assert.match(prompt, /帮我看下截图/);
  assert.match(prompt, /\[图片附件\]/);
  assert.match(prompt, /要现在热更新吗/);
  assert.doesNotMatch(prompt, /internal thought/);
  assert.doesNotMatch(prompt, /huge output/);
});

test('parsePredictionJson handles clean JSON, fenced JSON, null skip, and rejects malformed output', () => {
  assert.equal(parsePredictionJson('{"suggestion": "热更新吧"}'), '热更新吧');
  assert.equal(parsePredictionJson('```json\n{"suggestion": "测试一下"}\n```'), '测试一下');
  assert.equal(parsePredictionJson('{"suggestion": null}'), null);
  assert.equal(parsePredictionJson('{"suggestion": "   "}'), null);
  assert.throws(() => parsePredictionJson('not json'), e => e.code === 'PROTOCOL_ERROR');
  assert.throws(() => parsePredictionJson('{}'), e => e.code === 'PROTOCOL_ERROR');
});

test('createAntigravityPredictor caches results (including null), coalesces concurrent reads, and supersedes on new turn', async t => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-pred-test-'));
  t.after(() => fs.rmSync(dir, {recursive: true, force: true}));

  let calls = 0;
  let releaseModel = null;
  let responsePayload = '{"suggestion": "按方案一接入"}';
  const snapshot = {
    isActive: false,
    model: 'antigravity/gemini-4-neon-high',
    turns: [
      {
        id: 'antigravity:desktop:c1:step:10',
        status: 'completed',
        items: [
          {type: 'userMessage', content: [{type: 'text', text: '用哪个模型好'}]},
          {type: 'agentMessage', text: '建议方案一跟随会话模型 Low 档，要现在接入吗？'},
        ],
      },
    ],
  };

  const predictor = createAntigravityPredictor({
    cacheDir: dir,
    getSessionSnapshot: async () => snapshot,
    callModel: async req => {
      calls++;
      assert.equal(req.sessionModel, 'antigravity/gemini-4-neon-high');
      if (releaseModel) await new Promise(resolve => { releaseModel = resolve; });
      return {response: responsePayload};
    },
  });

  // Concurrent reads coalesce into a single model invocation and persist to disk.
  const [r1, r2] = await Promise.all([
    predictor.read({threadId: 'antigravity:desktop:c1', sourceTurnId: 'antigravity:desktop:c1:step:10', trigger: 'catch_up'}),
    predictor.read({threadId: 'antigravity:desktop:c1', sourceTurnId: 'antigravity:desktop:c1:step:10', trigger: 'catch_up'}),
  ]);
  assert.deepEqual(r1, {sourceTurnId: 'antigravity:desktop:c1:step:10', text: '按方案一接入'});
  assert.deepEqual(r2, r1);
  assert.equal(calls, 1);

  // Fresh predictor instance hits the persisted cache without calling the model again.
  const reopened = createAntigravityPredictor({
    cacheDir: dir,
    getSessionSnapshot: async () => snapshot,
    callModel: async () => { calls++; return {response: '{"suggestion": "should not run"}'}; },
  });
  assert.deepEqual(
    await reopened.read({threadId: 'antigravity:desktop:c1', sourceTurnId: 'antigravity:desktop:c1:step:10'}),
    {sourceTurnId: 'antigravity:desktop:c1:step:10', text: '按方案一接入'},
  );
  assert.equal(calls, 1);

  // Explicit null skip is cached too.
  snapshot.turns.push({
    id: 'antigravity:desktop:c1:step:20',
    status: 'completed',
    items: [{type: 'userMessage', content: [{type: 'text', text: '好的谢谢'}]}, {type: 'agentMessage', text: '不客气！'}],
  });
  responsePayload = '{"suggestion": null}';
  assert.deepEqual(
    await predictor.read({threadId: 'antigravity:desktop:c1', sourceTurnId: 'antigravity:desktop:c1:step:20'}),
    {sourceTurnId: 'antigravity:desktop:c1:step:20', text: null},
  );
  assert.equal(calls, 2);
  assert.deepEqual(
    await predictor.read({threadId: 'antigravity:desktop:c1', sourceTurnId: 'antigravity:desktop:c1:step:20'}),
    {sourceTurnId: 'antigravity:desktop:c1:step:20', text: null},
  );
  assert.equal(calls, 2);

  // Invalidation while in flight drops the stale result and never caches it.
  snapshot.turns.push({
    id: 'antigravity:desktop:c1:step:30',
    status: 'completed',
    items: [{type: 'userMessage', content: [{type: 'text', text: '继续'}]}, {type: 'agentMessage', text: '已完成。'}],
  });
  responsePayload = '{"suggestion": "过期的建议"}';
  releaseModel = true;
  const inflight = predictor.read({threadId: 'antigravity:desktop:c1', sourceTurnId: 'antigravity:desktop:c1:step:30'});
  await new Promise(r => setTimeout(r, 10));
  predictor.invalidate('antigravity:desktop:c1', 'antigravity:desktop:c1:step:40');
  releaseModel();
  assert.deepEqual(await inflight, {sourceTurnId: 'antigravity:desktop:c1:step:30', text: null});
  // Next call is not poisoned by the superseded run.
  releaseModel = null;
  responsePayload = '{"suggestion": "新的建议"}';
  assert.deepEqual(
    await predictor.read({threadId: 'antigravity:desktop:c1', sourceTurnId: 'antigravity:desktop:c1:step:30'}),
    {sourceTurnId: 'antigravity:desktop:c1:step:30', text: '新的建议'},
  );
});

test('antigravityRuntime routes composer/prediction/read using session model without blocking serial queue', async t => {
  const stateDir = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-pred-rt-'));
  t.after(() => fs.rmSync(stateDir, {recursive: true, force: true}));
  const steps = [
    {type: 'CORTEX_STEP_TYPE_USER_INPUT', status: 'CORTEX_STEP_STATUS_DONE', userInput: {items: [{text: '检查一下更新'}]}},
    {type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE', status: 'CORTEX_STEP_STATUS_DONE', plannerResponse: {response: '已查完，需要我现在发布吗？'}},
  ];
  let capturedModelReq = null;
  const runtime = createAntigravityRuntime({
    stateDir,
    desktopDataDir: 'antigravity',
    enableCliSource: false,
    pollIntervalMs: 0,
    stepPollIntervalMs: 0,
    lsManager: null,
    readNativeCatalog: async () => ({
      sessions: [{
        sessionId: 'pred-conv',
        cwd: '/workspace/demo',
        title: '预测测试',
        updatedAt: '2026-12-10T09:00:00Z',
        status: 'idle',
        nativeStatus: 'CASCADE_RUN_STATUS_IDLE',
        stepCount: steps.length,
      }],
    }),
    readNativeSteps: async (nativeId, offset) => ({
      steps: steps.slice(offset),
      stepOffset: offset,
      row: {sessionId: nativeId, status: 'idle', stepCount: steps.length},
    }),
    callNativeModelResponse: async req => {
      capturedModelReq = req;
      return {response: '{"suggestion": "现在发布吧"}'};
    },
  });
  t.after(() => runtime.shutdown());

  await runtime.refreshThreadCatalog({force: true});
  const threadId = 'antigravity:desktop:pred-conv';
  const result = await runtime.handleRequest({
    method: 'composer/prediction/read',
    params: {threadId, sourceTurnId: `${threadId}:step:0`, trigger: 'catch_up'},
  });

  assert.deepEqual(result, {sourceTurnId: `${threadId}:step:0`, text: '现在发布吧'});
  assert.ok(capturedModelReq);
  assert.match(capturedModelReq.prompt, /需要我现在发布吗/);
});

test('formatTurnsForPrediction drops earlier interim progress in favor of comprehensive final reply and keeps tail deliverables', () => {
  const turns = [
    {
      id: 't6604',
      status: 'completed',
      items: [
        {type: 'userMessage', content: [{type: 'text', text: '按照这个方案做一次改动'}]},
        {
          type: 'agentMessage',
          text: '全部单元测试和构建已经跑过，目前只差最后一步 lintReportDebug 收尾，完成后立即检验签名并归档交付。',
        },
        {
          type: 'agentMessage',
          text: `${'已完成全部无损音频与双通道改造并跑通全量验证，详细改动脉络说明如下：'.padEnd(260, '说明文字。')}\n\n### 安装包交付\n* carplay-v0.142-lossless-audio.apk（7.1 MB，签名有效，已同步归档）`,
        },
      ],
    },
  ];
  const prompt = formatTurnsForPrediction(turns);
  assert.doesNotMatch(prompt, /只差最后一步 lintReportDebug/);
  assert.match(prompt, /carplay-v0\.142-lossless-audio\.apk/);
  assert.match(prompt, /签名有效/);
});

test('AGY resumed turn under same turnId invalidates prior disk prediction cache and resamples updated final output', async t => {
  const stateDir = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-pred-resumed-'));
  t.after(() => fs.rmSync(stateDir, {recursive: true, force: true}));

  let nativeUpdatedAt = '2026-12-11T03:55:40Z';
  let nativeStatus = 'CASCADE_RUN_STATUS_IDLE';
  let stepStatus = 'idle';
  const steps = [
    {type: 'CORTEX_STEP_TYPE_USER_INPUT', status: 'CORTEX_STEP_STATUS_DONE', userInput: {items: [{text: '打包给我测试'}]}},
    {
      type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE',
      status: 'CORTEX_STEP_STATUS_DONE',
      plannerResponse: {response: '正在跑最后检查，完成后立即交付安装包。'},
    },
  ];
  const sampledPrompts = [];

  const runtime = createAntigravityRuntime({
    stateDir,
    desktopDataDir: 'antigravity',
    enableCliSource: false,
    pollIntervalMs: 0,
    stepPollIntervalMs: 0,
    lsManager: null,
    readNativeCatalog: async () => ({
      sessions: [{
        sessionId: 'carplay-resumed',
        cwd: '/workspace/carplay',
        title: 'CarPlay',
        updatedAt: nativeUpdatedAt,
        status: stepStatus,
        nativeStatus,
        stepCount: steps.length,
        lastUserInputStepIndex: 0,
      }],
    }),
    readNativeSteps: async (nativeId, offset) => ({
      steps: steps.slice(offset),
      stepOffset: offset,
      row: {
        sessionId: nativeId,
        status: stepStatus,
        nativeStatus,
        stepCount: steps.length,
        lastUserInputStepIndex: 0,
      },
    }),
    callNativeModelResponse: async req => {
      sampledPrompts.push(req.prompt);
      if (req.prompt.includes('已交付 carplay.apk')) {
        return {response: '{"suggestion": "我安装实测一下无损音质"}'};
      }
      return {response: '{"suggestion": "打包好了吗？把安装包发出来我测试下"}'};
    },
  });
  t.after(() => runtime.shutdown());

  await runtime.refreshThreadCatalog({force: true});
  const threadId = 'antigravity:desktop:carplay-resumed';
  const sourceTurnId = `${threadId}:step:0`;

  // 1) Initial pause before background build finishes caches interim prediction.
  const first = await runtime.handleRequest({
    method: 'composer/prediction/read',
    params: {threadId, sourceTurnId, trigger: 'live'},
  });
  assert.deepEqual(first, {sourceTurnId, text: '打包好了吗？把安装包发出来我测试下'});
  assert.equal(sampledPrompts.length, 1);

  // 2) Same turnId wakes up, appends final APK delivery reply, and returns to IDLE.
  steps.push({
    type: 'CORTEX_STEP_TYPE_PLANNER_RESPONSE',
    status: 'CORTEX_STEP_STATUS_DONE',
    plannerResponse: {
      response: `${'已完成全部音频改造并校验签名，可直接安装测试。'.repeat(8)}\n\n### 安装包交付\n* 已交付 carplay.apk（7.1 MB）`,
    },
  });
  nativeUpdatedAt = '2026-12-11T03:56:39Z';

  // Client reconnect / reopen triggers prediction read on the exact same sourceTurnId.
  const second = await runtime.handleRequest({
    method: 'composer/prediction/read',
    params: {threadId, sourceTurnId, trigger: 'catch_up'},
  });
  assert.deepEqual(second, {sourceTurnId, text: '我安装实测一下无损音质'});
  assert.equal(sampledPrompts.length, 2);

  // 3) Third read at the same revision hits the updated disk cache without another model call.
  const third = await runtime.handleRequest({
    method: 'composer/prediction/read',
    params: {threadId, sourceTurnId, trigger: 'catch_up'},
  });
  assert.deepEqual(third, second);
  assert.equal(sampledPrompts.length, 2);

  // 4) Summary view exposes updated itemCount & lastItemId for client revision tracking.
  const turnsPage = await runtime.handleRequest({
    method: 'thread/turns/list',
    params: {threadId, sortDirection: 'desc', limit: 1, itemsView: 'summary'},
  });
  assert.equal(turnsPage.data[0].id, sourceTurnId);
  assert.equal(turnsPage.data[0].itemCount, 3);
  assert.equal(turnsPage.data[0].lastItemId, `${sourceTurnId}:step:2:message`);
});
