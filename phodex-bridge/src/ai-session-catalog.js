// Phone discovery carries display identities only. Pairing is not SSH delegation.
const fs = require('node:fs');
const path = require('node:path');
const {randomUUID, createHash} = require('node:crypto');
const {failure, diagnostic} = require('./ai-session-rpc');
const LEASE_MS = 65_000;
const MAX_DEVICES = 128;
function text(value, name, optional = false) {
  if (optional && value == null) return null;
  if (typeof value !== 'string' || !value.trim() || value.length > 256 || /[\x00-\x1f]/.test(value))
    throw failure('INVALID_CATALOG', `Invalid ${name}.`);
  return value.trim();
}
function normalizeCatalog(input, localDeviceId) {
  if (input?.version !== 1 || !Array.isArray(input.devices) || input.devices.length > MAX_DEVICES)
    throw failure('INVALID_CATALOG', 'Unsupported or oversized phone service catalog.');
  const devices = input.devices.map(row => ({deviceId:text(row?.deviceId,'deviceId'), name:text(row?.name,'name')}));
  if (new Set(devices.map(row=>row.deviceId)).size !== devices.length)
    throw failure('INVALID_CATALOG', 'Duplicate paired device identity.');
  if (input.currentDeviceId !== localDeviceId || !devices.some(row=>row.deviceId===localDeviceId))
    throw failure('HOST_ID_MISMATCH', 'Selected phone service differs from the authenticated bridge.');
  return {devices,currentDeviceId:localDeviceId,currentThreadId:text(input.currentThreadId,'currentThreadId',true)};
}
function createPhoneCatalogStore(file, localDeviceId, endpoint, now = Date.now) {
  let phoneId = null;
  function write(value) {
    fs.mkdirSync(path.dirname(file),{recursive:true,mode:0o700});
    const temp=file+'.'+randomUUID();
    let primary;
    try {
      fs.writeFileSync(temp,JSON.stringify(value),{mode:0o600,flag:'wx'});
      fs.renameSync(temp,file);
    } catch(error) {primary=error;throw error;}
    finally {try {fs.rmSync(temp,{force:true});}catch(error){if(primary)(primary.suppressed??=[]).push(error);else throw error;}}
  }
  return {
    begin(id) {phoneId=id; write({version:1,localDeviceId,endpoint,connected:false,updatedAt:now(),devices:[]});},
    sync(input) {
      if(!phoneId)throw failure('PHONE_NOT_CONNECTED','No authenticated phone session.');
      const value={version:1,...normalizeCatalog(input,localDeviceId),localDeviceId,endpoint,
        clientId:createHash('sha256').update(phoneId).digest('hex'),connected:true,updatedAt:now()};
      write(value);
      return {version:1,currentDeviceId:localDeviceId,deviceCount:value.devices.length,expiresAt:value.updatedAt+LEASE_MS};
    },
    disconnect() {phoneId=null;write({version:1,localDeviceId,endpoint,connected:false,updatedAt:now(),devices:[]});},
  };
}

// Local configuration grants execution authority; the phone can neither add a
// command/path nor expand allowedRoots. Unknown paired devices remain visible.
function mergePhoneCatalog(config, now=Date.now()) {
  if (!config.phoneCatalog) return config;
  const binding=config.phoneCatalog;
  if (!path.isAbsolute(binding.file||'') || !binding.localHostId)
    throw failure('CONFIG_INVALID','phoneCatalog needs absolute file and explicit localHostId.');
  let snapshot;
  try {snapshot=JSON.parse(fs.readFileSync(binding.file,'utf8'));}
  catch(error) {
    return {...config,activeHostId:null,catalogSource:'phone-paired-devices',selectionSource:'unavailable',
      selectionError:diagnostic(failure('PHONE_CATALOG_UNAVAILABLE','Phone service catalog is unavailable.',error))};
  }
  const local=config.hosts.find(h=>h.id===binding.localHostId);
  if (!local || local.transport!=='local') throw failure('CONFIG_INVALID','phoneCatalog must bind an explicit local worker.');
  const localConfig=JSON.parse(fs.readFileSync(local.hostConfig,'utf8'));
  if(snapshot.version!==1 || !snapshot.localDeviceId || localConfig.endpoint!==snapshot.endpoint)
    throw failure('HOST_ID_MISMATCH','Phone catalog and local worker do not refer to the same Codex endpoint.');
  const hosts=config.hosts.map(h=>({...h}));
  const matches=new Map();
  for(const h of hosts) {
    const deviceId=h.id===local.id?snapshot.localDeviceId:h.bridgeDeviceId;
    if(!deviceId)continue;
    if(matches.has(deviceId))throw failure('CONFIG_INVALID','Several workers claim the same paired device identity.');
    matches.set(deviceId,h);
  }
  for(const row of snapshot.devices||[]) {
    const existing=matches.get(row.deviceId);
    if(existing) {existing.name=row.name;existing.paired=true;existing.bridgeDeviceId=row.deviceId;}
    else {
      const id='paired:'+row.deviceId;
      if(hosts.some(h=>h.id===id))throw failure('CONFIG_INVALID','Paired device ID collides with a configured host.');
      hosts.push({id,name:row.name,bridgeDeviceId:row.deviceId,transport:'unconfigured',paired:true});
    }
  }
  const fresh=snapshot.connected && now>=snapshot.updatedAt && now-snapshot.updatedAt<=LEASE_MS;
  const current=fresh?matches.get(snapshot.currentDeviceId):null;
  return {...config,hosts,activeHostId:current?.id??null,catalogSource:'phone-paired-devices',
    selectionSource:current?'authenticated-phone':'unavailable',selectionUpdatedAt:snapshot.updatedAt,
    selectionError:current?null:diagnostic(failure('PHONE_SELECTION_UNAVAILABLE',
      'The phone selection is disconnected or expired. Select a host explicitly; no fallback was made.'))};
}
module.exports={createPhoneCatalogStore,normalizeCatalog,mergePhoneCatalog,LEASE_MS};
