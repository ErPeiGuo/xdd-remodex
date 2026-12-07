const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const os = require('node:os');
const {createAuthMaintenance} = require('../src/auth-maintenance');

test('waiting and scheduler restart retain failures; only persisted recovery clears them', async t => {
  const home = await fs.mkdtemp(path.join(os.tmpdir(),'remodex-heartbeat-'));
  t.after(()=>fs.rm(home,{recursive:true,force:true}));
  const state = path.join(home,'auth-profiles/maintenance');
  const file = {status:'present',storage:'file',path:path.join(home,'auth.json')};
  let result = {status:'completed',results:[{profile:'2',status:'failed'}]};
  const create = () => createAuthMaintenance({enabled:true,resolveAuthFile:async()=>file,manage:async()=>result});
  const read = async()=>JSON.parse(await fs.readFile(path.join(state,'remodex-scheduler.json')));
  let scheduler = create();
  try {
    await scheduler.tick(); assert.deepEqual((await read()).failedProfiles,['2']);
    result={status:'waiting'};
    await scheduler.tick(); assert.deepEqual((await read()).failedProfiles,['2']);
    scheduler.stop(); scheduler=create();
    await scheduler.tick(); assert.deepEqual((await read()).failedProfiles,['2']);
    await fs.writeFile(path.join(state,'state.json'),JSON.stringify({profiles:{2:{last_result:{status:'refreshed'}}}}));
    await scheduler.tick(); assert.deepEqual((await read()).failedProfiles,[]);
  } finally {scheduler.stop();}
});
