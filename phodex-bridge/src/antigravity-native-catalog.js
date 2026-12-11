// Local desktop owner discovery, read-only catalog polling, and targeted cascade cancel.
// CSRF credentials never leave loopback or enter catalog rows, logs, diagnostics, or persisted state.
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const http = require('node:http');
const zlib = require('node:zlib');
const {fileURLToPath, pathToFileURL} = require('node:url');
const {acpError} = require('./acp-stdio-client');
const {diagnostic} = require('./ai-session-rpc');
const STAGE = 'antigravity/native-catalog';
const CANCEL_STAGE = 'antigravity/native-cancel';
const STEPS_STAGE = 'antigravity/native-steps';
const INTERACTION_STAGE = 'antigravity/native-interaction';
const SEND_STAGE = 'antigravity/native-send';
const MAX_BYTES = 8 * 1024 * 1024;
const STEPS_MAX_BYTES = 32 * 1024 * 1024;
const GET_ALL_TRAJECTORIES_PATH = '/exa.language_server_pb.LanguageServerService/GetAllCascadeTrajectories';
const LIST_BACKGROUND_TASKS_PATH = '/exa.language_server_pb.LanguageServerService/ListBackgroundTasks';
const GET_TRAJECTORY_STEPS_PATH = '/exa.language_server_pb.LanguageServerService/GetCascadeTrajectorySteps';
const GET_MODEL_CONFIG_DATA_PATH = '/exa.language_server_pb.LanguageServerService/GetCascadeModelConfigData';
const GET_USER_STATUS_PATH = '/exa.language_server_pb.LanguageServerService/GetUserStatus';
const RETRIEVE_QUOTA_SUMMARY_PATH = '/exa.language_server_pb.LanguageServerService/RetrieveUserQuotaSummary';
const LOAD_TRAJECTORY_PATH = '/exa.language_server_pb.LanguageServerService/LoadTrajectory';
const SUBSCRIBE_SUMMARIES_PATH = '/exa.language_server_pb.LanguageServerService/JetboxSubscribeToSummaries';
const START_CASCADE_PATH = '/exa.language_server_pb.LanguageServerService/StartCascade';
const SEND_MESSAGE_PATH = '/exa.language_server_pb.LanguageServerService/SendUserCascadeMessage';
const GET_MODEL_RESPONSE_PATH = '/exa.language_server_pb.LanguageServerService/GetModelResponse';
const CANCEL_INVOCATION_PATH = '/exa.language_server_pb.LanguageServerService/CancelCascadeInvocation';
const HANDLE_INTERACTION_PATH = '/exa.language_server_pb.LanguageServerService/HandleCascadeUserInteraction';

function postOwnerRpc(owner, rpcPath, payload, {timeoutMs = 5000, stage = STAGE, sessionId, authCode, maxBytes = MAX_BYTES} = {}) {
  return new Promise((resolve, reject) => {
    const bodyText = JSON.stringify(payload || {});
    const meta = sessionId ? {sessionId} : {};
    const request = http.request({hostname: '127.0.0.1', port: owner.httpPort, method: 'POST',
      path: rpcPath,
      headers: {'Content-Type': 'application/json', 'Connect-Protocol-Version': '1', 'X-Codeium-Csrf-Token': owner.csrfToken}}, response => {
      const chunks = []; let size = 0;
      response.on('data', chunk => {
        size += chunk.length;
        if (size > maxBytes) request.destroy(acpError('RESPONSE_LIMIT', 'Native AGY response exceeds limit', stage, undefined, {...meta, maxBytes}));
        else chunks.push(chunk);
      });
      response.on('error', cause => reject(acpError('READ_FAILED', 'Cannot read native AGY response', stage, cause, meta)));
      response.on('end', () => {
        const body = Buffer.concat(chunks).toString('utf8');
        if (response.statusCode !== 200) {
          const isAuth = response.statusCode === 401 || response.statusCode === 403;
          const code = isAuth && authCode ? authCode : 'NATIVE_HTTP_ERROR';
          reject(acpError(code, `Native AGY RPC returned HTTP ${response.statusCode}`, stage, undefined,
            {...meta, httpStatus: response.statusCode, ...(isAuth ? {authError: true} : {}), body: body.slice(0, 4096), truncated: body.length > 4096}));
          return;
        }
        try { resolve(JSON.parse(body)); }
        catch (cause) { reject(acpError('PROTOCOL_ERROR', 'Invalid native AGY JSON response', stage, cause, meta)); }
      });
    });
    const timer = setTimeout(() => request.destroy(acpError('RPC_TIMEOUT', 'Native AGY RPC timed out', stage, undefined,
      {...meta, timeoutMs, ...(sessionId ? {outcomeUnknown: true} : {})})), timeoutMs);
    request.on('close', () => clearTimeout(timer));
    request.on('error', cause => reject(acpError(cause.code || 'NATIVE_REQUEST_FAILED', cause.message, stage, cause, meta)));
    request.end(bodyText);
  });
}

function readOwner(owner, {timeoutMs = 5000} = {}) {
  return postOwnerRpc(owner, GET_ALL_TRAJECTORIES_PATH, {}, {timeoutMs, stage: STAGE});
}

function readOwnerBackgroundTasks(owner, {timeoutMs = 5000} = {}) {
  return postOwnerRpc(owner, LIST_BACKGROUND_TASKS_PATH, {}, {
    timeoutMs, stage: `${STAGE}/bg-tasks`, authCode: 'NATIVE_AUTH_FAILED',
  });
}

const TERMINAL_BG_TASK_STATUS_RE = /(DONE|COMPLETED|FAILED|ERROR|CANCELED|CANCELLED|STOPPED|KILLED|EXITED|TERMINATED)$/i;

/**
 * Extract active non-daemon background tasks grouped by conversationId.
 * Standing daemon servers (`isDaemon === true`) must be ignored so idle chats stay idle.
 */
function extractActiveBackgroundTasksByConversation(payload) {
  const byConversation = new Map();
  const tasks = Array.isArray(payload?.tasks) ? payload.tasks : [];
  for (const entry of tasks) {
    if (!entry || typeof entry !== 'object') continue;
    const cid = typeof entry.conversationId === 'string' ? entry.conversationId.trim() : '';
    if (!cid) continue;
    if (entry.isDaemon === true || entry.task?.isDaemon === true) continue;
    const status = typeof entry.status === 'string' ? entry.status.trim()
      : (typeof entry.task?.status === 'string' ? entry.task.status.trim() : '');
    if (status && TERMINAL_BG_TASK_STATUS_RE.test(status)) continue;
    const rawStepIdx = entry.task?.stepIndex ?? entry.stepIndex;
    const info = {
      taskId: typeof (entry.task?.taskId || entry.taskId) === 'string' ? (entry.task?.taskId || entry.taskId) : null,
      stepIndex: Number.isInteger(rawStepIdx) ? rawStepIdx : null,
      startTime: typeof (entry.task?.startTime || entry.startTime) === 'string' ? (entry.task?.startTime || entry.startTime) : null,
    };
    let list = byConversation.get(cid);
    if (!list) {
      list = [];
      byConversation.set(cid, list);
    }
    list.push(info);
  }
  return byConversation;
}

/**
 * Filter background tasks so orphaned commands long bypassed by newer trajectory steps
 * (e.g. a background grep left behind before 50+ subsequent completion steps) do not
 * falsely pin an IDLE conversation as active.
 */
function filterAwaitedBackgroundTasksForRow(row, tasks, {maxTrailingStepsAfterTask = 15} = {}) {
  if (!Array.isArray(tasks) || !tasks.length) return [];
  const lastUserInput = Number.isInteger(row?.lastUserInputStepIndex) ? row.lastUserInputStepIndex : null;
  const stepCount = Number.isInteger(row?.stepCount) ? row.stepCount : null;
  return tasks.filter(task => {
    if (!Number.isInteger(task?.stepIndex)) return true;
    if (lastUserInput != null && task.stepIndex < lastUserInput) return false;
    if (stepCount != null && (stepCount - 1 - task.stepIndex) > maxTrailingStepsAfterTask) return false;
    return true;
  });
}

function extractActiveBackgroundConversationIds(payload) {
  return new Set(extractActiveBackgroundTasksByConversation(payload).keys());
}

async function safeReadActiveBackgroundTasks(owner, readBackgroundTasks, {timeoutMs = 5000} = {}) {
  if (typeof readBackgroundTasks !== 'function') return new Map();
  try {
    return extractActiveBackgroundTasksByConversation(await readBackgroundTasks(owner, {timeoutMs}));
  } catch {
    return new Map();
  }
}

function resolveRowBackgroundTaskState(sessionId, row, {activeBackgroundIds = null, activeBackgroundTasks = null} = {}) {
  if (activeBackgroundTasks instanceof Map) {
    const awaited = filterAwaitedBackgroundTasksForRow(row, activeBackgroundTasks.get(sessionId));
    return {
      hasBackgroundTask: awaited.length > 0,
      backgroundTaskStepIndices: awaited.map(t => t.stepIndex).filter(Number.isInteger),
    };
  }
  return {
    hasBackgroundTask: Boolean(activeBackgroundIds && activeBackgroundIds.has(sessionId)),
    backgroundTaskStepIndices: [],
  };
}

function defaultBgTaskReader(read, readBackgroundTasks) {
  if (readBackgroundTasks !== undefined) return readBackgroundTasks;
  return read === readOwner ? readOwnerBackgroundTasks : null;
}

async function readOwnerWithBackground(owner, read, bgReader, {readOpts, bgTimeoutMs = 5000} = {}) {
  const readPromise = readOpts ? read(owner, readOpts) : read(owner);
  if (!bgReader) {
    return {data: await readPromise, activeBackgroundTasks: new Map()};
  }
  const [data, activeBackgroundTasks] = await Promise.all([
    readPromise,
    safeReadActiveBackgroundTasks(owner, bgReader, {timeoutMs: bgTimeoutMs}),
  ]);
  return {data, activeBackgroundTasks};
}

function cancelOwnerCascade(owner, cascadeId, {timeoutMs = 5000} = {}) {
  if (typeof cascadeId !== 'string' || !cascadeId.trim()) {
    return Promise.reject(acpError('INVALID_INPUT', 'Missing native Antigravity cascadeId', CANCEL_STAGE, undefined, {notSubmitted: true}));
  }
  return postOwnerRpc(owner, CANCEL_INVOCATION_PATH, {cascadeId}, {
    timeoutMs, stage: `${CANCEL_STAGE}/submit`, sessionId: cascadeId, authCode: 'NATIVE_AUTH_FAILED',
  });
}

function readOwnerSteps(owner, cascadeId, stepOffset = 0, {timeoutMs = 15000, maxBytes = STEPS_MAX_BYTES} = {}) {
  if (typeof cascadeId !== 'string' || !cascadeId.trim()) {
    return Promise.reject(acpError('INVALID_INPUT', 'Missing native Antigravity cascadeId', STEPS_STAGE, undefined, {notSubmitted: true}));
  }
  const offset = Number.isInteger(stepOffset) && stepOffset >= 0 ? stepOffset : 0;
  return postOwnerRpc(owner, GET_TRAJECTORY_STEPS_PATH, {
    cascadeId,
    stepOffset: offset,
    trajectoryVerbosity: 'CLIENT_TRAJECTORY_VERBOSITY_PROD_UI',
  }, {
    timeoutMs, stage: STEPS_STAGE, sessionId: cascadeId, authCode: 'NATIVE_AUTH_FAILED', maxBytes,
  });
}

function respondOwnerInteraction(owner, cascadeId, interaction, {timeoutMs = 5000} = {}) {
  if (typeof cascadeId !== 'string' || !cascadeId.trim() || !interaction || typeof interaction !== 'object') {
    return Promise.reject(acpError('INVALID_INPUT', 'Missing native Antigravity interaction payload', INTERACTION_STAGE, undefined, {notSubmitted: true}));
  }
  return postOwnerRpc(owner, HANDLE_INTERACTION_PATH, {cascadeId, interaction}, {
    timeoutMs, stage: `${INTERACTION_STAGE}/submit`, sessionId: cascadeId, authCode: 'NATIVE_AUTH_FAILED',
  });
}

function readOwnerModelConfigs(owner, {timeoutMs = 5000} = {}) {
  return postOwnerRpc(owner, GET_MODEL_CONFIG_DATA_PATH, {}, {timeoutMs, stage: `${SEND_STAGE}/models`, authCode: 'NATIVE_AUTH_FAILED'});
}

function readOwnerUserStatus(owner, {timeoutMs = 5000} = {}) {
  return postOwnerRpc(owner, GET_USER_STATUS_PATH, {}, {timeoutMs, stage: 'antigravity/native-account', authCode: 'NATIVE_AUTH_FAILED'});
}

function readOwnerQuotaSummary(owner, {timeoutMs = 5000} = {}) {
  return postOwnerRpc(owner, RETRIEVE_QUOTA_SUMMARY_PATH, {}, {timeoutMs, stage: 'antigravity/native-quota', authCode: 'NATIVE_AUTH_FAILED'});
}

function normalizeNativeQuotaSummary(payload) {
  const groups = payload?.response?.groups ?? payload?.groups;
  if (!Array.isArray(groups)) {
    throw acpError('PROTOCOL_ERROR', 'Native Antigravity quota summary omitted groups', 'antigravity/native-quota');
  }
  return groups.map(group => {
    const name = typeof group?.displayName === 'string' && group.displayName.trim()
      ? group.displayName.trim()
      : typeof group?.name === 'string' && group.name.trim() ? group.name.trim() : null;
    if (!name || !Array.isArray(group.buckets)) {
      throw acpError('PROTOCOL_ERROR', 'Invalid native Antigravity quota group', 'antigravity/native-quota');
    }
    return {
      name,
      description: typeof group.description === 'string' ? group.description : '',
      buckets: group.buckets.map(bucket => {
        const remaining = bucket?.remainingFraction ?? bucket?.remaining_fraction;
        if (typeof remaining !== 'number' || !Number.isFinite(remaining) || remaining < 0 || remaining > 1) {
          throw acpError('PROTOCOL_ERROR', 'Invalid native Antigravity remainingFraction', 'antigravity/native-quota', undefined, {bucketId: bucket?.bucketId || bucket?.id});
        }
        const rawReset = bucket?.resetTime ?? bucket?.reset_time;
        let resetAt = null;
        if (typeof rawReset === 'string' && rawReset.trim()) {
          const parsed = Date.parse(rawReset);
          if (!Number.isFinite(parsed)) {
            throw acpError('PROTOCOL_ERROR', 'Invalid native Antigravity resetTime', 'antigravity/native-quota', undefined, {bucketId: bucket?.bucketId || bucket?.id});
          }
          resetAt = parsed > 0 ? new Date(parsed).toISOString() : null;
        }
        const id = bucket?.bucketId || bucket?.id || null;
        const bucketName = (typeof bucket?.displayName === 'string' && bucket.displayName.trim())
          || (typeof bucket?.name === 'string' && bucket.name.trim())
          || id || 'Quota';
        return {
          id,
          name: bucketName,
          window: typeof bucket?.window === 'string' && bucket.window.trim() ? bucket.window.trim() : null,
          remainingFraction: remaining,
          resetAt,
        };
      }),
    };
  });
}

function resolveNativeModelIdFromEnum(modelConfigs, modelEnum) {
  if (typeof modelEnum !== 'string' || !modelEnum.trim()) return null;
  const raw = modelEnum.trim();
  const configs = Array.isArray(modelConfigs?.clientModelConfigs) ? modelConfigs.clientModelConfigs : [];
  const matched = configs.find(m => m?.modelOrAlias?.model === raw || m?.modelOrAlias?.alias === raw || m?.modelId === raw);
  if (!matched) return null;
  const slug = (typeof matched.modelId === 'string' && matched.modelId.trim())
    || slugifyModelLabel(matched.label)
    || matched.modelOrAlias?.model;
  return slug ? `antigravity/${slug}` : null;
}

function normalizeNativeModels(modelConfigs) {
  const configs = Array.isArray(modelConfigs?.clientModelConfigs) ? modelConfigs.clientModelConfigs : null;
  if (!configs) {
    throw acpError('PROTOCOL_ERROR', 'Native Antigravity model configs omitted clientModelConfigs', 'antigravity/native-models');
  }
  const defaultModelEnum = modelConfigs?.defaultOverrideModelConfig?.modelOrAlias?.model || null;
  const sortOrder = new Map();
  const recommendedGroups = Array.isArray(modelConfigs?.clientModelSorts) ? modelConfigs.clientModelSorts : [];
  let orderIdx = 0;
  for (const sort of recommendedGroups) {
    for (const grp of (Array.isArray(sort?.groups) ? sort.groups : [])) {
      for (const label of (Array.isArray(grp?.modelLabels) ? grp.modelLabels : [])) {
        if (typeof label === 'string' && !sortOrder.has(label)) sortOrder.set(label, orderIdx++);
      }
    }
  }
  const ordered = configs
    .filter(m => typeof m?.label === 'string' && m.label.trim() && (m?.modelId || m?.modelOrAlias?.model || m?.modelOrAlias?.alias))
    .slice()
    .sort((a, b) => {
      const ia = sortOrder.has(a.label) ? sortOrder.get(a.label) : Number.MAX_SAFE_INTEGER;
      const ib = sortOrder.has(b.label) ? sortOrder.get(b.label) : Number.MAX_SAFE_INTEGER;
      return ia - ib;
    });
  return {
    enabled: true,
    data: ordered.map(m => {
      const slug = (typeof m.modelId === 'string' && m.modelId.trim())
        || slugifyModelLabel(m.label)
        || m.modelOrAlias?.model
        || m.modelOrAlias?.alias;
      const fullId = `antigravity/${slug}`;
      return {
        id: fullId,
        model: fullId,
        displayName: m.label.trim(),
        runtimeProvider: 'antigravity',
        description: typeof m.tagDescription === 'string' ? m.tagDescription : '',
        isDefault: Boolean(defaultModelEnum && m.modelOrAlias?.model === defaultModelEnum),
        supportedReasoningEfforts: [],
        defaultReasoningEffort: null,
      };
    }),
  };
}

function loadOwnerTrajectory(owner, cascadeId, {timeoutMs = 5000} = {}) {
  if (typeof cascadeId !== 'string' || !cascadeId.trim()) {
    return Promise.reject(acpError('INVALID_INPUT', 'Missing native Antigravity cascadeId', STAGE, undefined, {notSubmitted: true}));
  }
  return postOwnerRpc(owner, LOAD_TRAJECTORY_PATH, {cascadeId}, {timeoutMs, stage: 'antigravity/native-rehydrate', sessionId: cascadeId, authCode: 'NATIVE_AUTH_FAILED'});
}

function openConnectStream(owner, rpcPath, payload, {onMessage, onClose = () => {}, onError = () => {}, maxFrameBytes = 16 * 1024 * 1024} = {}) {
  const jsonBuf = Buffer.from(JSON.stringify(payload || {}), 'utf8');
  const frame = Buffer.alloc(5 + jsonBuf.length);
  frame[0] = 0;
  frame.writeUInt32BE(jsonBuf.length, 1);
  jsonBuf.copy(frame, 5);
  let closed = false;
  const request = http.request({
    hostname: '127.0.0.1',
    port: owner.httpPort,
    method: 'POST',
    path: rpcPath,
    headers: {
      'Content-Type': 'application/connect+json',
      'Connect-Protocol-Version': '1',
      'X-Codeium-Csrf-Token': owner.csrfToken,
    },
  }, response => {
    if (response.statusCode !== 200) {
      let errBody = '';
      response.on('data', c => { errBody += c.toString('utf8').slice(0, 1024); });
      response.on('end', () => {
        if (closed) return;
        closed = true;
        onError(acpError('NATIVE_HTTP_ERROR', `Native AGY stream returned HTTP ${response.statusCode}`, STAGE, undefined, {httpStatus: response.statusCode, body: errBody}));
        onClose();
      });
      return;
    }
    let buf = Buffer.alloc(0);
    response.on('data', chunk => {
      if (closed) return;
      buf = Buffer.concat([buf, chunk]);
      while (buf.length >= 5) {
        const flags = buf[0];
        const len = buf.readUInt32BE(1);
        if (len > maxFrameBytes) {
          closed = true;
          request.destroy();
          onError(acpError('RESPONSE_LIMIT', 'Native AGY stream frame exceeds limit', STAGE, undefined, {maxFrameBytes}));
          onClose();
          return;
        }
        if (buf.length < 5 + len) break;
        const body = buf.subarray(5, 5 + len);
        buf = buf.subarray(5 + len);
        try {
          const decoded = (flags & 1) ? zlib.gunzipSync(body) : body;
          const msg = JSON.parse(decoded.toString('utf8'));
          if (flags & 2) {
            if (msg?.error) onError(acpError('NATIVE_STREAM_ERROR', msg.error.message || 'Native AGY stream error', STAGE, undefined, {code: msg.error.code}));
            continue;
          }
          onMessage(msg);
        } catch (cause) {
          closed = true;
          request.destroy();
          onError(acpError('PROTOCOL_ERROR', 'Invalid native AGY stream frame', STAGE, cause));
          onClose();
          return;
        }
      }
    });
    response.on('end', () => { if (!closed) { closed = true; onClose(); } });
    response.on('error', cause => { if (!closed) { closed = true; onError(acpError('READ_FAILED', cause.message, STAGE, cause)); onClose(); } });
  });
  request.on('error', cause => { if (!closed) { closed = true; onError(acpError(cause.code || 'NATIVE_REQUEST_FAILED', cause.message, STAGE, cause)); onClose(); } });
  request.end(frame);
  return {
    close() {
      if (closed) return;
      closed = true;
      try { request.destroy(); } catch {}
    },
  };
}

function subscribeOwnerSummaries(owner, callbacks) {
  return openConnectStream(owner, SUBSCRIBE_SUMMARIES_PATH, {}, callbacks);
}

function slugifyModelLabel(label) {
  return String(label || '').toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, '');
}

function resolveDesktopPlanModel(modelConfigs, requestedModelId) {
  const configs = Array.isArray(modelConfigs?.clientModelConfigs) ? modelConfigs.clientModelConfigs : [];
  const raw = typeof requestedModelId === 'string' ? requestedModelId.replace(/^antigravity\//, '').trim() : '';
  if (raw) {
    const exact = configs.find(m => m?.modelOrAlias?.model === raw || m?.modelId === raw);
    if (exact?.modelOrAlias?.model) return exact.modelOrAlias.model;
    const slug = slugifyModelLabel(raw);
    const byLabel = configs.find(m => slugifyModelLabel(m?.label) === slug);
    if (byLabel?.modelOrAlias?.model) return byLabel.modelOrAlias.model;
  }
  return modelConfigs?.defaultOverrideModelConfig?.modelOrAlias?.model
    || configs.find(m => m?.modelOrAlias?.model)?.modelOrAlias?.model
    || null;
}

/**
 * Follow the current session's base model family while stepping down to its lowest thinking tier
 * (mirroring Codex's same-model + low-effort composer prediction strategy).
 */
function resolveLowEffortPredictionModel(modelConfigs, sessionModelId) {
  const configs = Array.isArray(modelConfigs?.clientModelConfigs) ? modelConfigs.clientModelConfigs : [];
  const raw = typeof sessionModelId === 'string' ? sessionModelId.replace(/^antigravity\//, '').trim() : '';
  const findLowByBaseLabel = baseLabel => {
    const baseSlug = slugifyModelLabel(baseLabel);
    if (!baseSlug) return null;
    const targetSlug = `${baseSlug}-low`;
    const match = configs.find(m => {
      const label = String(m?.label || '');
      return slugifyModelLabel(label) === targetSlug ||
        (slugifyModelLabel(label.replace(/\s*\([^)]*\)\s*$/, '')) === baseSlug && /\(low\)\s*$/i.test(label));
    });
    return match?.modelOrAlias?.model || null;
  };
  if (raw) {
    const rawSlug = slugifyModelLabel(raw);
    const matched = configs.find(m => m?.modelOrAlias?.model === raw || m?.modelId === raw || slugifyModelLabel(m?.label) === rawSlug);
    const lowSlug = rawSlug.replace(/-(low|medium|high|xhigh|extra)$/, '-low');
    if (lowSlug !== rawSlug) {
      const byLowId = configs.find(m => slugifyModelLabel(m?.modelId || m?.label) === lowSlug);
      if (byLowId?.modelOrAlias?.model) return byLowId.modelOrAlias.model;
    }
    if (matched?.label) {
      const orch = /^orchestrator\s*\(([^)]+)\)\s*$/i.exec(String(matched.label).trim());
      if (orch) {
        const family = orch[1].trim().toLowerCase();
        const familyLow = configs.find(m => {
          const l = String(m?.label || '').toLowerCase();
          return l.includes(family) && /\(low\)\s*$/i.test(l);
        });
        if (familyLow?.modelOrAlias?.model) return familyLow.modelOrAlias.model;
      }
      const baseLabel = String(matched.label).replace(/\s*\([^)]*\)\s*$/, '').trim();
      const baseLow = findLowByBaseLabel(baseLabel);
      if (baseLow) return baseLow;
      if (matched.modelOrAlias?.model) return matched.modelOrAlias.model;
    }
  }
  const fallbackLow =
    findLowByBaseLabel('Gemini 4 Hydrogen')
    || findLowByBaseLabel('Gemini 4 Neon')
    || configs.find(m => /\(low\)\s*$/i.test(String(m?.label || '')))?.modelOrAlias?.model
    || null;
  return fallbackLow || resolveDesktopPlanModel(modelConfigs, null);
}

function callOwnerModelResponse(owner, {model, systemPrompt, prompt, timeoutMs = 20000} = {}) {
  if (typeof model !== 'string' || !model.trim()) {
    return Promise.reject(acpError('INVALID_INPUT', 'Missing native Antigravity model for GetModelResponse', 'composer/prediction/model'));
  }
  return postOwnerRpc(owner, GET_MODEL_RESPONSE_PATH, {
    model: model.trim(),
    ...(typeof systemPrompt === 'string' && systemPrompt ? {systemPrompt} : {}),
    prompt: String(prompt || ''),
  }, {timeoutMs, stage: 'composer/prediction/model', authCode: 'NATIVE_AUTH_FAILED'});
}

function startOwnerCascade(owner, cwd, {timeoutMs = 5000} = {}) {
  if (typeof cwd !== 'string' || !path.isAbsolute(cwd)) {
    return Promise.reject(acpError('INVALID_CWD', 'Antigravity requires an absolute cwd', `${SEND_STAGE}/start`, undefined, {notSubmitted: true}));
  }
  return postOwnerRpc(owner, START_CASCADE_PATH, {
    source: 'CORTEX_TRAJECTORY_SOURCE_INTERACTIVE_CASCADE',
    workspaceUris: [pathToFileURL(cwd).href],
  }, {timeoutMs, stage: `${SEND_STAGE}/start`, authCode: 'NATIVE_AUTH_FAILED'});
}

function sendOwnerMessage(owner, cascadeId, blocks, {planModel = null, fullAccess = false, responseLanguage = null, timeoutMs = 10000} = {}) {
  if (typeof cascadeId !== 'string' || !cascadeId.trim()) {
    return Promise.reject(acpError('INVALID_INPUT', 'Missing native Antigravity cascadeId', `${SEND_STAGE}/submit`, undefined, {notSubmitted: true}));
  }
  const items = (blocks || []).filter(b => b.type === 'text' && typeof b.text === 'string').map(b => ({text: b.text}));
  const media = (blocks || []).filter(b => b.type === 'image' && b.data && b.mimeType).map((b, idx) => {
    const ext = String(b.mimeType || 'image/png').split('/')[1]?.replace(/[^a-z0-9]/gi, '') || 'png';
    return {
      mimeType: b.mimeType,
      inlineData: b.data,
      description: (typeof b.description === 'string' && b.description.trim()) ? b.description.trim() : `image_${idx + 1}.${ext}`,
    };
  });
  if (!items.length && !media.length) {
    return Promise.reject(acpError('INVALID_INPUT', 'Prompt input is empty', `${SEND_STAGE}/submit`, undefined, {notSubmitted: true}));
  }
  const lang = typeof responseLanguage === 'string' && responseLanguage.trim() && responseLanguage.trim().toLowerCase() !== 'off'
    ? responseLanguage.trim()
    : null;
  const plannerConfig = {
    conversational: {},
    ...(planModel ? {planModel} : {}),
    ...(lang ? {responseLanguage: lang} : {}),
    ...(fullAccess ? {toolConfig: {runCommand: {autoCommandConfig: {autoExecutionPolicy: 'CASCADE_COMMANDS_AUTO_EXECUTION_EAGER'}}}} : {}),
  };
  return postOwnerRpc(owner, SEND_MESSAGE_PATH, {
    cascadeId,
    items,
    ...(media.length ? {media} : {}),
    cascadeConfig: {plannerConfig},
  }, {timeoutMs, stage: `${SEND_STAGE}/submit`, sessionId: cascadeId, authCode: 'NATIVE_AUTH_FAILED'});
}

const SUPPORTED_INTERACTION_KEYS = [
  'runCommand', 'filePermission', 'permission', 'mcp', 'approvalInteraction',
  'sendCommandInput', 'readUrlContent', 'openBrowserUrl', 'browserAction', 'askQuestion',
];

function normalizeAskQuestions(rawQuestions) {
  if (!Array.isArray(rawQuestions)) return [];
  const out = [];
  for (const q of rawQuestions) {
    if (!q || typeof q !== 'object') continue;
    const question = typeof q.question === 'string' ? q.question.trim() : '';
    if (!question) continue;
    const options = Array.isArray(q.options)
      ? q.options
        .filter(o => o && typeof o === 'object' && typeof o.text === 'string' && o.text.trim())
        .map((o, idx) => ({
          id: typeof o.id === 'string' && o.id.trim() ? o.id.trim() : String(idx + 1),
          text: o.text.trim(),
        }))
      : [];
    out.push({question, isMultiSelect: q.isMultiSelect === true, options});
  }
  return out;
}

function normalizeWaitingSteps(rawSteps) {
  if (!Array.isArray(rawSteps)) return [];
  const out = [];
  for (const entry of rawSteps) {
    if (!entry || typeof entry !== 'object') continue;
    const stepIndex = Number.isInteger(entry.stepIndex) ? entry.stepIndex : null;
    const step = entry.step && typeof entry.step === 'object' ? entry.step : null;
    if (stepIndex == null || !step) continue;
    // Strictly require active WAITING status so completed or auto-approved transient steps never emit prompts.
    if (step.status !== 'CORTEX_STEP_STATUS_WAITING') continue;
    const req = step.requestedInteraction && typeof step.requestedInteraction === 'object' ? step.requestedInteraction : {};
    const interactionKind = SUPPORTED_INTERACTION_KEYS.find(k => req[k] != null) || null;
    if (!interactionKind) continue;
    const runCmd = step.runCommand && typeof step.runCommand === 'object' ? step.runCommand : null;
    const command = runCmd?.proposedCommandLine || runCmd?.commandLine || req.runCommand?.proposedCommandLine || null;
    const fileUri = req.filePermission?.absolutePathUri || null;
    let filePath = null;
    if (typeof fileUri === 'string' && fileUri.startsWith('file://')) {
      try { filePath = fileURLToPath(fileUri); } catch {}
    } else if (typeof fileUri === 'string' && fileUri) {
      filePath = fileUri;
    }
    const questions = interactionKind === 'askQuestion'
      ? normalizeAskQuestions(req.askQuestion?.questions || step.askQuestion?.questions)
      : null;
    if (interactionKind === 'askQuestion' && (!questions || !questions.length)) continue;
    const reason = command
      ? `Run command: ${command}`
      : filePath
        ? `File permission: ${filePath}`
        : interactionKind === 'askQuestion'
          ? questions[0].question
          : `Antigravity Desktop requests approval (${interactionKind || step.type || 'step'})`;
    out.push({
      stepIndex,
      stepType: typeof step.type === 'string' ? step.type : null,
      interactionKind,
      command,
      filePath,
      fileUri,
      reason,
      proposedCommandLine: runCmd?.proposedCommandLine || runCmd?.commandLine || null,
      ...(questions ? {questions} : {}),
    });
  }
  return out;
}

const SKIPPED_QUESTION_ANSWER = '用户选择跳过此问题。';

function buildAskQuestionInteraction(waitingStep, {answers = null, cancelled = false, responses = null} = {}) {
  if (cancelled) return {cancelled: true};
  if (Array.isArray(responses)) return {responses};
  const questions = Array.isArray(waitingStep?.questions) ? waitingStep.questions : [];
  if (!answers || typeof answers !== 'object' || !Object.keys(answers).length) {
    return {cancelled: true};
  }
  const built = questions.map((q, idx) => {
    const rawEntry = answers[`q${idx}`];
    const list = Array.isArray(rawEntry?.answers)
      ? rawEntry.answers.map(v => String(v ?? '').trim()).filter(Boolean)
      : Array.isArray(rawEntry)
        ? rawEntry.map(v => String(v ?? '').trim()).filter(Boolean)
        : [];
    if (!list.length || list.every(v => v === SKIPPED_QUESTION_ANSWER)) {
      return {question: q.question, options: q.options, skipped: true};
    }
    const selectedOptionIds = [];
    const writeInParts = [];
    for (const ans of list) {
      const matched = q.options.find(opt => opt.text === ans || opt.id === ans);
      if (matched) selectedOptionIds.push(matched.id);
      else writeInParts.push(ans);
    }
    return {
      question: q.question,
      options: q.options,
      ...(selectedOptionIds.length ? {selectedOptionIds} : {}),
      ...(writeInParts.length ? {writeInResponse: writeInParts.join('\n')} : {}),
    };
  });
  return {responses: built};
}

function buildCascadeUserInteraction({trajectoryId, stepIndex, allow, forSession = false, waitingStep, askQuestion = null}) {
  const kind = waitingStep?.interactionKind;
  if (!kind || !SUPPORTED_INTERACTION_KEYS.includes(kind)) {
    throw acpError('UNSUPPORTED_INTERACTION', `Unsupported Antigravity desktop interaction: ${kind || 'unknown'}`, INTERACTION_STAGE, undefined, {stepIndex, notSubmitted: true});
  }
  const base = {trajectoryId: trajectoryId || '', stepIndex};
  if (kind === 'askQuestion') {
    return {...base, askQuestion: buildAskQuestionInteraction(waitingStep, askQuestion || {})};
  }
  const confirmed = allow === true;
  const scope = confirmed && forSession ? 'PERMISSION_SCOPE_CONVERSATION' : 'PERMISSION_SCOPE_ONCE';
  if (kind === 'runCommand') {
    const cmd = waitingStep.proposedCommandLine || waitingStep.command || '';
    return {...base, runCommand: {confirm: confirmed, proposedCommandLine: cmd, submittedCommandLine: cmd}};
  }
  if (kind === 'filePermission') {
    return {...base, filePermission: {allow: confirmed, scope, ...(waitingStep.fileUri ? {absolutePathUri: waitingStep.fileUri} : {})}};
  }
  if (kind === 'permission') {
    return {...base, permission: {allow: confirmed, scope}};
  }
  return {...base, [kind]: {confirm: confirmed}};
}

function nativeStatus(status) {
  if (status === 'CASCADE_RUN_STATUS_RUNNING' || status === 'CASCADE_RUN_STATUS_CANCELING' || status === 'CASCADE_RUN_STATUS_BUSY') return 'active';
  if (status === 'CASCADE_RUN_STATUS_IDLE') return 'idle';
  return 'notLoaded'; // Unrecognized/missing states are not evidence of completion.
}

function normalizeNativeCatalog(data, {activeBackgroundIds = null, activeBackgroundTasks = null} = {}) {
  const summaries = data?.trajectorySummaries;
  if (!summaries || typeof summaries !== 'object' || Array.isArray(summaries)) throw acpError('PROTOCOL_ERROR', 'Missing native AGY trajectory summaries', STAGE);
  const sessions = [];
  for (const [sessionId, row] of Object.entries(summaries)) {
    if (!row || typeof row !== 'object' || Array.isArray(row)) throw acpError('PROTOCOL_ERROR', 'Invalid native AGY summary row', STAGE, undefined, {sessionId});
    if (!row.summary) continue; // Internal child trajectories have no user-facing title.
    try {
      const uri = row.workspaces?.[0]?.workspaceFolderAbsoluteUri || row.trajectoryMetadata?.workspaceUris?.[0];
      const cwd = fileURLToPath(uri);
      if (!path.isAbsolute(cwd) || !Number.isFinite(Date.parse(row.lastModifiedTime))) throw new Error('Invalid workspace or modification time');
      const times = [row.lastUserInputTime, row.annotations?.lastUserViewTime].map(Date.parse).filter(Number.isFinite);
      const {hasBackgroundTask, backgroundTaskStepIndices} = resolveRowBackgroundTaskState(
        sessionId, row, {activeBackgroundIds, activeBackgroundTasks},
      );
      const rawStatus = nativeStatus(row.status);
      const status = rawStatus === 'idle' && hasBackgroundTask ? 'active' : rawStatus;
      sessions.push({sessionId, cwd, title: row.summary, updatedAt: row.lastModifiedTime,
        createdAt: row.createdTime, recencyAt: times.length ? Math.max(...times) : null,
        nativeStatus: row.status || null, status, hasBackgroundTask, backgroundTaskStepIndices,
        lastUserInputTime: typeof row.lastUserInputTime === 'string' ? row.lastUserInputTime : null,
        lastUserInputStepIndex: Number.isInteger(row.lastUserInputStepIndex) ? row.lastUserInputStepIndex : null,
        stepCount: Number.isInteger(row.stepCount) ? row.stepCount : null,
        trajectoryId: typeof row.trajectoryId === 'string' ? row.trajectoryId : null,
        waitingStepCount: Array.isArray(row.waitingSteps) ? row.waitingSteps.length : 0,
        waitingSteps: normalizeWaitingSteps(row.waitingSteps),
        interrupted: row.interrupted === true,
        latestTerminationReason: typeof row.latestExecutorTerminationReason === 'string' ? row.latestExecutorTerminationReason : null});
    } catch (cause) { throw acpError('PROTOCOL_ERROR', 'Invalid native AGY conversation metadata', STAGE, cause, {sessionId}); }
  }
  return {sessions};
}

function discoverAliveOwners({daemonDir, isAlive = pid => process.kill(pid, 0), stage = STAGE} = {}) {
  let files;
  try { files = fs.readdirSync(daemonDir).filter(f => /^ls_[\w-]+\.json$/.test(f)); }
  catch (cause) { if (cause.code === 'ENOENT') return null; throw acpError('NATIVE_DISCOVERY_FAILED', 'Cannot inspect AGY owner directory', stage, cause); }
  const owners = [];
  for (const name of files) {
    let owner;
    try {
      const file = path.join(daemonDir, name);
      if (fs.statSync(file).size > 16384) throw new Error('Owner metadata exceeds 16 KiB');
      try { owner = JSON.parse(fs.readFileSync(file, 'utf8')); }
      catch (cause) {
        // JSON.parse can quote credential-bearing source text. Keep the type,
        // location and stack frames, but never retain that source excerpt.
        if (cause instanceof SyntaxError) {
          const location = cause.message.match(/at position \d+(?: \(line \d+ column \d+\))?/);
          cause.message = `Invalid owner JSON${location ? ' ' + location[0] : ''} (source excerpt redacted)`;
          cause.stack = `${cause.name}: ${cause.message}\n${(cause.stack || '').split('\n').slice(1).join('\n')}`;
        }
        throw cause;
      }
      if (!Number.isSafeInteger(owner.pid) || owner.pid <= 0 || !Number.isSafeInteger(owner.httpPort) || owner.httpPort < 1 || owner.httpPort > 65535 ||
          typeof owner.csrfToken !== 'string' || !owner.csrfToken || /[\r\n]/.test(owner.csrfToken)) throw new Error('Invalid owner metadata');
      try { isAlive(owner.pid); } catch (cause) { if (cause.code === 'ESRCH') continue; throw cause; }
    } catch (cause) { throw acpError('NATIVE_DISCOVERY_FAILED', 'Cannot load AGY owner metadata', stage, cause); }
    owners.push({
      pid: owner.pid,
      httpPort: owner.httpPort,
      csrfToken: owner.csrfToken,
      lsVersion: typeof owner.lsVersion === 'string' && owner.lsVersion ? owner.lsVersion : null,
    });
  }
  return owners;
}

function createNativeCatalogReader({appDataDir = 'antigravity-cli', home = os.homedir(), read = readOwner,
  readBackgroundTasks,
  daemonDir = path.join(home, '.gemini', appDataDir, 'daemon'), isAlive = pid => process.kill(pid, 0),
  getOwners} = {}) {
  const bgReader = defaultBgTaskReader(read, readBackgroundTasks);
  return async () => {
    const owners = getOwners ? await getOwners({allowStartPrivate: true, forCatalog: true}) : discoverAliveOwners({daemonDir, isAlive, stage: STAGE});
    if (!owners || !owners.length) return null;
    const catalogs = [];
    const hasOfficial = owners.some(o => !o.managed);
    for (const owner of owners) {
      try {
        const {data, activeBackgroundTasks} = await readOwnerWithBackground(owner, read, bgReader);
        catalogs.push(normalizeNativeCatalog(data, {activeBackgroundTasks}));
      } catch (error) {
        const isManagedTeardown = owner.managed === true && hasOfficial &&
          ['ECONNREFUSED', 'ECONNRESET', 'EPIPE', 'READ_FAILED', 'NATIVE_REQUEST_FAILED'].includes(error?.code);
        if (!isManagedTeardown) throw error;
      }
    }
    if (!catalogs.length) return null;
    const sessions = new Map();
    for (const catalog of catalogs) for (const row of catalog.sessions) {
      const old = sessions.get(row.sessionId);
      if (old && old.cwd !== row.cwd) throw acpError('CWD_MISMATCH', 'AGY owners disagree about the conversation directory', STAGE, undefined, {sessionId: row.sessionId});
      const rowTime = Date.parse(row.updatedAt), oldTime = old ? Date.parse(old.updatedAt) : -Infinity;
      const newerIdle = old && old.status !== 'active' && (rowTime > oldTime || (rowTime === oldTime && (row.stepCount ?? -1) > (old.stepCount ?? -1)));
      if (!old || row.status === 'active' || newerIdle) sessions.set(row.sessionId, row);
    }
    return {sessions: [...sessions.values()]};
  };
}

function normalizeCancelRow(data, sessionId, {activeBackgroundIds = null, activeBackgroundTasks = null} = {}) {
  const summaries = data?.trajectorySummaries;
  if (!summaries || typeof summaries !== 'object' || Array.isArray(summaries)) {
    throw acpError('PROTOCOL_ERROR', 'Missing native AGY trajectory summaries', STAGE);
  }
  const row = summaries[sessionId];
  if (row === undefined) return null;
  if (!row || typeof row !== 'object' || Array.isArray(row)) {
    throw acpError('PROTOCOL_ERROR', 'Invalid native AGY summary row', STAGE, undefined, {sessionId});
  }
  const {hasBackgroundTask, backgroundTaskStepIndices} = resolveRowBackgroundTaskState(
    sessionId, row, {activeBackgroundIds, activeBackgroundTasks},
  );
  const rawStatus = nativeStatus(row.status);
  const status = rawStatus === 'idle' && hasBackgroundTask ? 'active' : rawStatus;
  return {
    sessionId,
    nativeStatus: row.status || null,
    status,
    hasBackgroundTask,
    backgroundTaskStepIndices,
    lastUserInputTime: typeof row.lastUserInputTime === 'string' ? row.lastUserInputTime : null,
    lastUserInputStepIndex: Number.isInteger(row.lastUserInputStepIndex) ? row.lastUserInputStepIndex : null,
    stepCount: Number.isInteger(row.stepCount) ? row.stepCount : null,
    trajectoryId: typeof row.trajectoryId === 'string' ? row.trajectoryId : null,
    waitingStepCount: Array.isArray(row.waitingSteps) ? row.waitingSteps.length : 0,
    waitingSteps: normalizeWaitingSteps(row.waitingSteps),
    interrupted: row.interrupted === true,
    latestTerminationReason: typeof row.latestExecutorTerminationReason === 'string' ? row.latestExecutorTerminationReason : null,
  };
}

function createNativeCanceller({appDataDir = 'antigravity-cli', home = os.homedir(),
  daemonDir = path.join(home, '.gemini', appDataDir, 'daemon'), isAlive = pid => process.kill(pid, 0),
  read = readOwner, readBackgroundTasks, cancel = cancelOwnerCascade, readTimeoutMs = 5000, cancelTimeoutMs = 5000,
  confirmTimeoutMs = 3000, confirmPollMs = 150, sleep = ms => new Promise(r => setTimeout(r, ms)),
  getOwners} = {}) {
  const bgReader = defaultBgTaskReader(read, readBackgroundTasks);
  return async (sessionId, {expectedExecution = null} = {}) => {
    const discoverStage = `${CANCEL_STAGE}/discover`;
    const confirmStage = `${CANCEL_STAGE}/confirm`;
    let owners;
    try { owners = getOwners ? await getOwners({allowStartPrivate: false, sessionId}) : discoverAliveOwners({daemonDir, isAlive, stage: discoverStage}); }
    catch (error) {
      error.data = {...error.data, sessionId, notSubmitted: true};
      throw error;
    }
    if (!owners || !owners.length) {
      throw acpError('NATIVE_OWNER_UNAVAILABLE', 'No active Antigravity Desktop owner was found', discoverStage, undefined, {sessionId, notSubmitted: true});
    }
    const matches = [];
    const readErrors = [];
    for (const owner of owners) {
      try {
        const {data, activeBackgroundTasks} = await readOwnerWithBackground(owner, read, bgReader, {
          readOpts: {timeoutMs: readTimeoutMs},
          bgTimeoutMs: readTimeoutMs,
        });
        const row = normalizeCancelRow(data, sessionId, {activeBackgroundTasks});
        if (row) matches.push({owner, row});
      } catch (error) {
        readErrors.push(error);
      }
    }
    if (readErrors.length) {
      const primary = acpError(readErrors[0].code || 'NATIVE_DISCOVERY_FAILED', readErrors[0].message, discoverStage, readErrors[0], {sessionId, notSubmitted: true});
      if (readErrors.length > 1) primary.suppressed = readErrors.slice(1);
      throw primary;
    }
    const activeMatches = matches.filter(m => m.row.status === 'active');
    const idleMatches = matches.filter(m => m.row.status === 'idle');
    const unknownMatches = matches.filter(m => m.row.status === 'notLoaded');
    if (activeMatches.length > 1) {
      throw acpError('AMBIGUOUS_DESKTOP_OWNER', 'Multiple Antigravity Desktop owners report this chat as active', discoverStage, undefined,
        {sessionId, activeOwnerCount: activeMatches.length, notSubmitted: true});
    }
    if (activeMatches.length === 0) {
      if (unknownMatches.length > 0) {
        throw acpError('DESKTOP_STATE_UNKNOWN', 'Antigravity Desktop reported an unknown state for this chat', discoverStage, undefined,
          {sessionId, nativeStatus: unknownMatches[0].row.nativeStatus, notSubmitted: true});
      }
      if (idleMatches.length > 0) {
        const row = idleMatches[0].row;
        return {status: 'alreadyIdle', confirmed: true, submitted: false, nativeStatus: row.nativeStatus,
          interrupted: row.interrupted, latestTerminationReason: row.latestTerminationReason};
      }
      throw acpError('NATIVE_SESSION_NOT_FOUND', 'Antigravity Desktop does not report this chat', discoverStage, undefined, {sessionId, notSubmitted: true});
    }
    const target = activeMatches[0];
    // Best-effort execution identity guard before sending CancelCascadeInvocation.
    // Note: CancelCascadeInvocationRequest only carries cascadeId (no invocation ID),
    // so a same-millisecond race with a newly started desktop turn cannot be eliminated atomically.
    if (expectedExecution) {
      const timeChanged = expectedExecution.lastUserInputTime && target.row.lastUserInputTime &&
        target.row.lastUserInputTime !== expectedExecution.lastUserInputTime;
      const stepChanged = expectedExecution.lastUserInputStepIndex != null && target.row.lastUserInputStepIndex != null &&
        target.row.lastUserInputStepIndex !== expectedExecution.lastUserInputStepIndex;
      if (timeChanged || stepChanged) {
        throw acpError('EXECUTION_CHANGED', 'A newer Antigravity Desktop run started; tap Stop again if you want to stop it', discoverStage, undefined,
          {sessionId, notSubmitted: true});
      }
    }
    try { isAlive(target.owner.pid); }
    catch (cause) {
      throw acpError(cause.code === 'ESRCH' ? 'NATIVE_OWNER_EXITED' : 'NATIVE_DISCOVERY_FAILED',
        'Antigravity Desktop owner is no longer available before stop could be sent', discoverStage, cause, {sessionId, notSubmitted: true});
    }

    if (target.row.nativeStatus !== 'CASCADE_RUN_STATUS_CANCELING') {
      await cancel(target.owner, sessionId, {timeoutMs: cancelTimeoutMs});
    }

    const deadline = Date.now() + Math.max(0, confirmTimeoutMs);
    let lastNativeStatus = target.row.nativeStatus;
    while (true) {
      const remaining = deadline - Date.now();
      if (remaining > 0 && confirmPollMs > 0) await sleep(Math.min(confirmPollMs, remaining));
      try { isAlive(target.owner.pid); }
      catch (cause) {
        return {status: 'accepted', confirmed: false, submitted: true, reason: cause.code === 'ESRCH' ? 'owner_exited' : 'owner_check_failed',
          confirmDiagnostic: diagnostic(acpError('NATIVE_OWNER_EXITED', 'Antigravity Desktop owner exited during stop confirmation', confirmStage, cause, {sessionId}))};
      }
      try {
        const {data, activeBackgroundTasks} = await readOwnerWithBackground(target.owner, read, bgReader, {
          readOpts: {timeoutMs: readTimeoutMs},
          bgTimeoutMs: readTimeoutMs,
        });
        const row = normalizeCancelRow(data, sessionId, {activeBackgroundTasks});
        if (!row || row.status === 'notLoaded') {
          return {status: 'accepted', confirmed: false, submitted: true, nativeStatus: row?.nativeStatus || null, reason: 'state_unknown'};
        }
        lastNativeStatus = row.nativeStatus;
        if (row.status === 'idle') {
          return {status: 'stopped', confirmed: true, submitted: true, nativeStatus: row.nativeStatus,
            interrupted: row.interrupted, latestTerminationReason: row.latestTerminationReason};
        }
      } catch (confirmError) {
        return {status: 'accepted', confirmed: false, submitted: true, nativeStatus: lastNativeStatus, reason: 'confirm_failed',
          confirmDiagnostic: diagnostic(confirmError)};
      }
      if (Date.now() >= deadline) {
        return {status: 'accepted', confirmed: false, submitted: true, nativeStatus: lastNativeStatus};
      }
    }
  };
}

function createNativeStepReader({appDataDir = 'antigravity-cli', home = os.homedir(),
  daemonDir = path.join(home, '.gemini', appDataDir, 'daemon'), isAlive = pid => process.kill(pid, 0),
  read = readOwner, readBackgroundTasks, readSteps = readOwnerSteps, timeoutMs = 15000, getOwners} = {}) {
  const bgReader = defaultBgTaskReader(read, readBackgroundTasks);
  return async (sessionId, stepOffset = 0) => {
    const owners = getOwners ? await getOwners({allowStartPrivate: true, sessionId}) : discoverAliveOwners({daemonDir, isAlive, stage: STEPS_STAGE});
    if (!owners || !owners.length) return null;
    const matches = [];
    for (const owner of owners) {
      const {data, activeBackgroundTasks} = await readOwnerWithBackground(owner, read, bgReader, {
        readOpts: {timeoutMs},
        bgTimeoutMs: timeoutMs,
      });
      const row = normalizeCancelRow(data, sessionId, {activeBackgroundTasks});
      if (row) matches.push({owner, row});
    }
    const active = matches.filter(m => m.row.status === 'active');
    const target = active.length === 1 ? active[0] : (active.length === 0 && matches.length === 1 ? matches[0] : null);
    if (!target) return null;
    const res = await readSteps(target.owner, sessionId, stepOffset, {timeoutMs});
    const steps = Array.isArray(res?.steps) ? res.steps : [];
    return {steps, stepOffset, row: target.row};
  };
}

function createNativeInteractionResponder({appDataDir = 'antigravity-cli', home = os.homedir(),
  daemonDir = path.join(home, '.gemini', appDataDir, 'daemon'), isAlive = pid => process.kill(pid, 0),
  read = readOwner, respond = respondOwnerInteraction, readTimeoutMs = 5000, respondTimeoutMs = 5000, getOwners} = {}) {
  return async (sessionId, {stepIndex, allow, forSession = false, waitingStep = null, askQuestion = null} = {}) => {
    const discoverStage = `${INTERACTION_STAGE}/discover`;
    const owners = getOwners ? await getOwners({allowStartPrivate: false, sessionId}) : discoverAliveOwners({daemonDir, isAlive, stage: discoverStage});
    if (!owners || !owners.length) {
      throw acpError('NATIVE_OWNER_UNAVAILABLE', 'No active Antigravity Desktop owner was found', discoverStage, undefined, {sessionId, stepIndex, notSubmitted: true});
    }
    const matches = [];
    const readErrors = [];
    for (const owner of owners) {
      try {
        const row = normalizeCancelRow(await read(owner, {timeoutMs: readTimeoutMs}), sessionId);
        if (row) matches.push({owner, row});
      } catch (error) { readErrors.push(error); }
    }
    if (readErrors.length) {
      const primary = acpError(readErrors[0].code || 'NATIVE_DISCOVERY_FAILED', readErrors[0].message, discoverStage, readErrors[0], {sessionId, stepIndex, notSubmitted: true});
      if (readErrors.length > 1) primary.suppressed = readErrors.slice(1);
      throw primary;
    }
    const activeMatches = matches.filter(m => m.row.status === 'active');
    if (activeMatches.length > 1) {
      throw acpError('AMBIGUOUS_DESKTOP_OWNER', 'Multiple Antigravity Desktop owners report this chat as active', discoverStage, undefined, {sessionId, stepIndex, notSubmitted: true});
    }
    if (activeMatches.length === 0) {
      throw acpError('STALE_APPROVAL', 'Antigravity Desktop approval is no longer pending', discoverStage, undefined, {sessionId, stepIndex, notSubmitted: true});
    }
    const target = activeMatches[0];
    const liveWaiting = target.row.waitingSteps.find(w => w.stepIndex === stepIndex) || waitingStep;
    if (!liveWaiting || !target.row.waitingSteps.some(w => w.stepIndex === stepIndex)) {
      throw acpError('STALE_APPROVAL', 'Antigravity Desktop step is no longer waiting for approval', discoverStage, undefined, {sessionId, stepIndex, notSubmitted: true});
    }
    const interaction = buildCascadeUserInteraction({
      trajectoryId: target.row.trajectoryId || '',
      stepIndex,
      allow,
      forSession,
      waitingStep: liveWaiting,
      askQuestion,
    });
    await respond(target.owner, sessionId, interaction, {timeoutMs: respondTimeoutMs});
    return {submitted: true, stepIndex, allow: allow === true};
  };
}

function createNativeSessionStarter({appDataDir = 'antigravity-cli', home = os.homedir(),
  daemonDir = path.join(home, '.gemini', appDataDir, 'daemon'), isAlive = pid => process.kill(pid, 0),
  start = startOwnerCascade, timeoutMs = 5000, getOwners, onMutation} = {}) {
  return async cwd => {
    const owners = getOwners ? await getOwners({allowStartPrivate: true}) : discoverAliveOwners({daemonDir, isAlive, stage: `${SEND_STAGE}/discover`});
    if (!owners || !owners.length) return null; // Desktop not running and no managed LS -> caller falls back to ACP.
    const res = await start(owners[0], cwd, {timeoutMs});
    if (typeof res?.cascadeId !== 'string' || !res.cascadeId) {
      throw acpError('PROTOCOL_ERROR', 'Native AGY StartCascade omitted cascadeId', `${SEND_STAGE}/start`);
    }
    onMutation?.(res.cascadeId, owners[0]);
    return {sessionId: res.cascadeId};
  };
}

function createNativeMessageSender({appDataDir = 'antigravity-cli', home = os.homedir(),
  daemonDir = path.join(home, '.gemini', appDataDir, 'daemon'), isAlive = pid => process.kill(pid, 0),
  read = readOwner, readModels = readOwnerModelConfigs, send = sendOwnerMessage,
  readTimeoutMs = 5000, sendTimeoutMs = 10000, modelCacheTtlMs = 60_000,
  defaultResponseLanguage = process.env.REMODEX_AGY_RESPONSE_LANGUAGE ?? 'zh-CN',
  getOwners, onMutation} = {}) {
  let cachedModelKey = null, cachedModelData = null, cachedModelAt = 0;
  return async (sessionId, blocks, {model = null, fullAccess = false, responseLanguage = defaultResponseLanguage} = {}) => {
    const owners = getOwners ? await getOwners({allowStartPrivate: true, sessionId, forWrite: true}) : discoverAliveOwners({daemonDir, isAlive, stage: `${SEND_STAGE}/discover`});
    if (!owners || !owners.length) return null; // Desktop not running and no managed LS -> caller falls back to ACP.
    let target = owners[0];
    if (owners.length > 1) {
      const matched = [];
      for (const owner of owners) {
        const row = normalizeCancelRow(await read(owner, {timeoutMs: readTimeoutMs}), sessionId);
        if (row) matched.push(owner);
      }
      if (matched.length === 1) target = matched[0];
    }
    const ownerKey = `${target.pid}:${target.httpPort}`;
    let modelConfigs;
    if (cachedModelKey === ownerKey && cachedModelData && Date.now() - cachedModelAt < modelCacheTtlMs) {
      modelConfigs = cachedModelData;
    } else {
      modelConfigs = await readModels(target, {timeoutMs: readTimeoutMs});
      cachedModelKey = ownerKey;
      cachedModelData = modelConfigs;
      cachedModelAt = Date.now();
    }
    const planModel = resolveDesktopPlanModel(modelConfigs, model);
    await send(target, sessionId, blocks, {planModel, fullAccess, responseLanguage, timeoutMs: sendTimeoutMs});
    onMutation?.(sessionId, target);
    return {submitted: true, planModel};
  };
}

module.exports = {
  createNativeCatalogReader, createNativeCanceller, createNativeStepReader, createNativeInteractionResponder,
  createNativeSessionStarter, createNativeMessageSender, resolveDesktopPlanModel, resolveLowEffortPredictionModel,
  callOwnerModelResponse,
  normalizeNativeCatalog, normalizeCancelRow, normalizeWaitingSteps, buildCascadeUserInteraction,
  nativeStatus, readOwner, readOwnerBackgroundTasks, extractActiveBackgroundConversationIds,
  extractActiveBackgroundTasksByConversation, filterAwaitedBackgroundTasksForRow,
  readOwnerSteps, readOwnerModelConfigs, readOwnerUserStatus, readOwnerQuotaSummary,
  normalizeNativeQuotaSummary, normalizeNativeModels, resolveNativeModelIdFromEnum, loadOwnerTrajectory,
  openConnectStream, subscribeOwnerSummaries, startOwnerCascade, sendOwnerMessage,
  cancelOwnerCascade, respondOwnerInteraction, discoverAliveOwners,
};
