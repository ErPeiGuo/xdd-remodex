// Host-bound session actions. No fork in create, no worktree, no implicit cwd/model.
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const {execFile} = require('node:child_process');
const {promisify} = require('node:util');
const {createHash, randomUUID} = require('node:crypto');
const {failure, diagnostic} = require('./ai-session-rpc');
const {discoverProjects,directoryId,canonical} = require('./ai-session-projects');
const execFileAsync = promisify(execFile);
const hash = value => createHash('sha256').update(JSON.stringify(value)).digest('hex');
const within = (root, file) => file === root || file.startsWith(root + path.sep);

function atomic(file, value) {
  fs.mkdirSync(path.dirname(file), {recursive: true, mode: 0o700});
  const temporary = file + '.' + randomUUID();
  let primary;
  try {
    const fd = fs.openSync(temporary, 'wx', 0o600);
    try { fs.writeFileSync(fd, JSON.stringify(value)); fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
    fs.renameSync(temporary, file);
    const parent = fs.openSync(path.dirname(file), 'r');
    try { fs.fsyncSync(parent); } finally { fs.closeSync(parent); }
  } catch (error) { primary = error; throw error; }
  finally {
    try { fs.rmSync(temporary, {force: true}); }
    catch (error) { if (primary) (primary.suppressed ??= []).push(error); else throw error; }
  }
}

function createSessionHost(config, request) {
  if (!config?.id || !path.isAbsolute(config.stateDir || '') || !Array.isArray(config.allowedRoots) || !config.allowedRoots.length)
    throw failure('CONFIG_INVALID', 'Host id, absolute stateDir and allowedRoots are required.');
  const pending = new Map();
  const identity = {hostId: config.id, hostName: config.name || config.id, systemHostname: os.hostname()};
  const recordsDir = path.join(config.stateDir, 'operations');

  async function directory(cwd) {
    if (typeof cwd !== 'string' || !path.isAbsolute(cwd)) throw failure('INVALID_DIRECTORY', 'An absolute existing project directory is required.');
    const real = await fs.promises.realpath(cwd);
    const roots = await Promise.all(config.allowedRoots.map(root => fs.promises.realpath(root)));
    if (!roots.some(root => within(root, real))) throw failure('PERMISSION_DENIED', 'Project directory is outside this host’s configured roots.');
    if (!(await fs.promises.stat(real)).isDirectory()) throw failure('INVALID_DIRECTORY', 'Selected path is not a directory.');
    await fs.promises.access(real, fs.constants.R_OK | fs.constants.X_OK | fs.constants.W_OK);
    return real;
  }
  async function git(cwd) {
    try { return (await execFileAsync('git', ['-C', cwd, 'rev-parse', '--is-inside-work-tree'],
      {timeout: 5000, maxBuffer: 8192, env:{...process.env,LC_ALL:'C'}})).stdout.trim() === 'true'; }
    catch (error) {
      if (error.code === 128 && /not a git repository/i.test(error.stderr || '')) return false;
      throw failure('GIT_INSPECTION_FAILED', 'Unable to determine Git repository status.', error);
    }
  }
  async function projects() {
    const rows = [], cursors = new Set();
    let cursor = null;
    do {
      const page = await request('project/list', {limit: 100, cursor});
      if (!Array.isArray(page?.data)) throw failure('PROTOCOL_ERROR', 'Codex project/list did not return a project list.');
      rows.push(...page.data);
      cursor = page.nextCursor;
      if (cursor && (cursors.has(cursor) || rows.length >= 2000)) throw failure('PROJECT_LIST_LIMIT', 'Project listing is incomplete; repeated cursor or more than 2000 projects.');
      cursors.add(cursor);
    } while (cursor);
    return rows;
  }
  async function list() {
    const inventory = await discoverProjects(config.id, projects, request);
    const rows = inventory.projects;
    const result = [];
    for (const project of rows) {
      if (!project.roots?.length) {
        result.push({projectId:project.id,name:project.name,...identity,cwd:null,isGitRepository:null,available:false,
          error:diagnostic(failure('PROJECT_ROOT_REQUIRED','Project has no registered working directory.'))});
      }
      for (const root of project.roots || []) {
        const row = {projectId: project.id, nativeProjectId:project.nativeProjectId, source:project.source,
          name: project.name, ...identity, cwd: root.path, isGitRepository: null};
        try { row.cwd = await directory(root.path); row.available = true; }
        catch (error) { row.available = false; row.error = diagnostic(error); }
        if (row.available) {
          try { row.isGitRepository = await git(row.cwd); }
          catch(error) {error.stage??='git_status';row.gitStatusError=diagnostic(error);}
        }
        result.push(row);
      }
    }
    return {...identity, connected: true, projects: result, complete:inventory.complete, discoveryErrors:inventory.errors};
  }
  async function registerProject(name, requestedCwd, mutateRequest = request) {
    const cwd = await directory(requestedCwd);
    if (typeof name !== 'string' || !name.trim() || name.length > 256) throw failure('INVALID_ARGUMENT', 'Project name is required.');
    let existing;
    for(const project of await projects()) {
      for(const root of project.roots||[]) if(await canonical(root.path)===cwd)existing=project;
    }
    if (existing) return {...identity, project: existing, created: false};
    const result = await mutateRequest('project/create', {idempotencyKey: 'remodex-' + hash([config.id, cwd]), name, roots: [{path: cwd}]});
    if (!result?.project?.id) throw failure('PROTOCOL_ERROR', 'Project registration did not return an ID.');
    const returned = await Promise.all((result.project.roots||[]).map(root=>canonical(root.path)));
    if(returned.length!==1 || returned[0]!==cwd)throw failure('PROJECT_DIRECTORY_MISMATCH','Registered project differs from the explicitly selected directory; no thread was created.');
    return {...identity, project: result.project, created: true};
  }
  async function projectLocation(args) {
    const inventory = await discoverProjects(config.id, projects, request);
    const project = inventory.projects.find(row => row.id === args.projectId ||
      row.roots.some(root=>directoryId(config.id,root.path)===args.projectId));
    if (!project) throw Object.assign(failure(inventory.complete?'PROJECT_NOT_FOUND':'PROJECT_DISCOVERY_INCOMPLETE',
      'Selected project was not found in the host inventory. Call list_projects; no fallback was made.'),{data:{discoveryErrors:inventory.errors}});
    const roots = project.roots.map(root => root.path);
    if (!args.cwd && roots.length !== 1) throw failure('PROJECT_ROOT_REQUIRED', 'Project has multiple roots; choose an explicit cwd from list_projects.');
    const cwd = await directory(args.cwd || roots[0]);
    const selectedRoots = await Promise.all(roots.map(root => fs.promises.realpath(root)));
    if (!selectedRoots.some(root => within(root, cwd))) throw failure('PROJECT_DIRECTORY_MISMATCH', 'cwd is not inside the selected project.');
    return {cwd,project};
  }
  const entry = threadId => ({url: `codex://threads/${encodeURIComponent(threadId)}`, openOnHostId: config.id,
    label: `${config.name || config.id} · ${threadId}`, requiresTargetHostClient: true});
  async function metadata(threadId) {
    const result = await request('thread/read', {threadId, includeTurns: false});
    if (!result?.thread?.id || result.thread.id !== threadId) throw failure('PROTOCOL_ERROR', 'Codex returned a different or missing thread.');
    await directory(result.thread.cwd);
    return result.thread;
  }
  async function context(threadId) {
    const thread = await metadata(threadId);
    if (!thread.model) throw failure('MODEL_CONTEXT_UNAVAILABLE', 'Cannot read the selected model; pass the user’s explicit model, never choose a fallback.');
    return {model: thread.model, modelProvider: thread.modelProvider, reasoningEffort: thread.reasoningEffort};
  }
  async function status(threadId) {
    const thread = await metadata(threadId);
    let turns, warmupError;
    try { turns = await request('thread/turns/list', {threadId, limit: 1, sortDirection: 'desc', itemsView: 'notLoaded'}); }
    catch (error) {
      // Codex's explicit pre-first-message state is distinct from a failed read.
      if (error.cause?.code === -32600 && /not materialized yet.*before first user message/.test(error.message)) turns = {data: []};
      else if (error.code === 'CLIENT_UNSUPPORTED' && acknowledgedStart(threadId)) { turns = {data: []}; warmupError = diagnostic(error); }
      else throw error;
    }
    if (!Array.isArray(turns?.data)) throw failure('PROTOCOL_ERROR', 'Missing Codex turn status page.');
    const latest = turns.data[0];
    const active = thread.status?.type === 'active';
    // In Codex 0.172 an acknowledged new turn can briefly precede its native
    // history backend. An owned receipt proves acceptance, not execution success.
    const acknowledged = !latest && acknowledgedStart(threadId);
    const state = thread.status?.type === 'systemError' ? 'failed' : active || latest?.status === 'inProgress' ? 'running'
      : latest?.status === 'failed' ? 'failed' : latest?.status === 'interrupted' ? 'stopped'
      : latest?.status === 'completed' ? 'completed' : latest ? 'unknown' : acknowledged ? 'starting' : 'not_started';
    return {...identity, threadId, cwd: thread.cwd, model: thread.model, state, started: active || Boolean(latest || acknowledged),
      turnId: latest?.id ?? acknowledged?.turnId ?? null, error: latest?.error ?? null,
      ...(warmupError ? {statusReadError:warmupError} : {}), activeFlags: thread.status?.activeFlags || [], entry: entry(threadId)};
  }
  function acknowledgedStart(threadId) {
    if (!fs.existsSync(recordsDir)) return null;
    const records = fs.readdirSync(recordsDir).filter(n=>n.endsWith('.json')).map(n=>JSON.parse(fs.readFileSync(path.join(recordsDir,n),'utf8')));
    return records.filter(r=>r.threadId===threadId && r.started && r.turnId && Date.now()-Date.parse(r.updatedAt)<30000)
      .sort((a,b)=>Date.parse(b.updatedAt)-Date.parse(a.updatedAt))[0] || null;
  }
  function recordPath(id) {
    if (!/^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/i.test(id || ''))
      throw failure('INVALID_REQUEST_ID', 'requestId must be a UUID reused for retries of the same action.');
    return path.join(recordsDir, id + '.json');
  }
  function readRecord(id) {
    try { return JSON.parse(fs.readFileSync(recordPath(id), 'utf8')); }
    catch (error) { if (error.code === 'ENOENT') return null; throw error; }
  }
  async function operation(id) {
    const record = readRecord(id);
    if (!record) throw failure('OPERATION_NOT_FOUND', 'No receipt exists for this request on the selected host.');
    const {signature, ...result} = record;
    if (result.state === 'pending' && !pending.has(id)) result.state = 'outcome_unknown';
    if (result.threadId) {
      try { result.threadStatus = await status(result.threadId); }
      catch (error) { result.statusReadError = diagnostic(error); }
    }
    return result;
  }
  async function mutate(action, args, modelContext) {
    const file = recordPath(args.requestId);
    const signature = hash({action, args}); // Not inherited context: retries must not change their model snapshot.
    const previous = readRecord(args.requestId);
    if (previous) {
      if (previous.signature !== signature) throw failure('REQUEST_ID_CONFLICT', 'This requestId was already used with different arguments.');
      return operation(args.requestId); // Never replay an ambiguous mutation.
    }
    fs.mkdirSync(recordsDir, {recursive: true, mode: 0o700});
    if (fs.readdirSync(recordsDir).filter(n => n.endsWith('.json')).length >= 2048)
      throw failure('RECEIPTS_FULL', 'Operation retention is full; archive reviewed receipts before new actions.');
    // The reservation is never deleted automatically: a crashed creator cannot be retried as a new action.
    let lock;
    try { lock = fs.openSync(file + '.reserved', 'wx', 0o600); fs.closeSync(lock); }
    catch (error) {
      if (error.code === 'EEXIST') throw failure('OPERATION_RESERVED', 'Another process reserved this request. Query its status; do not use a new id.', error);
      throw error;
    }
    const record = {...identity, requestId: args.requestId, action, signature, state: 'pending', stage: 'validate',
      startedAt: new Date().toISOString(), threadId: null, turnId: null, started: false};
    pending.set(args.requestId, true);
    let mutating = false;
    function save(stage) { record.stage = stage; record.updatedAt = new Date().toISOString(); atomic(file, record); }
    async function mutation(method, params) { save(method); mutating = true; const result = await request(method, params); mutating = false; return result; }
    try {
      save('validate');
      if (action !== 'send_message_to_thread') {
        const location = await projectLocation(args);
        record.cwd = location.cwd;
        record.requestedProjectId = args.projectId;
        record.projectId = location.project.nativeProjectId;
        if (!modelContext?.model) throw failure('MODEL_CONTEXT_REQUIRED', 'Provide sourceHostId/sourceThreadId or an explicitly selected model.');
        record.model = modelContext.model;
        let source;
        if (action === 'fork_thread') {
          if (args.confirmInheritHistory !== true) throw failure('FORK_REQUIRES_EXPLICIT_REQUEST', 'Use fork only when the user explicitly asks to inherit history.');
          source = await metadata(args.sourceThreadId);
          const sourceCwd = await canonical(source.cwd);
          if ((source.projectId??null) !== record.projectId ||
              !(await Promise.all(location.project.roots.map(root=>canonical(root.path)))).some(root=>within(root,sourceCwd)))
            throw failure('CROSS_PROJECT_FORK_UNSUPPORTED', 'Fork must keep the source project; independent projects use create_thread.');
        } else if (!record.projectId) {
          const registered = await registerProject(location.project.name, location.project.roots[0].path, mutation);
          record.projectId = registered.project.id;
        }
        const params = {cwd: record.cwd, projectId: record.projectId, model: record.model,
          allowProviderModelFallback: false, ephemeral: false, environments: [], historyMode: 'paginated'};
        if (modelContext.modelProvider) params.modelProvider = modelContext.modelProvider;
        const forkParams = {cwd: record.cwd, model: record.model, ...(params.modelProvider ? {modelProvider:params.modelProvider} : {}),
          ephemeral:false, threadId:source?.id, excludeTurns:true};
        const created = await mutation(action === 'fork_thread' ? 'thread/fork' : 'thread/start',
          action === 'fork_thread' ? forkParams : params);
        record.threadId = created.thread?.id;
        if (!record.threadId) { mutating=true; throw failure('PROTOCOL_ERROR', 'Create response omitted threadId; creation outcome is unknown.'); }
        record.entry = entry(record.threadId);
        save('verify_created');
        if (created.cwd !== record.cwd || created.thread.cwd !== record.cwd || created.model !== record.model ||
            (created.thread.projectId??null) !== record.projectId || (modelContext.modelProvider && created.modelProvider !== modelContext.modelProvider))
          throw failure('CREATED_LOCATION_OR_MODEL_MISMATCH', 'Created thread does not match the requested project, cwd or model; no task was sent.');
        if (action === 'create_thread' && (created.thread.forkedFromId || created.thread.parentThreadId || created.thread.turns?.length))
          throw failure('HISTORY_NOT_EMPTY', 'New thread unexpectedly inherited history; no task was sent.');
        await mutation('thread/name/set', {threadId: record.threadId, name: args.title});
        if (!args.prompt) { record.state = 'created'; save('complete'); return operation(args.requestId); }
      } else {
        const existing = await metadata(args.threadId);
        record.threadId = existing.id;
        record.cwd = existing.cwd;
        record.entry = entry(existing.id);
        record.model = args.model || existing.model;
        if (!record.model) throw failure('MODEL_CONTEXT_UNAVAILABLE', 'Cannot confirm the existing thread model.');
        const before = await status(existing.id);
        if (before.state === 'running' || before.state === 'unknown') throw failure('THREAD_BUSY', 'Thread is running or its status is unknown; no follow-up was sent.');
        const resumed = await mutation('thread/resume', {threadId: existing.id, excludeTurns: true});
        if (resumed.cwd !== record.cwd || (!args.model && resumed.model !== record.model))
          throw failure('RESUME_SETTINGS_MISMATCH', 'Resume changed the working directory or selected model; no message was sent.');
      }
      await directory(record.cwd); // Recheck before executing; never create directories implicitly.
      const result = await mutation('turn/start', {threadId: record.threadId, model: record.model,
        ...(modelContext?.reasoningEffort != null ? {effort: modelContext.reasoningEffort} : {}),
        clientUserMessageId: args.requestId, input: [{type: 'text', text: args.prompt, text_elements: []}]});
      if (!result?.turn?.id) { mutating = true; throw failure('PROTOCOL_ERROR', 'Turn start response omitted its id.'); }
      record.turnId = result.turn.id;
      record.started = true;
      record.state = result.turn.status === 'failed' ? 'failed' : 'started';
      record.turnError = result.turn.error ?? null;
      save('complete');
      return operation(args.requestId);
    } catch (error) {
      error.stage ??= record.stage;
      record.state = mutating && error.code !== 'CODEX_REJECTED' && error.code !== 'CLIENT_UNSUPPORTED' ? 'outcome_unknown' : 'failed';
      record.error = diagnostic(error);
      try { save(record.stage); } catch (secondary) { (error.suppressed ??= []).push(secondary); error.data = {requestId: args.requestId, threadId: record.threadId}; throw error; }
      return operation(args.requestId);
    } finally { pending.delete(args.requestId); }
  }
  async function stop(args) {
    const before = await status(args.threadId);
    if (before.state !== 'running') return {...before, stopRequested: false};
    if (!before.turnId) throw failure('TURN_NOT_READY', 'Active turn id is not available yet. Query status again.');
    if (args.turnId && args.turnId !== before.turnId) throw failure('TURN_CHANGED', 'The current turn differs from the one selected for stopping.');
    await request('turn/interrupt', {threadId: args.threadId, turnId: before.turnId});
    return {...identity, threadId: args.threadId, turnId: before.turnId, state: 'stop_requested',
      stopRequested: true, filesReverted: false, entry: entry(args.threadId)};
  }
  return {identity, list, context, status, mutate, operation, stop, registerProject};
}

module.exports = {createSessionHost, atomic};
