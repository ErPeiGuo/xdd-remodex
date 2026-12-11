// Test-only disk-backed ACP source: changing the JSON simulates another client.
const fs = require('node:fs');
const readline = require('node:readline');
const file = process.argv[2];
const send = message => process.stdout.write(JSON.stringify({jsonrpc: '2.0', ...message}) + '\n');
const result = (id, value) => send({id, result: value});
let cached, pending;
readline.createInterface({input: process.stdin}).on('line', line => {
  // Official agy keeps the source catalog/trajectories in process memory.
  const req = JSON.parse(line), data = cached ||= JSON.parse(fs.readFileSync(file, 'utf8'));
  if (req.method === 'initialize') return result(req.id, {protocolVersion: 1, agentCapabilities: {loadSession: true, sessionCapabilities: {list: {}, resume: {}}}});
  if (req.method === 'session/list') {
    if (data.listError) return send({id: req.id, error: data.listError});
    const offset = Number(req.params.cursor || 0), limit = data.pageSize || 1;
    return result(req.id, {sessions: data.sessions.slice(offset, offset + limit).map(({updates, ...row}) => row),
      nextCursor: offset + limit < data.sessions.length ? String(offset + limit) : null});
  }
  if (req.method === 'session/load') {
    const session = data.sessions.find(s => s.sessionId === req.params.sessionId);
    for (const update of session.updates) send({method: 'session/update', params: {sessionId: session.sessionId, update}});
    if (data.loadError) return send({id: req.id, error: data.loadError});
    return result(req.id, {models: {currentModelId: 'native-model', availableModels: [{modelId: 'native-model'}]}});
  }
  if (req.method === 'session/resume') return result(req.id, {});
  if (req.method === 'session/prompt') {
    if (data.wait) { pending = req; return; }
    send({method: 'session/update', params: {sessionId: req.params.sessionId, update: {sessionUpdate: 'agent_message_chunk', content: {type: 'text', text: 'continued native session'}}}});
    return result(req.id, {stopReason: 'end_turn'});
  }
  if (req.method === 'session/cancel') {
    if (pending) { result(pending.id, {stopReason: 'cancelled'}); pending = null; }
    return;
  }
  send({id: req.id, error: {code: -32601, message: 'Unknown method'}});
});
