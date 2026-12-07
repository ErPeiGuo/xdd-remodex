const test=require('node:test');
const assert=require('node:assert/strict');
const fs=require('node:fs');
const os=require('node:os');
const path=require('node:path');
const {randomUUID}=require('node:crypto');
const {PassThrough}=require('node:stream');
const {createSessionHost}=require('../src/ai-session-host');
const {createRouter,serveMcp}=require('../src/ai-session-server');
const {TOOLS}=require('../src/ai-session-tools');
const {failure}=require('../src/ai-session-rpc');

function fixture(t,override){
  const root=fs.mkdtempSync(path.join(os.tmpdir(),'remodex-ai-tools-'));
  t.after(()=>fs.rmSync(root,{recursive:true,force:true}));
  const cwd=path.join(root,'mywidget-android');fs.mkdirSync(cwd);
  const calls=[],threads=new Map();let count=0;
  const config={id:'xdd-server',name:'XDD Server',allowedRoots:[cwd],stateDir:path.join(root,'state')};
  async function request(method,p){
    calls.push({method,params:structuredClone(p)});
    const overridden=await override?.(method,p);if(overridden!==undefined)return overridden;
    if(method==='project/list')return {data:[{id:'mywidget',name:'MyWidget',roots:[{path:cwd}]}],nextCursor:null};
    if(method==='thread/list')return {data:[],nextCursor:null};
    if(method==='thread/start'||method==='thread/fork'){
      const id=`task-${++count}`,thread={id,projectId:p.projectId??threads.get(p.threadId)?.projectId??'mywidget',cwd:p.cwd,model:p.model,modelProvider:p.modelProvider||'openai',status:{type:'idle'},turns:[],forkedFromId:method==='thread/fork'?p.threadId:null};
      threads.set(id,thread);
      return {thread,cwd:p.cwd,model:p.model,modelProvider:thread.modelProvider};
    }
    if(method==='thread/name/set'){threads.get(p.threadId).name=p.name;return {};}
    if(method==='thread/read')return {thread:threads.get(p.threadId)};
    if(method==='thread/resume'){const thread=threads.get(p.threadId);return {thread,cwd:thread.cwd,model:thread.model};}
    if(method==='thread/turns/list')return {data:threads.get(p.threadId).turns.slice(-1).reverse()};
    if(method==='turn/start'){
      const thread=threads.get(p.threadId),turn={id:'turn-'+randomUUID(),status:'inProgress'};
      thread.turns.push(turn);thread.status={type:'active',activeFlags:[]};return {turn};
    }
    if(method==='turn/interrupt'){
      const thread=threads.get(p.threadId);assert.equal(thread.turns.at(-1).id,p.turnId);
      thread.turns.at(-1).status='interrupted';thread.status={type:'idle'};return {};
    }
    throw new Error('Unexpected '+method);
  }
  const host=createSessionHost(config,request);
  const args={hostId:config.id,projectId:'mywidget',requestId:randomUUID(),title:'独立开发',prompt:'仅执行本次任务'};
  return {root,cwd,calls,threads,config,host,args,request,context:{model:'gpt-6-astra',modelProvider:'openai',reasoningEffort:'high'}};
}

test('independent task uses exact existing host/project/cwd/model with only explicit prompt',async t=>{
  const f=fixture(t);
  const projects=await f.host.list();
  assert.equal(projects.projects[0].isGitRepository,false);
  const result=await f.host.mutate('create_thread',f.args,f.context);
  assert.equal(result.state,'started');assert.equal(result.hostId,'xdd-server');assert.equal(result.cwd,f.cwd);
  assert.equal(result.threadStatus.state,'running');assert.equal(result.entry.openOnHostId,'xdd-server');
  const start=f.calls.find(c=>c.method==='thread/start').params;
  assert.deepEqual(start,{cwd:f.cwd,projectId:'mywidget',model:'gpt-6-astra',modelProvider:'openai',allowProviderModelFallback:false,ephemeral:false,environments:[],historyMode:'paginated'});
  const turn=f.calls.find(c=>c.method==='turn/start').params;
  assert.deepEqual(turn.input,[{type:'text',text:f.args.prompt,text_elements:[]}]);assert.equal(turn.effort,'high');
  assert(!f.calls.some(c=>/fork|worktree|revert/.test(c.method)));
  assert.equal(fs.readdirSync(f.cwd).length,0);
});

test('invalid project/directory/model never falls back to a new local thread',async t=>{
  const f=fixture(t);
  for(const args of [{...f.args,projectId:'missing'},{...f.args,cwd:path.join(f.root,'missing')},{...f.args,cwd:f.root}]){
    const r=await f.host.mutate('create_thread',{...args,requestId:randomUUID()},f.context);
    assert.equal(r.state,'failed');assert.equal(r.started,false);
  }
  assert.equal((await f.host.mutate('create_thread',{...f.args,requestId:randomUUID()},null)).error.code,'MODEL_CONTEXT_REQUIRED');
  assert(!f.calls.some(c=>c.method==='thread/start'));
});

test('symlink escape rejected, missing configured root has diagnostic',async t=>{
  const f=fixture(t);fs.symlinkSync(f.root,path.join(f.cwd,'escape'));
  const r=await f.host.mutate('create_thread',{...f.args,cwd:path.join(f.cwd,'escape')},f.context);
  assert.equal(r.error.code,'PERMISSION_DENIED');assert(!f.calls.some(c=>c.method==='thread/start'));
});

test('mismatched actual location or model preserves partial thread id and never sends task',async t=>{
  const f=fixture(t,(method,p)=>method==='thread/start'?{thread:{id:'partial',cwd:'/wrong',projectId:'mywidget',turns:[]},cwd:'/wrong',model:p.model,modelProvider:'openai'}:undefined);
  const result=await f.host.mutate('create_thread',f.args,f.context);
  assert.equal(result.state,'failed');assert.equal(result.threadId,'partial');assert.equal(result.error.stage,'verify_created');
  assert.equal(result.error.code,'CREATED_LOCATION_OR_MODEL_MISMATCH');assert(!f.calls.some(c=>c.method==='turn/start'));
});

test('ambiguous startup is persisted; retry and worker restart never send twice',async t=>{
  const f=fixture(t,method=>{if(method==='turn/start')throw Object.assign(failure('RPC_TIMEOUT','test timeout'),{stage:'turn/start'});});
  const first=await f.host.mutate('create_thread',f.args,f.context);
  assert.equal(first.state,'outcome_unknown');assert.equal(first.started,false);assert(first.threadId);
  const replacement=createSessionHost(f.config,f.request);
  const again=await replacement.mutate('create_thread',f.args,{model:'different'});
  assert.equal(again.state,'outcome_unknown');assert.equal(again.model,f.context.model);
  assert.equal(f.calls.filter(c=>c.method==='turn/start').length,1);
  await assert.rejects(replacement.mutate('create_thread',{...f.args,prompt:'changed'},f.context),e=>e.code==='REQUEST_ID_CONFLICT');
});

test('explicit native refusal keeps original cause, code, stage and suppressions',async t=>{
  const cause=Object.assign(new TypeError('native model policy refusal'),{code:-32600,data:{type:'modelAccessDenied'}});
  cause.suppressed=[Object.assign(new Error('cleanup failed'),{code:'EIO'})];
  const f=fixture(t,method=>{if(method==='turn/start')throw failure('CODEX_REJECTED',cause.message,cause);});
  const result=await f.host.mutate('create_thread',f.args,f.context);
  assert.equal(result.state,'failed');assert.equal(result.error.stage,'turn/start');
  assert.equal(result.error.cause.code,-32600);assert.equal(result.error.cause.type,'TypeError');
  assert.equal(result.error.cause.data.type,'modelAccessDenied');assert.equal(result.error.cause.suppressed[0].code,'EIO');assert(result.error.cause.stack);
});

test('idempotent concurrent call creates one thread',async t=>{
  const f=fixture(t);
  const results=await Promise.all([f.host.mutate('create_thread',f.args,f.context),f.host.mutate('create_thread',f.args,f.context)]);
  assert.equal(f.calls.filter(c=>c.method==='thread/start').length,1);
  assert(results.some(r=>r.state==='started'));
});

test('native history warmup after an acknowledged start is not misreported as never started',async t=>{
  let warming=false;
  const f=fixture(t,(method,p)=>{
    if(!warming)return;
    if(method==='thread/turns/list')throw failure('CLIENT_UNSUPPORTED','list_turns is not supported yet',Object.assign(new Error('list_turns is not supported yet'),{code:-32601}));
    if(method==='thread/read')return {thread:{...f.threads.get(p.threadId),status:{type:'idle'}}};
  });
  const created=await f.host.mutate('create_thread',f.args,f.context);warming=true;
  const status=await f.host.status(created.threadId);
  assert.equal(status.state,'starting');assert.equal(status.started,true);assert.equal(status.turnId,created.turnId);
  assert.equal(status.statusReadError.cause.code,-32601);
  const file=path.join(f.config.stateDir,'operations',f.args.requestId+'.json'),record=JSON.parse(fs.readFileSync(file));
  record.updatedAt=new Date(Date.now()-60000).toISOString();fs.writeFileSync(file,JSON.stringify(record));
  await assert.rejects(f.host.status(created.threadId),e=>e.code==='CLIENT_UNSUPPORTED');
});

test('stop uses exact active turn, no delete/revert; follow-up preserves selected model',async t=>{
  const f=fixture(t),created=await f.host.mutate('create_thread',f.args,f.context);
  fs.writeFileSync(path.join(f.cwd,'work.txt'),'keep this change');
  await assert.rejects(f.host.stop({threadId:created.threadId,turnId:'older'}),e=>e.code==='TURN_CHANGED');
  assert.equal((await f.host.stop({threadId:created.threadId})).state,'stop_requested');
  assert.equal((await f.host.status(created.threadId)).state,'stopped');
  assert.equal(fs.readFileSync(path.join(f.cwd,'work.txt'),'utf8'),'keep this change');
  const sent=await f.host.mutate('send_message_to_thread',{hostId:'xdd-server',threadId:created.threadId,prompt:'继续',requestId:randomUUID()});
  assert.equal(sent.state,'started');assert.equal(sent.model,f.context.model);
  const rejected=await f.host.mutate('send_message_to_thread',{hostId:'xdd-server',threadId:created.threadId,prompt:'不要乱排队',requestId:randomUUID()});
  assert.equal(rejected.error.code,'THREAD_BUSY');
  assert(!f.calls.some(c=>/delete|revert|archive/.test(c.method)));
});

test('fork is separate, explicit and never used by create',async t=>{
  const f=fixture(t),first=await f.host.mutate('create_thread',f.args,f.context);
  const args={...f.args,requestId:randomUUID(),sourceThreadId:first.threadId,prompt:undefined};
  assert.equal((await f.host.mutate('fork_thread',args,f.context)).error.code,'FORK_REQUIRES_EXPLICIT_REQUEST');
  const result=await f.host.mutate('fork_thread',{...args,requestId:randomUUID(),confirmInheritHistory:true},f.context);
  assert.equal(result.state,'created');assert.equal(result.started,false);
  assert.equal(f.calls.filter(c=>c.method==='thread/fork').length,1);
});

test('router exposes offline hosts, inherits only source settings, refuses unknown host',async()=>{
  const calls=[];
  const router=createRouter({hosts:[{id:'remote'},{id:'offline'}]}, {env:{},hostFactory:h=>({
    async call(name,args){calls.push([h.id,name,args]);if(h.id==='offline')throw failure('HOST_DISCONNECTED','not connected');
      return name==='context'?{model:'selected'}:{hostId:h.id,projects:[{projectId:'p',cwd:'/remote/project'}]};},
    async mutate(name,args,context){calls.push([h.id,name,args,context]);return {hostId:h.id,state:'started'};},close(){}})});
  const listed=await router.call('list_projects',{});assert.equal(listed.hosts[1].error.code,'HOST_DISCONNECTED');
  const args={hostId:'remote',projectId:'p',title:'new',prompt:'task',requestId:randomUUID(),sourceHostId:'remote',sourceThreadId:'source'};
  await router.call('create_thread',args);assert.deepEqual(calls.at(-1)[3],{model:'selected'});
  await assert.rejects(router.call('create_thread',{...args,hostId:'missing'}),e=>e.code==='HOST_NOT_CONFIGURED');
  await assert.rejects(router.call('create_thread',{...args,sourceThreadId:undefined}),e=>e.code==='INVALID_ARGUMENT');
  await assert.rejects(router.call('create_thread',{hostId:'remote',projectId:'p',title:'new',prompt:'task',requestId:randomUUID()}),e=>e.code==='MODEL_CONTEXT_REQUIRED');
});

test('MCP discovery always provides the complete dependent tool set and structured failures',async()=>{
  const input=new PassThrough(),output=new PassThrough();let text='';output.on('data',b=>text+=b);
  serveMcp({call:async()=>{throw failure('CLIENT_UNSUPPORTED','project/list is unavailable in this version');},close(){}},input,output);
  const send=(id,method,params)=>input.write(JSON.stringify({jsonrpc:'2.0',id,method,params})+'\n');
  send(1,'initialize',{protocolVersion:'2025-11-25'});send(2,'tools/list',{});
  send(3,'tools/call',{name:'list_projects',arguments:{}});
  await new Promise(r=>setTimeout(r,20));input.end();
  const messages=text.trim().split('\n').map(JSON.parse);
  assert.deepEqual(messages.find(m=>m.id===2).result.tools.map(t=>t.name),TOOLS.map(t=>t.name));
  assert.equal(messages.find(m=>m.id===3).result.isError,true);
  assert.equal(messages.find(m=>m.id===3).result.structuredContent.error.code,'CLIENT_UNSUPPORTED');
});

test('service choices identify explicit current host, never pick first/local, and include disconnected hosts',async()=>{
  let catalog={hosts:[{id:'local',name:'本机'},{id:'remote',name:'开发服务器'},{id:'offline'}],activeHostId:'remote'};
  const router=createRouter(null,{readCatalog:()=>catalog,hostFactory:h=>({
    async call(){if(h.id==='offline')throw failure('HOST_DISCONNECTED','unreachable');return {hostId:h.id,systemHostname:'actual-'+h.id,connected:true};},close(){},
  })});
  const result=await router.call('list_hosts');
  assert.equal(result.currentHostId,'remote');assert.equal(result.hosts.length,3);
  assert.equal(result.hosts[0].current,false);assert.equal(result.hosts[1].current,true);
  assert.equal(result.hosts[2].error.code,'HOST_DISCONNECTED');
  delete catalog.activeHostId;
  const unset=await router.call('list_hosts');assert.equal(unset.currentHostId,null);assert.equal(unset.selectionRequired,true);
  catalog.activeHostId='removed';
  assert.equal((await router.call('list_hosts')).selectionError.code,'CURRENT_HOST_UNAVAILABLE');
  router.close();
});

test('catalog hot reload offers new services and never redirects an in-flight mutation',async()=>{
  let catalog={hosts:[{id:'a',address:'old'}],activeHostId:'a'};
  let complete,started;
  const running=new Promise(r=>started=r),closed=[];
  const router=createRouter(null,{readCatalog:()=>catalog,env:{},hostFactory:h=>({
    async call(){return {hostId:h.id,systemHostname:h.address,connected:true,projects:[]};},
    async mutate(){started();await new Promise(r=>complete=r);return {state:'started',hostId:h.id,address:h.address};},
    close(){closed.push(h.address);},
  })});
  const operation=router.call('create_thread',{hostId:'a',projectId:'p',title:'task',prompt:'task',model:'user-selected',requestId:randomUUID()});
  await running;
  catalog={hosts:[{id:'a',address:'new'},{id:'b',address:'second'}],activeHostId:'b'};
  const choices=await router.call('list_hosts');assert.equal(choices.hosts.length,2);assert.equal(choices.currentHostId,'b');
  assert(!closed.includes('old'),'must keep the executing connection alive');
  complete();assert.equal((await operation).address,'old');assert(closed.includes('old'));
  catalog={hosts:[{id:'b',address:'second'}]};
  await assert.rejects(router.call('get_thread_status',{hostId:'a',threadId:'task'}),e=>e.code==='HOST_NOT_CONFIGURED');
  router.close();
});


test('project inventory merges paged session directories, canonicalizes duplicates and stays read-only',async t=>{
  let nested,outside;
  const f=fixture(t,(method,p)=>{
    if(method==='thread/list')return p.archived?{data:[],nextCursor:null}:p.cursor?
      {data:[{cwd:nested},{cwd:outside},{cwd:'/root/Documents/Codex/2026-11-30/new-chat'}],nextCursor:null}:
      {data:[{cwd:f.cwd},{cwd:nested},{cwd:path.join(f.root,'alias')}],nextCursor:'next'};
  });
  nested=path.join(f.cwd,'android');outside=path.join(f.root,'outside');
  fs.mkdirSync(nested);fs.mkdirSync(outside);fs.symlinkSync(nested,path.join(f.root,'alias'));
  const result=await f.host.list();
  assert.equal(result.complete,true);assert.equal(result.projects.length,3);
  const existing=result.projects.find(row=>row.cwd===f.cwd),discovered=result.projects.find(row=>row.cwd===nested);
  assert.equal(existing.nativeProjectId,'mywidget');assert.equal(existing.source,'registered');
  assert.equal(discovered.nativeProjectId,null);assert.equal(discovered.source,'session_directory');
  assert.match(discovered.projectId,/^directory:/);assert.equal(discovered.available,true);
  assert.equal(result.projects.find(row=>row.cwd===outside).error.code,'PERMISSION_DENIED');
  assert(!f.calls.some(c=>['project/create','thread/start','thread/read'].includes(c.method)));
});

test('creating in a discovered directory registers only the selected root, then starts blank history',async t=>{
  let registered=null;
  const f=fixture(t,(method,p)=>{
    if(method==='project/list')return {data:registered?[registered]:[],nextCursor:null};
    if(method==='thread/list')return {data:p.archived?[]:[{cwd:f.cwd}],nextCursor:null};
    if(method==='project/create') {registered={id:'new-native-project',name:p.name,roots:p.roots};return {project:registered};}
  });
  const [row]=(await f.host.list()).projects;
  assert.equal(registered,null);
  const result=await f.host.mutate('create_thread',{...f.args,projectId:row.projectId},f.context);
  assert.equal(result.state,'started');assert.equal(result.projectId,'new-native-project');
  assert.equal(result.requestedProjectId,row.projectId);
  const create=f.calls.find(c=>c.method==='project/create');assert.deepEqual(create.params.roots,[{path:f.cwd}]);
  assert.equal(f.calls.filter(c=>c.method==='project/create').length,1);
  assert.equal(f.calls.find(c=>c.method==='thread/start').params.projectId,'new-native-project');
  assert.deepEqual(f.calls.find(c=>c.method==='turn/start').params.input,[{type:'text',text:f.args.prompt,text_elements:[]}]);
  // A caller may retain the directory ID after registration; it must still resolve to the same root.
  const next=await f.host.mutate('create_thread',{...f.args,requestId:randomUUID(),projectId:row.projectId},f.context);
  assert.equal(next.state,'started');assert.equal(f.calls.filter(c=>c.method==='project/create').length,1);
});

test('partial discovery retains native results and the original metadata error instead of a fake complete list',async t=>{
  const f=fixture(t,method=>{
    if(method==='thread/list')throw failure('CODEX_REJECTED','fixture metadata denied',Object.assign(new Error('upstream denied'),{code:-32047}));
  });
  const result=await f.host.list();assert.equal(result.complete,false);assert.equal(result.projects.length,1);
  assert.equal(result.discoveryErrors[0].stage,'thread/list');assert.equal(result.discoveryErrors[0].cause.code,-32047);
  const missing=await f.host.mutate('create_thread',{...f.args,projectId:'directory:missing'},f.context);
  assert.equal(missing.state,'failed');assert.equal(missing.error.code,'PROJECT_DISCOVERY_INCOMPLETE');
  assert(!f.calls.some(c=>c.method==='thread/start'));
});

test('project registration rejection never creates or starts a thread in a fallback directory',async t=>{
  const f=fixture(t,(method,p)=>{
    if(method==='project/list')return {data:[],nextCursor:null};
    if(method==='thread/list')return {data:p.archived?[]:[{cwd:f.cwd}],nextCursor:null};
    if(method==='project/create')throw failure('CODEX_REJECTED','registration denied',Object.assign(new Error('policy'),{code:-32049}));
  });
  const [row]=(await f.host.list()).projects;
  const result=await f.host.mutate('create_thread',{...f.args,projectId:row.projectId},f.context);
  assert.equal(result.state,'failed');assert.equal(result.error.stage,'project/create');
  assert.equal(result.error.cause.code,-32049);assert(!f.calls.some(c=>c.method==='thread/start'));
});


test('Git status is locale-independent and optional; non-repositories remain valid project directories',async t=>{
  const f=fixture(t),oldLocale=process.env.LC_ALL,oldPath=process.env.PATH;
  t.after(()=>{if(oldLocale===undefined)delete process.env.LC_ALL;else process.env.LC_ALL=oldLocale;process.env.PATH=oldPath;});
  process.env.LC_ALL='zh_CN.UTF-8';
  let row=(await f.host.list()).projects[0];
  assert.equal(row.available,true);assert.equal(row.isGitRepository,false);assert.equal(row.gitStatusError,undefined);
  process.env.PATH=f.root;
  row=(await f.host.list()).projects[0];
  assert.equal(row.available,true);assert.equal(row.isGitRepository,null);
  assert.equal(row.gitStatusError.stage,'git_status');assert.equal(row.gitStatusError.cause.code,'ENOENT');
});
