const test=require('node:test');
const assert=require('node:assert/strict');
const path=require('node:path');
const {AntigravityPocRuntime}=require('../src/antigravity-poc-runtime');
const {AcpStdioClient}=require('../src/acp-stdio-client');
const {diagnostic}=require('../src/ai-session-rpc');
const fixture=path.join(__dirname,'fixtures/acp-agent.js');
async function runtime(t,mode='normal',extra={}) {
  const r=new AntigravityPocRuntime({command:process.execPath,args:[fixture,mode],cwd:__dirname,timeoutMs:2000,...extra});
  t.after(()=>r.close());await r.initialize();return r;
}
test('stdio streams split UTF-8, lists and restores sessions without mixing load and resume',async t=>{
  const r=await runtime(t);let chunks=[];r.on('notification',m=>chunks.push(m.params.update.content.text));
  const {sessionId}=await r.newSession(__dirname);
  assert.equal((await r.listSessions()).sessions[0].sessionId,sessionId);
  assert.equal((await r.prompt(sessionId,'hello')).stopReason,'end_turn');assert.deepEqual(chunks,['你好']);
  await r.restoreSession(sessionId,__dirname);assert.deepEqual(chunks,['你好','history']);
  await r.restoreSession(sessionId,__dirname,{replay:false});assert.equal(chunks.length,2);
});
test('remote auth failure preserves code, stage, remote data and cause stack',async t=>{
  const r=await runtime(t,'auth');
  await assert.rejects(r.listSessions(),e=>{
    const d=diagnostic(e);assert.equal(d.code,-32000);assert.equal(d.stage,'session/list');
    assert.equal(d.cause.type,'AcpRemoteError');assert.equal(d.cause.message,'Authentication required');
    assert.equal(d.cause.data.nested.phase,'account');assert.ok(d.cause.stack);return true;
  });
});
test('permission is never auto-approved',async t=>{
  const r=await runtime(t,'permission');const {sessionId}=await r.newSession(__dirname);
  const result=await r.prompt(sessionId,'test');assert.deepEqual(result.permissionResult,{outcome:{outcome:'cancelled'}});
});
test('approval maps exact offered option and rejects stale/invalid responses',async t=>{
  const r=await runtime(t,'permission');const {sessionId}=await r.newSession(__dirname);
  r.on('permission',p=>{
    assert.throws(()=>r.answerPermission(p.id,'invented'),{code:'INVALID_OPTION'});
    r.answerPermission(p.id,'once');assert.throws(()=>r.answerPermission(p.id,'once'),{code:'STALE_PERMISSION'});
  });
  assert.deepEqual((await r.prompt(sessionId,'test')).permissionResult,{outcome:{outcome:'selected',optionId:'once'}});
});
test('caller abort reaches session/cancel and preserves cancellation identity',async t=>{
  const r=await runtime(t,'wait');const {sessionId}=await r.newSession(__dirname);
  const controller=new AbortController(),reason=new DOMException('caller stopped','AbortError');
  const p=r.prompt(sessionId,'wait',{signal:controller.signal});controller.abort(reason);
  await assert.rejects(p,e=>e===reason);assert.equal(r.active.size,0);
});
test('timeout remains an unknown outcome, cancels upstream and never retries prompt',async t=>{
  const r=await runtime(t,'wait');const {sessionId}=await r.newSession(__dirname);
  await assert.rejects(r.prompt(sessionId,'wait',{timeoutMs:25}),e=>e.code==='RPC_TIMEOUT'&&e.stage==='session/prompt'&&e.data.outcome==='unknown');
  assert.equal(r.client.sequence,3);assert.equal(r.client.pending.size,0);
});
for(const mode of ['malformed','partial','large'])test(`protocol violation ${mode} retains decode diagnostics`,async t=>{
  const r=await runtime(t,mode,{maxFrameBytes:1024});const {sessionId}=await r.newSession(__dirname);
  await assert.rejects(r.prompt(sessionId,'test'),e=>{
    assert.equal(e.code,'PROTOCOL_ERROR');assert.equal(e.stage,'session/prompt');assert.equal(e.cause.stage,'decode');
    if(mode==='malformed')assert.equal(e.cause.cause.name,'SyntaxError');return true;
  });
});
test('process crash preserves exit code and stderr, is not relabeled network/auth error',async t=>{
  const r=await runtime(t,'crash');const {sessionId}=await r.newSession(__dirname);
  await assert.rejects(r.prompt(sessionId,'test'),e=>e.code==='PROCESS_CLOSED'&&e.cause.data.exitCode===7&&e.cause.data.stderr.includes('original upstream failure'));
});
test('missing executable retains ENOENT as spawn cause',async()=>{
  const c=new AcpStdioClient({command:'/not-installed/remodex-agy-fixture'});
  await assert.rejects(c.start(),e=>e.code==='SPAWN_FAILED'&&e.cause.code==='ENOENT');await c.close();
});
test('unadvertised restore capability fails before sending anything',async t=>{
  const r=await runtime(t);r.info.agentCapabilities={};const seq=r.client.sequence;
  await assert.rejects(r.restoreSession('old',__dirname),{code:'UNSUPPORTED_CAPABILITY'});assert.equal(r.client.sequence,seq);
});
