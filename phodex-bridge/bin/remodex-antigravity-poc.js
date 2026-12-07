#!/usr/bin/env node
// Explicit, local-only ACP experiment. Never reads/copies credentials or modifies bridge configuration.
const fs = require('node:fs');
const path = require('node:path');
const {parseArgs} = require('node:util');
const {AntigravityPocRuntime} = require('../src/antigravity-poc-runtime');
const {diagnostic} = require('../src/ai-session-rpc');

async function main() {
  const {values} = parseArgs({options: {
    bin: {type: 'string', default: 'agy'}, cwd: {type: 'string'}, output: {type: 'string'},
    prompt: {type: 'string'}, list: {type: 'boolean', default: false},
    load: {type: 'string'}, resume: {type: 'string'}, 'cancel-after-ms': {type: 'string'},
    timeout: {type: 'string', default: '90000'}, help: {type: 'boolean'},
  }});
  if (values.help) {
    console.log('node phodex-bridge/bin/remodex-antigravity-poc.js --bin /absolute/agy --cwd /absolute/test-dir [--list] [--prompt TEXT] [--load ID | --resume ID] [--cancel-after-ms N] [--output /private/result.jsonl]');
    return;
  }
  if (!values.cwd || !path.isAbsolute(values.cwd) || !fs.statSync(values.cwd).isDirectory()) throw new Error('--cwd must be an existing absolute directory');
  if (values.load && values.resume) throw new Error('Choose --load or --resume');
  const timeoutMs = Number(values.timeout), cancelMs = values['cancel-after-ms'] == null ? null : Number(values['cancel-after-ms']);
  if (!Number.isSafeInteger(timeoutMs) || timeoutMs < 100 || (cancelMs !== null && (!Number.isSafeInteger(cancelMs) || cancelMs < 0))) throw new Error('Invalid timeout');
  // Exclusive creation prevents overwriting evidence or following an existing symlink.
  const fd = values.output ? fs.openSync(values.output, 'wx', 0o600) : null;
  let records = 0, bytes = 0, truncated = false;
  function record(event, data) {
    const line = JSON.stringify({time: new Date().toISOString(), event, data}) + '\n';
    if (fd !== null) {
      if (bytes + Buffer.byteLength(line) <= 8 * 1024 * 1024) {fs.writeSync(fd, line); bytes += Buffer.byteLength(line);}
      else if (!truncated) {fs.writeSync(fd, JSON.stringify({event: 'truncated', limitBytes: 8 * 1024 * 1024}) + '\n'); truncated = true;}
    }
    records++;
    if (event === 'initialize') console.log(JSON.stringify({event, ...data}));
    else if (event === 'notification') {
      const update = data.params?.update;
      if (update?.sessionUpdate === 'agent_message_chunk' && update.content?.type === 'text') process.stdout.write(update.content.text);
    } else if (event === 'list') console.log(JSON.stringify({event, count: data.sessions?.length, hasNextPage: Boolean(data.nextCursor)}));
    else if (event === 'process-diagnostics') return;
    else if (event === 'failure') console.error(JSON.stringify({event, type: data.type, code: data.code, stage: data.stage, message: data.message}));
    else console.log(JSON.stringify({event, ...(event === 'permission' ? {decision: 'cancelled', reason: 'PoC has no interactive approval UI'} : {data})}));
  }
  const runtime = new AntigravityPocRuntime({command: values.bin, args: ['acp'], cwd: values.cwd, timeoutMs});
  runtime.on('notification', message => record('notification', message));
  runtime.on('permission', permission => {record('permission', permission); runtime.answerPermission(permission.id, null);});
  const controller = new AbortController();
  const onSignal = () => controller.abort(new DOMException('Interrupted by caller', 'AbortError'));
  process.once('SIGINT', onSignal); process.once('SIGTERM', onSignal);
  let primary;
  try {
    const info = await runtime.initialize(); record('initialize', info);
    if (values.list) record('list', await runtime.listSessions());
    let sessionId;
    if (values.load || values.resume) {
      sessionId = values.load || values.resume;
      record('restored', await runtime.restoreSession(sessionId, values.cwd, {replay: Boolean(values.load)}));
    } else if (values.prompt) {
      const session = await runtime.newSession(values.cwd); sessionId = session.sessionId; record('created', session);
    }
    if (values.prompt) {
      const timer = cancelMs === null ? null : setTimeout(onSignal, cancelMs);
      try {record('prompt-result', await runtime.prompt(sessionId, values.prompt, {timeoutMs, signal: controller.signal}));}
      finally {clearTimeout(timer);}
      if (controller.signal.aborted) process.exitCode = 130;
    }
  } catch (error) {primary = error; process.exitCode = controller.signal.aborted ? 130 : 1;}
  finally {
    try {await runtime.close();} catch (error) {if (primary) (primary.suppressed ||= []).push(error); else {primary = error; process.exitCode = 1;}}
    process.removeListener('SIGINT', onSignal); process.removeListener('SIGTERM', onSignal);
    if (primary) record('failure', diagnostic(primary));
    // Process diagnostics are kept in the private report, never printed as a raw stderr dump.
    if (fd !== null) {
      record('process-diagnostics', {stderr: runtime.client.stderr, stderrTruncated: runtime.client.stderrTruncated});
      fs.closeSync(fd);
    }
    console.log(JSON.stringify({event: 'finished', records, reportTruncated: truncated, output: values.output || null}));
  }
}
main().catch(error => {console.error(error); process.exitCode = 1;});
