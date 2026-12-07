// Read-only inventory. Native project registration and session cwd groups are
// different sources; neither requires reading conversation turns or scanning disk.
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const {createHash} = require('node:crypto');
const {failure, diagnostic} = require('./ai-session-rpc');
const directoryId = (hostId, cwd) => 'directory:' + createHash('sha256').update(JSON.stringify([hostId, cwd])).digest('hex');
const projectless = cwd => cwd === path.parse(cwd).root || cwd === os.homedir() || /\/(?:\.codex\/threads\/|Documents\/Codex\/\d{4}-\d{2}-\d{2}(?:-|\/))/.test(cwd);
async function canonical(cwd) {
  if (typeof cwd !== 'string' || !path.isAbsolute(cwd)) throw failure('PROTOCOL_ERROR','Project metadata contains a non-absolute directory.');
  try { return await fs.promises.realpath(cwd); }
  catch(error) {
    // Retain an unavailable row for the caller's directory validation and diagnostics.
    if (['ENOENT','ENOTDIR','EACCES','EPERM'].includes(error.code)) return path.normalize(cwd);
    throw error;
  }
}
async function discoverProjects(hostId, readRegistered, request) {
  const errors=[], projects=[], known=new Set();
  try {
    for (const project of await readRegistered()) {
      if (!project.id || !Array.isArray(project.roots)) throw failure('PROTOCOL_ERROR','Invalid registered project metadata.');
      const roots=[];
      for (const root of project.roots) {const cwd=await canonical(root.path);roots.push({...root,path:cwd});known.add(cwd);}
      projects.push({...project,roots,nativeProjectId:project.id,source:'registered'});
    }
  } catch(error) {error.stage??='project/list';errors.push(diagnostic(error));}
  const dirs=new Set();
  for (const archived of [false,true]) {
    let cursor=null,count=0;const cursors=new Set();
    try {
      do {
        const page=await request('thread/list',{limit:100,cursor,archived,sortKey:'updated_at',sourceKinds:[],modelProviders:[]});
        if (!Array.isArray(page?.data)) throw failure('PROTOCOL_ERROR','thread/list did not return session metadata.');
        for (const thread of page.data) if (thread.cwd && !projectless(thread.cwd)) dirs.add(thread.cwd);
        count+=page.data.length;cursor=page.nextCursor;
        if (cursor && (cursors.has(cursor)||count>=10000)) throw failure('PROJECT_DISCOVERY_LIMIT','Session directory inventory is incomplete: repeated cursor or 10000 session limit.');
        cursors.add(cursor);
      } while(cursor);
    } catch(error) {error.stage??='thread/list';errors.push({...diagnostic(error),archived});}
  }
  for (const raw of dirs) {
    try {
      const cwd=await canonical(raw);
      if(known.has(cwd)||projectless(cwd))continue;
      known.add(cwd);
      projects.push({id:directoryId(hostId,cwd),nativeProjectId:null,name:path.basename(cwd),roots:[{path:cwd}],source:'session_directory'});
    } catch(error) {error.stage??='project_directory_discovery';errors.push(diagnostic(error));}
  }
  return {projects,complete:errors.length===0,errors};
}
module.exports={discoverProjects,directoryId,canonical};
