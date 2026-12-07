#!/usr/bin/env node
// Optional stdio MCP adapter; does not start or restart Codex/Remodex services.
const fs = require('node:fs');
const {createRouter,serveMcp,serveHost,localHost}=require('../src/ai-session-server');
const {diagnostic}=require('../src/ai-session-rpc');
try {
  const args=process.argv.slice(2);
  if(args[0]==='--host' && args[2]==='--expected-host' && args.length===4) serveHost(args[1],args[3]);
  else if(args[0]==='--config' && args.length===2) serveMcp(createRouter(null,{readCatalog:()=>JSON.parse(fs.readFileSync(args[1],'utf8'))}));
  else if(args[0]==='--register-project' && args.length===4) {
    const config=JSON.parse(fs.readFileSync(args[1],'utf8')),host=localHost(args[1],config.id);
    host.registerProject(args[2],args[3]).then(result=>process.stdout.write(JSON.stringify(result)+'\n'))
      .catch(error=>{process.stderr.write(JSON.stringify(diagnostic(error))+'\n');process.exitCode=1;}).finally(()=>host.close());
  } else throw new Error('Usage: remodex-ai-tools --config /absolute/client.json | --register-project /absolute/host.json NAME /existing/project');
} catch(error) {process.stderr.write(JSON.stringify(diagnostic(error))+'\n');process.exitCode=1;}
