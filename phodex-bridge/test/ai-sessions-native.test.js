// Opt-in contract test: isolated Codex home + fake localhost Responses provider.
// No real credentials, production threads, or target project writes.
const test=require('node:test');
const assert=require('node:assert/strict');
const fs=require('node:fs');
const path=require('node:path');
const os=require('node:os');
const http=require('node:http');
const net=require('node:net');
const {spawn}=require('node:child_process');
const {execFile}=require('node:child_process');
const {promisify}=require('node:util');
const execFileAsync=promisify(execFile);
const {randomUUID}=require('node:crypto');
const {createInterface}=require('node:readline');
const {CodexControlClient}=require('../src/ai-session-rpc');

test('native Codex + stdio MCP: project selection, empty new history, model, failure, stop and durable receipt',
  {skip:!process.env.REMODEX_NATIVE_CODEX,timeout:60000},async t=>{
  // sshd StrictModes rejects authorized_keys below world-writable /tmp.
  const root=fs.mkdtempSync(path.join(os.homedir(),'.remodex-native-tools-'));
  const cwd=path.join(root,'data/projects/xdd/mywidget/mywidget-android');fs.mkdirSync(cwd,{recursive:true});
  let runtime,adapter,control,hold=false,seen=0,daemonStarted=false;
  const requests=[],children=[],pending=new Map();let sequence=0;
  const api=http.createServer((req,res)=>{
    let body='';req.on('data',d=>body+=d);req.on('end',()=>{
      requests.push(JSON.parse(body));seen++;
      if(hold){req.socket.on('close',()=>res.destroy());return;}
      const id='resp_'+seen,item={id:'msg_'+seen,type:'message',role:'assistant',status:'completed',content:[{type:'output_text',text:'fixture reply',annotations:[]}]};
      res.writeHead(200,{'content-type':'text/event-stream'});
      for(const event of [{type:'response.created',response:{id,status:'in_progress'}},{type:'response.output_item.done',output_index:0,item},
        {type:'response.completed',response:{id,status:'completed',output:[item],usage:{input_tokens:1,output_tokens:1,total_tokens:2}}}])res.write(`event: ${event.type}\ndata: ${JSON.stringify(event)}\n\n`);
      res.end();
    });
  });
  t.after(async()=>{
    control?.close();for(const child of children)child.kill('SIGTERM');
    if(daemonStarted)await execFileAsync(process.env.REMODEX_NATIVE_CODEX,['app-server','daemon','stop'],{env:{...process.env,CODEX_HOME:root},timeout:15000});
    api.closeAllConnections();await new Promise(resolve=>api.close(resolve));
    await new Promise(r=>setTimeout(r,200));for(const child of children)if(child.exitCode===null)child.kill('SIGKILL');
    fs.rmSync(root,{recursive:true,force:true});
  });
  await new Promise(r=>api.listen(0,'127.0.0.1',r));
  fs.writeFileSync(path.join(root,'config.toml'),`model = "gpt-5.4"\nmodel_provider = "fixture"\napproval_policy = "never"\nsandbox_mode = "read-only"\n[model_providers.fixture]\nname = "Fixture"\nbase_url = "http://127.0.0.1:${api.address().port}/v1"\nwire_api = "responses"\nrequires_openai_auth = false\n`);
  const socket=path.join(root,'app-server-control/app-server-control.sock');
  let runtimeError='';
  daemonStarted=true;
  await execFileAsync(process.env.REMODEX_NATIVE_CODEX,['app-server','daemon','start'],{env:{...process.env,CODEX_HOME:root},timeout:20000});
  for(let i=0;i<200&&!fs.existsSync(socket);i++)await new Promise(r=>setTimeout(r,25));
  assert(fs.existsSync(socket),runtimeError);
  const endpoint=`ws+unix://${socket}:/`;
  control=new CodexControlClient(endpoint);
  const projectResult=await control.request('project/create',{idempotencyKey:randomUUID(),name:'MyWidget',roots:[{path:cwd}]});
  const projectId=projectResult.project.id;
  const source=(await control.request('thread/start',{projectId,cwd,model:'gpt-5.4',historyMode:'paginated',environments:[]})).thread.id;
  await control.request('turn/start',{threadId:source,input:[{type:'text',text:'PARENT_HISTORY_MUST_NOT_LEAK',text_elements:[]}]});
  await new Promise(r=>setTimeout(r,500));
  async function until(check){for(let i=0;i<300;i++){const value=await check();if(value)return value;await new Promise(r=>setTimeout(r,25));}throw new Error('condition timed out');}
  await until(async()=>{const page=await control.request('thread/turns/list',{threadId:source,limit:1,itemsView:'notLoaded'});return page.data[0]?.status==='completed';});
  const hostFile=path.join(root,'host.json'),clientFile=path.join(root,'client.json');
  fs.writeFileSync(hostFile,JSON.stringify({id:'xdd-server',name:'xdd-server',allowedRoots:[cwd],stateDir:path.join(root,'tool-state'),endpoint}));
  const binary=path.resolve(__dirname,'../bin/remodex-ai-tools.js');
  let host={id:'xdd-server',transport:'local',hostConfig:hostFile};
  if(process.env.REMODEX_NATIVE_SSHD){
    const key=path.join(root,'ssh-key');
    await execFileAsync('ssh-keygen',['-q','-t','ed25519','-N','','-f',key]);
    const allocation=net.createServer();await new Promise(r=>allocation.listen(0,'127.0.0.1',r));
    const port=allocation.address().port;await new Promise(r=>allocation.close(r));
    const sshdConfig=path.join(root,'sshd.conf'),sshConfig=path.join(root,'ssh.conf'),known=path.join(root,'known_hosts');
    const publicKey=fs.readFileSync(key+'.pub','utf8').trim();
    fs.writeFileSync(known,`[127.0.0.1]:${port} ${publicKey}\n`);
    fs.writeFileSync(sshdConfig,`ListenAddress 127.0.0.1\nPort ${port}\nHostKey ${key}\nPidFile ${root}/sshd.pid\nAuthorizedKeysFile ${key}.pub\nPermitRootLogin prohibit-password\nPasswordAuthentication no\nKbdInteractiveAuthentication no\nUsePAM no\nStrictModes yes\nAllowUsers ${os.userInfo().username}\n`);
    fs.writeFileSync(sshConfig,`Host fixture-remote\n HostName 127.0.0.1\n Port ${port}\n User ${os.userInfo().username}\n IdentityFile ${key}\n IdentitiesOnly yes\n UserKnownHostsFile ${known}\n`);
    const sshd=spawn(process.env.REMODEX_NATIVE_SSHD,['-D','-e','-f',sshdConfig],{stdio:['ignore','ignore','pipe']});children.push(sshd);
    sshd.stderr.on('data',d=>runtimeError+=d);
    await until(()=>new Promise(resolve=>{const connection=net.connect(port,'127.0.0.1');connection.on('connect',()=>{connection.destroy();resolve(true);});connection.on('error',()=>resolve(false));}));
    host={id:'xdd-server',transport:'ssh',sshTarget:'fixture-remote',sshConfig,nodePath:process.execPath,remoteScript:binary,hostConfig:hostFile};
  }
  fs.writeFileSync(clientFile,JSON.stringify({hosts:[host]}));
  function launch(){
    adapter=spawn(process.execPath,[binary,'--config',clientFile],{env:{...process.env,CODEX_THREAD_ID:''},stdio:['pipe','pipe','pipe']});children.push(adapter);
    adapter.stderr.on('data',d=>runtimeError+=d);
    createInterface({input:adapter.stdout}).on('line',line=>{
      const m=JSON.parse(line),p=pending.get(m.id);if(!p)return;pending.delete(m.id);m.error?p.reject(new Error(JSON.stringify(m.error))):p.resolve(m.result);
    });
  }
  function rpc(method,params){return new Promise((resolve,reject)=>{
    const id=++sequence,timer=setTimeout(()=>{pending.delete(id);reject(new Error(`MCP timeout ${method}: ${runtimeError}`));},20000);
    pending.set(id,{resolve:x=>{clearTimeout(timer);resolve(x);},reject:e=>{clearTimeout(timer);reject(e);}});
    adapter.stdin.write(JSON.stringify({jsonrpc:'2.0',id,method,params})+'\n');
  });}
  const tool=(name,args)=>rpc('tools/call',{name,arguments:args});
  launch();await rpc('initialize',{protocolVersion:'2025-11-25',clientInfo:{name:'test',version:'1'},capabilities:{}});
  assert((await rpc('tools/list',{})).tools.some(t=>t.name==='list_projects'));
  const listing=(await tool('list_projects',{})).structuredContent;
  assert.equal(listing.hosts[0].connected,true,JSON.stringify(listing)+'\n'+runtimeError);
  assert.equal(listing.projects[0].cwd,cwd);assert.equal(listing.projects[0].hostId,'xdd-server');
  const args={hostId:'xdd-server',projectId,title:'独立开发验收',prompt:'ONLY_THIS_NEW_TASK',sourceHostId:'xdd-server',sourceThreadId:source,requestId:randomUUID()};
  const created=(await tool('create_thread',args)).structuredContent;
  assert.equal(created.state,'started',JSON.stringify(created));assert.equal(created.model,'gpt-5.4');assert.equal(created.cwd,cwd);
  await until(async()=> (await tool('get_thread_status',{hostId:'xdd-server',threadId:created.threadId})).structuredContent.state==='completed');
  const thread=(await control.request('thread/read',{threadId:created.threadId,includeTurns:false})).thread;
  assert.equal(thread.forkedFromId,null);assert.equal(thread.projectId,projectId);assert.equal(thread.name,args.title);
  const items=await control.request('thread/items/list',{threadId:created.threadId,limit:100});
  assert.equal(items.data.filter(x=>x.item.type==='userMessage').length,1);
  assert(!JSON.stringify(items).includes('PARENT_HISTORY_MUST_NOT_LEAK'));
  assert(!JSON.stringify(requests.at(-1)).includes('PARENT_HISTORY_MUST_NOT_LEAK'));
  assert(JSON.stringify(requests.at(-1)).includes('ONLY_THIS_NEW_TASK'));
  const fork=(await tool('fork_thread',{hostId:'xdd-server',projectId,title:'显式分叉验收',sourceThreadId:created.threadId,
    confirmInheritHistory:true,requestId:randomUUID()})).structuredContent;
  assert.equal(fork.state,'created',JSON.stringify(fork));assert.equal(fork.started,false);
  assert.equal((await control.request('thread/read',{threadId:fork.threadId,includeTurns:false})).thread.forkedFromId,created.threadId);
  // Restart only the MCP adapter. The native task and receipt survive.
  adapter.stdin.end();await new Promise(r=>adapter.once('exit',r));
  launch();await rpc('initialize',{protocolVersion:'2025-11-25'});
  const replay=(await tool('create_thread',args)).structuredContent;assert.equal(replay.threadId,created.threadId);
  // A directory with chat history but no native project registration must be
  // discoverable without creating anything, then usable for a blank new task.
  const discoveredCwd=path.join(cwd,'existing-subproject');fs.mkdirSync(discoveredCwd);
  const legacy=(await control.request('thread/start',{cwd:discoveredCwd,model:'gpt-5.4',environments:[]})).thread.id;
  await control.request('turn/start',{threadId:legacy,input:[{type:'text',text:'DIRECTORY_HISTORY_MUST_NOT_LEAK',text_elements:[]}]});
  await new Promise(r=>setTimeout(r,500)); // Native pagination backend warms up after the acknowledged first turn.
  await until(async()=>{const page=await control.request('thread/turns/list',{threadId:legacy,limit:1,itemsView:'notLoaded'});return page.data[0]?.status==='completed';});
  const beforeProjects=(await control.request('project/list',{limit:100})).data.length;
  const discovered=(await tool('list_projects',{})).structuredContent.projects.find(row=>row.cwd===discoveredCwd);
  assert(discovered);assert.equal(discovered.nativeProjectId,null);assert.equal(discovered.source,'session_directory');
  assert.equal((await control.request('project/list',{limit:100})).data.length,beforeProjects);
  const fromDirectory=(await tool('create_thread',{...args,projectId:discovered.projectId,requestId:randomUUID(),prompt:'NEW_DIRECTORY_TASK_ONLY'})).structuredContent;
  assert.equal(fromDirectory.state,'started',JSON.stringify(fromDirectory));assert.equal(fromDirectory.cwd,discoveredCwd);
  assert(fromDirectory.projectId && !fromDirectory.projectId.startsWith('directory:'));
  await until(async()=> (await tool('get_thread_status',{hostId:'xdd-server',threadId:fromDirectory.threadId})).structuredContent.state==='completed');
  const directoryItems=await control.request('thread/items/list',{threadId:fromDirectory.threadId,limit:100});
  assert.equal(directoryItems.data.filter(x=>x.item.type==='userMessage').length,1);
  assert(!JSON.stringify(directoryItems).includes('DIRECTORY_HISTORY_MUST_NOT_LEAK'));
  hold=true;
  const beforeFollow=seen;
  const follow=(await tool('send_message_to_thread',{hostId:'xdd-server',threadId:created.threadId,prompt:'hold for interrupt',requestId:randomUUID()})).structuredContent;
  assert.equal(follow.state,'started',JSON.stringify(follow));
  await until(()=>seen>beforeFollow);
  adapter.stdin.end();await new Promise(r=>adapter.once('exit',r));
  launch();await rpc('initialize',{protocolVersion:'2025-11-25'});
  assert.equal((await tool('get_thread_status',{hostId:'xdd-server',threadId:created.threadId})).structuredContent.state,'running');
  fs.writeFileSync(path.join(cwd,'keep.txt'),'user change');
  const stopped=(await tool('stop_thread',{hostId:'xdd-server',threadId:created.threadId,turnId:follow.turnId})).structuredContent;
  assert.equal(stopped.state,'stop_requested');
  await until(async()=> (await tool('get_thread_status',{hostId:'xdd-server',threadId:created.threadId})).structuredContent.state==='stopped');
  assert.equal(fs.readFileSync(path.join(cwd,'keep.txt'),'utf8'),'user change');
  const bad=await tool('create_thread',{...args,requestId:randomUUID(),cwd:path.join(root,'missing')});
  assert.equal(bad.isError,true);assert.equal(bad.structuredContent.started,false);
});
