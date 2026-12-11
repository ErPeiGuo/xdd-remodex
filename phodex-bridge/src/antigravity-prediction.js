const {createHash} = require('node:crypto');
const {createPredictionCache} = require('./composer-prediction-cache');
const {acpError} = require('./acp-stdio-client');

const PREDICTION_SYSTEM_PROMPT = [
  '你是编程助手聊天输入框的下一步消息预测器。',
  '请根据最近对话上下文，预测用户接下来最可能直接发送的一条简短消息（指令、追问、确认或下一步请求）。',
  '规则：',
  '1. 使用与用户最近消息一致的语言，语气自然、直接可发送，尽量简短（通常 4~28 字，不要客套、不要解释、不要加引号）。',
  '2. 紧贴最近一轮助手最终回复中的末尾交付状态、待选方案、刚完成功能的后续动作（如真机实测、查看日志、提交或继续下一项）或最自然的追问。',
  '3. 严禁重复索要或催促助手已在最新回复中明确给出、交付或完成的产物（例如回复末尾已经给出 APK/安装包路径、下载链接、测试结果或明确已完成构建交付时，绝不能再预测“把安装包发出来”或“打包好了吗”之类的问题，应预测拿到结果后的真机安装测试、问题反馈、提交代码等下一步）。',
  '4. 仅在对话已明确寒暄道别、完全无任何合理延续方向时返回 null；正常开发协作场景应给出一条最贴合上下文的下一步建议。',
  '5. 只返回严格 JSON 对象，不要 markdown 代码块或任何多余文字：{"suggestion": string | null}。',
].join('\n');

function extractUserText(item) {
  const content = Array.isArray(item?.content) ? item.content : [];
  const parts = [];
  let imageCount = 0;
  for (const part of content) {
    if (!part || typeof part !== 'object') continue;
    if (part.type === 'text' && typeof part.text === 'string' && part.text.trim()) {
      parts.push(part.text.trim());
    } else if (part.type === 'image' || part.type === 'localImage') {
      imageCount++;
    }
  }
  if (imageCount > 0) parts.push(imageCount === 1 ? '[图片附件]' : `[${imageCount}张图片附件]`);
  return parts.join('\n').trim();
}

function truncateMiddle(text, maxChars, {headRatio = 0.65} = {}) {
  const trimmed = String(text || '').trim();
  if (trimmed.length <= maxChars) return trimmed;
  const head = Math.floor(maxChars * headRatio);
  const tail = Math.max(0, maxChars - head - 8);
  return `${trimmed.slice(0, head)}\n...[略]...\n${trimmed.slice(trimmed.length - tail)}`;
}

function computePredictionTurnSignature(turn) {
  const turnId = typeof turn?.id === 'string' ? turn.id : '';
  const items = Array.isArray(turn?.items) ? turn.items : [];
  const dialogueDigestInputs = items
    .filter(it => it?.type === 'userMessage' || it?.type === 'agentMessage')
    .map(it => {
      if (it.type === 'userMessage') {
        return ['userMessage', it.id || '', extractUserText(it)];
      }
      return ['agentMessage', it.id || '', typeof it.text === 'string' ? it.text.trim() : ''];
    });
  const digest = createHash('sha256')
    .update(JSON.stringify({turnId, status: turn?.status || '', count: items.length, dialogue: dialogueDigestInputs}))
    .digest('hex')
    .slice(0, 16);
  return `${turnId}@${digest}`;
}

function formatTurnsForPrediction(turns, {maxTurns = 4, maxTotalChars = 6500} = {}) {
  const recent = Array.isArray(turns) ? turns.slice(-maxTurns) : [];
  const blocks = [];
  recent.forEach((turn, idx) => {
    const isLatest = idx === recent.length - 1;
    const items = Array.isArray(turn?.items) ? turn.items : [];
    const userTexts = items
      .filter(it => it?.type === 'userMessage')
      .map(extractUserText)
      .filter(Boolean);
    const agentTexts = items
      .filter(it => it?.type === 'agentMessage' && typeof it.text === 'string' && it.text.trim())
      .map(it => it.text.trim());
    if (!userTexts.length && !agentTexts.length) return;
    const lines = [];
    if (userTexts.length) {
      lines.push(`用户：${truncateMiddle(userTexts.join('\n'), isLatest ? 1200 : 400)}`);
    }
    if (agentTexts.length) {
      if (isLatest) {
        const finalAgent = agentTexts.at(-1);
        // When a resumed/long turn ends with a comprehensive final reply (>= 240 chars), drop earlier
        // interim progress updates ("still building, will deliver soon") so they never mislead prediction.
        if (agentTexts.length > 1 && finalAgent.length < 240) {
          lines.push(`助手（前序汇报）：${truncateMiddle(agentTexts.at(-2), 800, {headRatio: 0.35})}`);
          lines.push(`助手（最新最终回复）：${truncateMiddle(finalAgent, 2600, {headRatio: 0.35})}`);
        } else {
          lines.push(`助手：${truncateMiddle(finalAgent, 3400, {headRatio: 0.35})}`);
        }
      } else {
        lines.push(`助手：${truncateMiddle(agentTexts.at(-1), 600, {headRatio: 0.35})}`);
      }
    }
    blocks.push(lines.join('\n'));
  });
  let combined = blocks.join('\n\n');
  if (combined.length > maxTotalChars) {
    combined = combined.slice(combined.length - maxTotalChars);
  }
  return combined.trim();
}

function parsePredictionJson(rawText) {
  if (typeof rawText !== 'string' || !rawText.trim()) {
    throw acpError('PROTOCOL_ERROR', 'Empty Antigravity prediction response', 'composer/prediction/decode');
  }
  let cleaned = rawText.trim();
  const fenced = /^```(?:json)?\s*\n?([\s\S]*?)\n?```$/i.exec(cleaned);
  if (fenced) cleaned = fenced[1].trim();
  let parsed;
  try {
    parsed = JSON.parse(cleaned);
  } catch (cause) {
    throw acpError('PROTOCOL_ERROR', 'Invalid Antigravity prediction JSON', 'composer/prediction/decode', cause);
  }
  if (!parsed || typeof parsed !== 'object' || !('suggestion' in parsed)) {
    throw acpError('PROTOCOL_ERROR', 'Missing suggestion field in Antigravity prediction response', 'composer/prediction/decode');
  }
  const value = parsed.suggestion;
  if (value !== null && typeof value !== 'string') {
    throw acpError('PROTOCOL_ERROR', 'Invalid suggestion field type in Antigravity prediction response', 'composer/prediction/decode');
  }
  if (value === null) return null;
  const trimmed = value.trim();
  if (!trimmed || trimmed.length > 240) return null;
  return trimmed;
}

function createAntigravityPredictor({
  cacheDir,
  getSessionSnapshot,
  callModel,
  env = process.env,
}) {
  const disk = cacheDir ? createPredictionCache(cacheDir) : null;
  const inFlight = new Map();
  const work = new Set();
  let sequence = 0;

  function isEnabled() {
    const raw = String(env.REMODEX_AGY_PREDICTION_ENABLED ?? '1').trim().toLowerCase();
    return !['0', 'false', 'off', 'no'].includes(raw);
  }

  function invalidate(threadId, keepTurnId = null) {
    if (!threadId) return;
    for (const job of work) {
      if (job.threadId === threadId && (!keepTurnId || job.sourceTurnId !== keepTurnId)) {
        job.superseded = true;
      }
    }
  }

  async function read({threadId, sourceTurnId, trigger = 'catch_up'} = {}) {
    if (typeof threadId !== 'string' || !threadId || typeof sourceTurnId !== 'string' || !sourceTurnId ||
        !['live', 'catch_up'].includes(trigger)) {
      throw acpError('INVALID_INPUT', 'Invalid composer prediction request', 'composer/prediction/read');
    }
    const skip = () => ({sourceTurnId, text: null});
    if (!isEnabled() || !callModel) return skip();

    const key = createHash('sha256').update(JSON.stringify(['antigravity', threadId])).digest('hex');
    const sampleKey = JSON.stringify([key, sourceTurnId]);
    const existing = inFlight.get(sampleKey);
    if (existing && !existing.job.superseded) return await existing.promise;

    const job = {threadId, sourceTurnId, key, order: ++sequence, superseded: false};
    work.add(job);

    const task = (async () => {
      try {
        const snapshot = await getSessionSnapshot(threadId, sourceTurnId);
        if (job.superseded || !snapshot || snapshot.isActive) return skip();
        const latestTurn = Array.isArray(snapshot.turns) ? snapshot.turns.at(-1) : null;
        if (!latestTurn || latestTurn.id !== sourceTurnId || latestTurn.status !== 'completed') {
          return skip();
        }
        const cacheTurnToken = computePredictionTurnSignature(latestTurn);
        if (disk) {
          const cached = await disk.read(key, cacheTurnToken);
          if (job.superseded) return skip();
          if (cached) return {sourceTurnId, text: cached.text};
        }
        for (const older of work) {
          if (older.key === key && older.sourceTurnId !== sourceTurnId && older.order < job.order) {
            older.superseded = true;
          }
        }
        const prompt = formatTurnsForPrediction(snapshot.turns);
        if (!prompt) return skip();

        const raw = await callModel({
          threadId,
          sessionModel: snapshot.model || null,
          overrideModel: String(env.REMODEX_AGY_PREDICTION_MODEL || '').trim() || null,
          systemPrompt: PREDICTION_SYSTEM_PROMPT,
          prompt,
        });
        if (job.superseded) return skip();
        const text = parsePredictionJson(raw?.response);
        const result = {sourceTurnId, text};
        if (job.superseded) return skip();
        if (disk) {
          await disk.write(key, {sourceTurnId: cacheTurnToken, text}, () => !job.superseded);
        }
        return job.superseded ? skip() : result;
      } finally {
        work.delete(job);
      }
    })();

    inFlight.set(sampleKey, {job, promise: task});
    try {
      return await task;
    } finally {
      if (inFlight.get(sampleKey)?.promise === task) inFlight.delete(sampleKey);
    }
  }

  return {read, invalidate};
}

module.exports = {
  createAntigravityPredictor,
  computePredictionTurnSignature,
  formatTurnsForPrediction,
  parsePredictionJson,
  PREDICTION_SYSTEM_PROMPT,
};
