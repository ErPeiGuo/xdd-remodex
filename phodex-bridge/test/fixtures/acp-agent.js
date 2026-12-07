// Test-only ACP process; never contacts a model provider.
const readline = require('node:readline');
const mode = process.argv[2] || 'normal';
const send = message => process.stdout.write(JSON.stringify({jsonrpc:'2.0', ...message})+'\n');
const result = (id,value) => send({id,result:value});
let pending, permissionResult;
readline.createInterface({input:process.stdin}).on('line', line => {
  const req=JSON.parse(line);
  if (!req.method) {permissionResult=req.result; if(pending) {result(pending.id,{stopReason:'end_turn',permissionResult});pending=null;}return;}
  if(req.method==='initialize') {result(req.id,{protocolVersion:1,agentCapabilities:{loadSession:true,sessionCapabilities:{list:{},resume:{}}}});return;}
  if(req.method==='session/new') {result(req.id,{sessionId:'session-1'});return;}
  if(req.method==='session/list') {
    if(mode==='auth') send({id:req.id,error:{code:-32000,message:'Authentication required',data:{reason:'missing_credentials',nested:{phase:'account'}}}});
    else result(req.id,{sessions:[{sessionId:'session-1',cwd:process.cwd()}]});
    return;
  }
  if(req.method==='session/load') {send({method:'session/update',params:{sessionId:req.params.sessionId,update:{sessionUpdate:'agent_message_chunk',content:{type:'text',text:'history'}}}});result(req.id,{});return;}
  if(req.method==='session/resume') {result(req.id,{});return;}
  if(req.method==='session/cancel') {
    if(pending) {result(pending.id,{stopReason:'cancelled'});pending=null;}
    return;
  }
  if(req.method==='session/prompt') {
    if(mode==='malformed') {process.stdout.write('{invalid}\n');return;}
    if(mode==='partial') {process.stdout.write('{"jsonrpc":');process.exit(9);return;}
    if(mode==='crash') {process.stderr.write('fixture: original upstream failure\n');process.exit(7);return;}
    if(mode==='large') {process.stdout.write('x'.repeat(5000));return;}
    if(mode==='wait') {pending=req;return;}
    if(mode==='permission') {
      pending=req;send({id:'permission-1',method:'session/request_permission',params:{sessionId:req.params.sessionId,toolCall:{toolCallId:'tool-1',title:'test operation'},options:[{optionId:'once',kind:'allow_once',name:'Allow once'},{optionId:'no',kind:'reject_once',name:'Reject'}]}});return;
    }
    const line=Buffer.from(JSON.stringify({jsonrpc:'2.0',method:'session/update',params:{sessionId:req.params.sessionId,update:{sessionUpdate:'agent_message_chunk',content:{type:'text',text:'你好'}}}})+'\n');
    const split=line.indexOf(Buffer.from('你'))+1;
    process.stdout.write(line.subarray(0,split));setTimeout(()=>{process.stdout.write(line.subarray(split));result(req.id,{stopReason:'end_turn'});},5);
    return;
  }
  send({id:req.id,error:{code:-32601,message:'Unknown method'}});
});
