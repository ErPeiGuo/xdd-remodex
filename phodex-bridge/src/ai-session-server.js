const fs = require('node:fs');
const path = require('node:path');
const {spawn} = require('node:child_process');
const {CodexControlClient, failure, diagnostic} = require('./ai-session-rpc');
const {createSessionHost} = require('./ai-session-host');
const {TOOLS, validate} = require('./ai-session-tools');
const {mergePhoneCatalog} = require('./ai-session-catalog');

// Shell quoting is only for the SSH remote command. No tool-supplied strings enter it.
const quote = value => "'" + value.replace(/'/g, "'\\''") + "'";
const readConfig = file => JSON.parse(fs.readFileSync(file, 'utf8'));

function localHost(file, expectedId) {
  const config = readConfig(file);
  if (config.id !== expectedId) throw failure('HOST_ID_MISMATCH', 'The configured worker identity does not match the selected host.');
  const client = new CodexControlClient(config.endpoint);
  const api = createSessionHost(config, (method, params) => client.request(method, params));
  return {async call(method, args) {
    if (method === 'hello') return {version: 1, ...api.identity};
    if (method === 'health') { await client.connect(); return {...api.identity, connected:true}; }
    if (method === 'context') return api.context(args.threadId);
    validate(method, args);
    if (args.hostId && args.hostId !== expectedId) throw failure('HOST_ID_MISMATCH', 'Wrong host for this request.');
    if (method === 'list_projects') return api.list();
    if (method === 'get_thread_status') return api.status(args.threadId);
    if (method === 'get_operation_status') return api.operation(args.requestId);
    if (method === 'stop_thread') return api.stop(args);
    throw failure('INVALID_ARGUMENT', 'Mutations require a validated model context.');
  }, mutate(method, args, context) {
    validate(method, args);
    if (args.hostId !== expectedId) throw failure('HOST_ID_MISMATCH','Wrong host for mutation.');
    return api.mutate(method, args, context);
  }, registerProject:api.registerProject, close() {client.close();}};
}

function lines(input, onMessage, onFailure) {
  let buffer = '';
  input.setEncoding('utf8');
  input.on('data', text => {
    buffer += text;
    let end;
    while ((end = buffer.indexOf('\n')) >= 0) {
      const line = buffer.slice(0, end); buffer = buffer.slice(end + 1);
      if (!line.trim()) continue;
      try {
        if (Buffer.byteLength(line) > 1024 * 1024) throw failure('MESSAGE_TOO_LARGE', 'RPC message exceeds 1 MiB.');
        onMessage(JSON.parse(line));
      } catch (error) { onFailure(error); }
    }
    if (Buffer.byteLength(buffer) > 1024 * 1024) { buffer = ''; onFailure(failure('MESSAGE_TOO_LARGE', 'RPC frame exceeds 1 MiB.')); }
  });
}

class RemoteHost {
  constructor(config, spawnImpl = spawn) { this.config = config; this.spawn = spawnImpl; this.pending = new Map(); this.id = 0; }
  async connect() {
    if (this.ready) return this.ready;
    this.ready = this.open().catch(error => { this.ready = null; throw error; });
    return this.ready;
  }
  async open() {
    const c = this.config;
    if (!/^[\w.@:-]+$/.test(c.sshTarget || '') || c.sshTarget.startsWith('-') ||
        ![c.nodePath,c.remoteScript,c.hostConfig].every(v => typeof v === 'string' && path.posix.isAbsolute(v)))
      throw failure('CONFIG_INVALID', 'SSH host needs sshTarget and absolute nodePath, remoteScript, hostConfig.');
    const command = [c.nodePath, c.remoteScript, '--host', c.hostConfig, '--expected-host', c.id].map(quote).join(' ');
    if(c.sshConfig && !path.isAbsolute(c.sshConfig))throw failure('CONFIG_INVALID','sshConfig must be an absolute path.');
    const child = this.child = this.spawn('ssh', [...(c.sshConfig?['-F',c.sshConfig]:[]),'-T','-o','BatchMode=yes','-o','StrictHostKeyChecking=yes',
      '-o','ConnectTimeout=8','-o','ServerAliveInterval=15','-o','ServerAliveCountMax=2',c.sshTarget,command], {stdio: ['pipe','pipe','pipe']});
    let stderr = '', truncated = false;
    child.stderr.on('data', d => { stderr += d; if (stderr.length > 16384) { stderr = stderr.slice(-16384); truncated = true; } });
    const failAll = error => { if(this.child!==child)return; this.ready = null; for (const p of this.pending.values()) p.reject(error); this.pending.clear(); };
    child.on('error', error => failAll(failure('HOST_DISCONNECTED','Cannot launch configured SSH transport.',error)));
    child.on('close', (code, signal) => failAll(Object.assign(failure('HOST_DISCONNECTED','Remote host worker disconnected.'),
      {data: {exitCode:code, signal, stderr, truncated}})));
    lines(child.stdout, message => {
      if(this.child!==child)return;
      const p = this.pending.get(message.id); if (!p) return;
      this.pending.delete(message.id);
      if (message.error) p.reject(Object.assign(failure(message.error.code, message.error.message), {data: message.error}));
      else p.resolve(message.result);
    }, error => {failAll(failure('PROTOCOL_ERROR','Invalid remote worker response.',error)); child.kill();});
    const hello = await this.raw('hello', {});
    if (hello.version !== 1 || hello.hostId !== c.id) {
      child.kill(); throw failure('HOST_ID_MISMATCH','Connected worker identity/version differs from configuration.');
    }
  }
  raw(method, args, context) {
    return new Promise((resolve,reject) => {
      const id = ++this.id;
      const timer = setTimeout(() => {this.pending.delete(id); reject(failure('HOST_TIMEOUT','Remote request timed out. Query its operation receipt before retrying.'));},90000);
      this.pending.set(id, {resolve: value => {clearTimeout(timer);resolve(value);}, reject:error=>{clearTimeout(timer);reject(error);}});
      this.child.stdin.write(JSON.stringify({id,method,args,context})+'\n', error => {
        if(error) { const p=this.pending.get(id);this.pending.delete(id);p?.reject(error); }
      });
    });
  }
  async call(method,args) { await this.connect(); return this.raw(method,args); }
  async mutate(method,args,context) { await this.connect(); return this.raw(method,args,context); }
  close() {this.child?.stdin.end();}
}

function createRouter(config, {hostFactory, env = process.env, readCatalog = () => config} = {}) {
  const clients = new Map();
  let liveKeys = new Set();
  let closed = false;
  const factory = hostFactory || (host => host.transport === 'ssh' ? new RemoteHost(host)
    : host.transport === 'local' ? localHost(host.hostConfig,host.id)
      : host.transport === 'unconfigured' ? (()=>{throw failure('HOST_ROUTE_REQUIRED',
        'This device is paired in the phone, but has no authorized AI execution route. Configure its SSH worker and bridgeDeviceId; pairing secrets are never exported.');})()
      : (()=>{throw failure('CONFIG_INVALID','Unsupported host transport.');})());
  function reap() {
    for (const [key,entry] of clients) if (!entry.refs && (closed || !liveKeys.has(key))) {
      clients.delete(key);entry.client.close();
    }
  }
  return {async call(name,args={}) {
    validate(name,args);
    if(closed)throw failure('SERVICE_CLOSED','The service catalog connection is closed.');
    // Snapshot per operation: another caller changing selection cannot redirect an in-flight task.
    const catalog = mergePhoneCatalog(structuredClone(readCatalog()));
    if (!Array.isArray(catalog.hosts) || catalog.hosts.some(h=>!h || typeof h.id!=='string' || !h.id.trim()) ||
        new Set(catalog.hosts.map(h=>h.id)).size !== catalog.hosts.length)
      throw failure('CONFIG_INVALID','hosts must be a list of unique host IDs.');
    const keyOf=h=>JSON.stringify(h);
    liveKeys=new Set(catalog.hosts.map(keyOf));reap();
    const leased=new Set();
    function host(id) {
      const h=catalog.hosts.find(h=>h.id===id);
      if(!h)throw failure('HOST_NOT_CONFIGURED',`Host ${id} is not configured. No local fallback was attempted.`);
      const key=keyOf(h);
      if(!clients.has(key))clients.set(key,{client:factory(h),refs:0});
      const entry=clients.get(key);
      if(!leased.has(entry)){leased.add(entry);entry.refs++;}
      return entry.client;
    }
    try {
      if (name === 'list_projects' || name === 'list_hosts') {
        const selected = args.hostId ? catalog.hosts.filter(h=>h.id===args.hostId) : catalog.hosts;
        if (args.hostId && !selected.length) host(args.hostId);
        const hosts = await Promise.all(selected.map(async h => {
          const row={hostId:h.id,hostName:h.name||h.id,current:h.id===catalog.activeHostId,transport:h.transport,
            ...(h.paired?{paired:true,bridgeDeviceId:h.bridgeDeviceId}:{})};
          try {return {...await host(h.id).call(name==='list_hosts'?'health':name,{hostId:h.id}),...row};}
          catch(error) {return {...row,connected:false,projects:[],error:diagnostic(error)};}
        }));
        const selectedHost=catalog.hosts.find(h=>h.id===catalog.activeHostId);
        const selectionError=catalog.activeHostId && !selectedHost
          ? diagnostic(failure('CURRENT_HOST_UNAVAILABLE','The client-selected service is no longer in the authorized catalog.')) : catalog.selectionError??null;
        return {hosts,currentHostId:selectedHost?.id??null,selectionRequired:!selectedHost && (catalog.hosts.length>1 || Boolean(selectionError)),
          selectionError,catalogSource:catalog.catalogSource||'configured-service-catalog',
          selectionSource:catalog.selectionSource||(catalog.activeHostId?'explicit-selection':'not-provided'),
          ...(catalog.selectionUpdatedAt?{selectionUpdatedAt:catalog.selectionUpdatedAt}:{}),
          ...(name==='list_projects'?{projects:hosts.flatMap(h=>h.projects||[]),complete:hosts.every(h=>h.connected && h.complete!==false)}:{}),tools:TOOLS.map(t=>t.name)};
      }
      const target = host(args.hostId);
      if (['create_thread','fork_thread','send_message_to_thread'].includes(name)) {
        let context;
        if (args.model) context={model:args.model};
        else if (name !== 'send_message_to_thread') {
          const sourceId = args.sourceThreadId || env.CODEX_THREAD_ID;
          const sourceHost = args.sourceHostId || (name==='fork_thread' ? args.hostId : catalog.contextHostId);
          if (!sourceId || !sourceHost) throw failure('MODEL_CONTEXT_REQUIRED','Current model cannot be inferred safely. Provide sourceHostId/sourceThreadId or the user-selected model.');
          context=await host(sourceHost).call('context',{threadId:sourceId});
        }
        return await target.mutate(name,args,context);
      }
      return await target.call(name,args);
    } finally {for(const entry of leased)entry.refs--;reap();}
  },close() {closed=true;reap();}};
}

function serveMcp(router, input=process.stdin, output=process.stdout) {
  let initialized=false;
  const write=value=>output.write(JSON.stringify({jsonrpc:'2.0',...value})+'\n');
  lines(input,message=>{
    if (message.id == null) return; // Canceling an RPC is not authorization to interrupt the running development task.
    void (async()=>{
      if (message.method==='initialize') {
        initialized=true;
        return {protocolVersion:['2024-11-05','2025-03-26','2025-06-18','2025-11-25'].includes(message.params?.protocolVersion)
          ? message.params.protocolVersion : '2025-11-25',serverInfo:{name:'remodex-sessions',version:'1.0.0'},capabilities:{tools:{listChanged:false}},
          instructions:'Explicit user authorization is required to create tasks. Use list_hosts for current client-selected service and other authorized choices, then list_projects(hostId). Never infer the active service from the first entry or the local hostname. All dependent tools remain registered even if hosts disconnect. create_thread never inherits history; only fork_thread does. Never report a failed or outcome_unknown receipt as success. Entry links must be opened on their openOnHostId.'};
      }
      if(!initialized)throw failure('NOT_INITIALIZED','Initialize the MCP connection first.');
      if(message.method==='ping')return {};
      if(message.method==='tools/list')return {tools:TOOLS};
      if(message.method==='tools/call') {
        try {
          const result=await router.call(message.params?.name,message.params?.arguments||{});
          return {content:[{type:'text',text:JSON.stringify(result)}],structuredContent:result,
            isError:['failed','outcome_unknown'].includes(result.state) || result.threadStatus?.state==='failed'};
        } catch(error) {
          const result={error:diagnostic(error)};
          return {content:[{type:'text',text:JSON.stringify(result)}],structuredContent:result,isError:true};
        }
      }
      throw failure('METHOD_NOT_FOUND','Unsupported MCP method.');
    })().then(result=>write({id:message.id,result}),error=>write({id:message.id,error:{code:error.code==='METHOD_NOT_FOUND'?-32601:-32600,message:error.message,data:diagnostic(error)}}));
  },error=>write({id:null,error:{code:-32700,message:'Invalid RPC frame',data:diagnostic(error)}}));
  input.on('end',()=>router.close());
}

function serveHost(file, expectedId) {
  const api=localHost(file,expectedId);
  lines(process.stdin,message=>{
    void (async()=>{
      if(message.method==='hello') return api.call('hello',{});
      if(message.args?.hostId && message.args.hostId!==expectedId)throw failure('HOST_ID_MISMATCH','Wrong selected host.');
      if(['create_thread','fork_thread','send_message_to_thread'].includes(message.method))return api.mutate(message.method,message.args,message.context);
      return api.call(message.method,message.args);
    })().then(result=>process.stdout.write(JSON.stringify({id:message.id,result})+'\n'),error=>process.stdout.write(JSON.stringify({id:message.id,error:diagnostic(error)})+'\n'));
  },error=>{process.stderr.write(JSON.stringify(diagnostic(error))+'\n');process.exitCode=1;process.stdin.destroy();api.close();});
  process.stdin.on('end',()=>api.close());
}
module.exports={createRouter,serveMcp,serveHost,RemoteHost,localHost};
