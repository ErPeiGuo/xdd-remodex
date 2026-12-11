// ACP loadSession emits replay chunks without message IDs or turn outcome/timestamps.
// Use deterministic positions and retain confirmed local IDs/outcomes when reconciling.
const {acpError} = require('./acp-stdio-client');
const MAX_REPLAY_BYTES = 16 * 1024 * 1024;

function createHistoryReplay(threadId, maxBytes = MAX_REPLAY_BYTES) {
  const replay = {turns: [], error: null};
  let bytes = 0, lastKind;
  function newTurn() {
    const turn = {id: `${threadId}:history:${replay.turns.length}`, status: 'unknown',
      historySource: 'acp-replay', items: []};
    replay.turns.push(turn);
    return turn;
  }
  function item(turn, type) {
    const entry = {id: `${turn.id}:${turn.items.length}`, type};
    turn.items.push(entry);
    return entry;
  }
  replay.receive = update => {
    if (replay.error) return;
    try {
      bytes += Buffer.byteLength(JSON.stringify(update));
      if (bytes > maxBytes) throw acpError('HISTORY_LIMIT', 'Native Antigravity history exceeds replay limit', 'session/load', undefined, {maxBytes, truncated: false, threadId});
      const kind = update.sessionUpdate;
      if (kind === 'user_message_chunk') {
        const turn = !replay.turns.length || lastKind !== kind ? newTurn() : replay.turns.at(-1);
        const user = turn.items.at(-1)?.type === 'userMessage' ? turn.items.at(-1) : item(turn, 'userMessage');
        user.content ||= [];
        const content = update.content;
        if (content?.type === 'text' && typeof content.text === 'string') {
          if (user.content.at(-1)?.type === 'text') user.content.at(-1).text += content.text;
          else user.content.push({type: 'text', text: content.text});
        } else if (content?.type === 'image' && content.data && content.mimeType) {
          user.content.push({type: 'image', url: `data:${content.mimeType};base64,${content.data}`});
        } else throw acpError('UNSUPPORTED_OUTPUT', 'Unsupported native Antigravity user history content', 'session/load', undefined, {type: content?.type, threadId});
      } else if (kind === 'agent_message_chunk' || kind === 'agent_thought_chunk') {
        if (update.content?.type !== 'text' || typeof update.content.text !== 'string') throw acpError('UNSUPPORTED_OUTPUT', 'Unsupported native Antigravity history content', 'session/load', undefined, {type: update.content?.type, threadId});
        const turn = replay.turns.at(-1) || newTurn(), type = kind === 'agent_thought_chunk' ? 'reasoning' : 'agentMessage';
        const entry = turn.items.at(-1)?.type === type ? turn.items.at(-1) : item(turn, type);
        entry.text = (entry.text || '') + update.content.text;
        if (type === 'reasoning') {
          entry.content = [{type: 'text', text: entry.text}];
          entry.summary = [entry.text];
        }
      } else if (kind === 'tool_call' || kind === 'tool_call_update') {
        if (typeof update.toolCallId !== 'string' || !update.toolCallId) throw acpError('PROTOCOL_ERROR', 'Missing native tool call ID', 'session/load');
        const turn = replay.turns.at(-1) || newTurn();
        let entry = turn.items.find(i => i.id === update.toolCallId);
        if (!entry) { entry = item(turn, update.kind === 'edit' ? 'fileChange' : 'commandExecution'); entry.id = update.toolCallId; }
        entry.acp = {...entry.acp, ...update};
        if (update.status != null) entry.status = update.status === 'completed' ? 'completed' : update.status === 'failed' ? 'failed' : 'inProgress';
        if (entry.type === 'commandExecution') {
          entry.command = update.rawInput?.CommandLine || update.title || entry.command || 'Antigravity tool';
          if (update.rawOutput != null) entry.aggregatedOutput = typeof update.rawOutput === 'string' ? update.rawOutput
            : update.rawOutput.output || JSON.stringify(update.rawOutput);
          else if (update.content) entry.aggregatedOutput = update.content.filter(c => c.type === 'content' && c.content?.type === 'text').map(c => c.content.text).join('\n');
          if (update.rawOutput?.exit_code != null) entry.exitCode = update.rawOutput.exit_code;
        } else if (update.content) {
          entry.changes = update.content.filter(c => c.type === 'diff').map(c => ({path: c.path, kind: c.oldText == null ? 'add' : 'update', diff: c.newText || ''}));
        }
      } else return; // Configuration/catalog notifications are not chat messages.
      lastKind = kind;
    } catch (error) { replay.error = error; }
  };
  return replay;
}

function userText(turn) {
  return JSON.stringify(turn.items.filter(i => i.type === 'userMessage').flatMap(i => i.content));
}
function reconcileHistory(previous, replayed) {
  if (previous.length > replayed.length) throw acpError('STALE_HISTORY', 'Native replay is shorter than the saved Antigravity history', 'session/load', undefined, {savedTurns: previous.length, replayedTurns: replayed.length});
  return replayed.map((turn, index) => {
    const old = previous[index];
    if (!old || userText(old) !== userText(turn)) return turn;
    const isSingletonId = id => typeof id === 'string' && (id.endsWith(':focus') || id.endsWith(':plan'));
    const oldByType = new Map();
    for (const entry of old.items) {
      if (entry.acp || isSingletonId(entry.id)) continue; // Native tools and singleton focus/plan already have stable IDs.
      if (!oldByType.has(entry.type)) oldByType.set(entry.type, []);
      oldByType.get(entry.type).push(entry);
    }
    const nextStatus = (turn.status && turn.status !== 'unknown' && (old.status === 'inProgress' || old.status === 'unknown'))
      ? turn.status
      : old.status;
    return {...old, ...turn, id: old.id, status: nextStatus, ...(old.startedAtMs ? {startedAtMs: old.startedAtMs} : {}),
      items: turn.items.map(entry => (entry.acp || isSingletonId(entry.id)) ? entry : {...entry, id: oldByType.get(entry.type)?.shift()?.id || entry.id})};
  });
}
module.exports = {createHistoryReplay, reconcileHistory};
