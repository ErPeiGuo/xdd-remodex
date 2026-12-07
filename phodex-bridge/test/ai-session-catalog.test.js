const test=require('node:test');
const assert=require('node:assert/strict');
const fs=require('node:fs');
const os=require('node:os');
const path=require('node:path');
const {createPhoneCatalogStore,mergePhoneCatalog,LEASE_MS}=require('../src/ai-session-catalog');
const {createRouter}=require('../src/ai-session-server');
function setup(t) {
  const root=fs.mkdtempSync(path.join(os.tmpdir(),'ai-phone-catalog-'));
  t.after(()=>fs.rmSync(root,{recursive:true,force:true}));
  const file=path.join(root,'catalog.json'),hostConfig=path.join(root,'host.json');
  fs.writeFileSync(hostConfig,JSON.stringify({endpoint:'ws+unix:///test.sock:/'}));
  let now=Date.now();
  const store=createPhoneCatalogStore(file,'paired-local','ws+unix:///test.sock:/',()=>now);
  const config={hosts:[{id:'local',transport:'local',hostConfig},{id:'remote',transport:'ssh',bridgeDeviceId:'paired-remote'}],
    phoneCatalog:{file,localHostId:'local'}};
  const payload={version:1,currentDeviceId:'paired-local',currentThreadId:'thread',devices:[
    {deviceId:'paired-remote',name:'远端服务器'}, {deviceId:'paired-local',name:'当前服务'}, {deviceId:'unmapped',name:'另一台 Mac'},
  ]};
  return {file,store,config,payload,now:()=>now,advance:()=>{now+=LEASE_MS+1;}};
}
test('authenticated phone catalog selects by device identity, never by first host/name',t=>{
  const f=setup(t);f.store.begin('phone');f.store.sync(f.payload);
  const result=mergePhoneCatalog(f.config,f.now());
  assert.equal(result.activeHostId,'local');assert.equal(result.selectionSource,'authenticated-phone');
  assert.equal(result.hosts[0].name,'当前服务');assert.equal(result.hosts[1].name,'远端服务器');
  assert.equal(result.hosts[2].transport,'unconfigured');assert.equal(result.hosts[2].id,'paired:unmapped');
  assert.equal(fs.statSync(f.file).mode&0o777,0o600);
});
test('phone cannot export credentials, inject worker paths, claim another destination or bypass handshake',t=>{
  const f=setup(t);
  assert.throws(()=>f.store.sync(f.payload),{code:'PHONE_NOT_CONNECTED'});
  f.store.begin('phone');
  assert.throws(()=>f.store.sync({...f.payload,currentDeviceId:'paired-remote'}),{code:'HOST_ID_MISMATCH'});
  f.store.sync({...f.payload,secret:'private',devices:f.payload.devices.map(row=>({...row,privateKey:'SECRET',sshTarget:'evil',hostConfig:'/etc/shadow'}))});
  const raw=fs.readFileSync(f.file,'utf8');assert(!raw.includes('SECRET'));assert(!raw.includes('shadow'));assert(!raw.includes('private'));
  assert.throws(()=>f.store.sync({...f.payload,devices:[f.payload.devices[1],f.payload.devices[1]]}),{code:'INVALID_CATALOG'});
});
test('expired phone selection and restart never preserve a fake current device',t=>{
  const f=setup(t);f.store.begin('phone');f.store.sync(f.payload);f.advance();
  let result=mergePhoneCatalog(f.config,f.now());
  assert.equal(result.activeHostId,null);assert.equal(result.selectionError.code,'PHONE_SELECTION_UNAVAILABLE');
  assert.equal(result.hosts.length,3);
  f.store.disconnect();result=mergePhoneCatalog(f.config,f.now());assert.equal(result.activeHostId,null);
  assert.throws(()=>f.store.sync(f.payload),{code:'PHONE_NOT_CONNECTED'});
  f.store.begin('another-phone');assert.equal(mergePhoneCatalog(f.config,f.now()).activeHostId,null);
});
test('MCP lists unsupported paired devices with explicit route error and never invokes local mutation',async t=>{
  const f=setup(t);f.store.begin('phone');f.store.sync(f.payload);
  // Use actual factory for the unmapped route; no native socket/SSH is needed.
  const router=createRouter(f.config);t.after(()=>router.close());
  const result=await router.call('list_projects',{hostId:'paired:unmapped'});
  assert.equal(result.currentHostId,'local');
  assert.equal(result.hosts[0].error.code,'HOST_ROUTE_REQUIRED');
  await assert.rejects(router.call('get_thread_status',{hostId:'paired:unmapped',threadId:'thread'}),{code:'HOST_ROUTE_REQUIRED'});
});
test('catalog unreadable retains cause and endpoint mismatch fails instead of binding arbitrary local worker',t=>{
  const f=setup(t);let result=mergePhoneCatalog(f.config);
  assert.equal(result.selectionError.code,'PHONE_CATALOG_UNAVAILABLE');
  assert.equal(result.selectionError.cause.code,'ENOENT');
  f.store.begin('phone');f.store.sync(f.payload);
  fs.writeFileSync(f.config.hosts[0].hostConfig,JSON.stringify({endpoint:'ws+unix:///another.sock:/'}));
  assert.throws(()=>mergePhoneCatalog(f.config),{code:'HOST_ID_MISMATCH'});
});
