// FILE: bridge-desktop-ipc-integration.test.js
// Purpose: Verifies the bridge wires phone-origin replies to Codex Desktop IPC actions.
// Layer: Integration test
// Exports: node:test suite
// Depends on: node:test, ws, net, ../src/bridge with mocked runtime transports

const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const Module = require("node:module");
const net = require("node:net");
const os = require("node:os");
const path = require("node:path");
const { setTimeout: wait } = require("node:timers/promises");
const WebSocket = require("ws");

test("Unix daemon bridge preserves initialize failure for waiting accounts and reuses the successful connection", async (t) => {
  const relayServer = new WebSocket.Server({ port: 0 });
  await new Promise(resolve => relayServer.once("listening", resolve));
  let relaySocket;
  let fakeCodex;
  let bridge;
  const replies = [];
  relayServer.on("connection", socket => {
    relaySocket = socket;
    socket.on("message", data => replies.push(JSON.parse(data.toString())));
  });
  const { startBridge } = loadBridgeWithTestDoubles({
    createCodexTransportImpl() {
      fakeCodex = createFakeCodexTransport();
      return fakeCodex;
    },
  });
  t.after(() => {
    bridge?.stop();
    relaySocket?.close();
    relayServer.close();
  });
  bridge = startBridge({
    printPairingQr: false,
    config: {
      relayUrl: `ws://127.0.0.1:${relayServer.address().port}`,
      pushServiceUrl: "", pushPreviewMaxChars: 160,
      refreshEnabled: false, refreshDebounceMs: 1, keepMacAwakeEnabled: false,
      codexEndpoint: "ws+unix:///tmp/codex-test.sock:/",
      refreshCommand: "", codexBundleId: "", codexAppPath: "",
    },
  });
  await waitFor(() => relaySocket?.readyState === WebSocket.OPEN);
  const init = { id: "first-init", method: "initialize", params: { clientInfo: { name: "codexmobile_android", version: "test" } } };
  relaySocket.send(JSON.stringify(init));
  await waitFor(() => fakeCodex.sent.some(message => message.id === init.id));
  relaySocket.send(JSON.stringify({ id: "waiting-account", method: "account/status/read" }));
  await wait(40);
  assert.deepEqual(fakeCodex.sent.map(m => m.method), ["initialize"]);
  fakeCodex.emitMessage({ id: init.id, error: {code:-32042,message:"fixture initialization denied"} });
  const waiting = await waitForMessage(replies, m => m.id === "waiting-account");
  assert.equal(waiting.error.data.stage, "codex_initialize");
  assert.equal(waiting.error.data.upstreamCode, -32042);
  assert.equal(waiting.error.message, "fixture initialization denied");
  init.id = "second-init";
  relaySocket.send(JSON.stringify(init));
  await waitFor(() => fakeCodex.sent.some(m => m.id === init.id));
  fakeCodex.emitMessage({ id: init.id, result: { userAgent: "test" } });
  assert.deepEqual((await waitForMessage(replies, message => message.id === init.id)).result, { userAgent: "test", remodexRuntimeSettingsVersion: 2 });
  relaySocket.send(JSON.stringify({ ...init, id: "reconnect-init" }));
  assert.deepEqual((await waitForMessage(replies, message => message.id === "reconnect-init")).result, { bridgeManaged: true, remodexRuntimeSettingsVersion: 2 });
  assert.equal(fakeCodex.sent.filter(message => message.method === "initialize").length, 2);
});

test("bridge forwards official item pages, live events, and native unsupported errors without local indexing", async t => {
  const relayServer = new WebSocket.Server({ port: 0 });
  await new Promise(resolve => relayServer.once("listening", resolve));
  let socket, bridge, fake;
  const replies = [];
  const requests = [];
  relayServer.on("connection", value => { socket = value; value.on("message", data => replies.push(JSON.parse(data.toString()))); });
  const { startBridge } = loadBridgeWithTestDoubles({createCodexTransportImpl() {
    fake = createFakeCodexTransport();
    const send = fake.send.bind(fake);
    fake.send = raw => { send(raw); const m = JSON.parse(raw);
      if (m.method === "thread/items/list") requests.push(m);
    };
    return fake;
  }});
  t.after(() => { bridge?.stop(); socket?.close(); relayServer.close(); });
  bridge = startBridge({ printPairingQr: false, config: {
    relayUrl: `ws://127.0.0.1:${relayServer.address().port}`, pushServiceUrl: "", pushPreviewMaxChars: 160,
    refreshEnabled: false, refreshDebounceMs: 1, keepMacAwakeEnabled: false,
    codexEndpoint: "ws://test", refreshCommand: "", codexBundleId: "", codexAppPath: "",
  }});
  await waitFor(() => socket?.readyState === WebSocket.OPEN);
  socket.send(JSON.stringify({ id: "hello", method: "initialize", params: { clientInfo: { name: "codexmobile_android" } } }));
  await waitForMessage(replies, reply => reply.id === "hello");
  const sessionsRoot = require("../src/rollout-watch").resolveSessionsRoot();
  const sessionFileAccess = [];
  for (const name of ["existsSync", "readdirSync", "statSync", "openSync", "readFileSync"]) {
    const original = fs[name];
    t.mock.method(fs, name, (...args) => {
      if (typeof args[0] === "string" && (args[0] === sessionsRoot || args[0].startsWith(sessionsRoot + path.sep))) {
        sessionFileAccess.push({ name, path: args[0] });
      }
      return original(...args);
    });
  }
  socket.send(JSON.stringify({id:"page",method:"thread/items/list",params:{threadId:"thread",limit:30,sortDirection:"desc"}}));
  await waitFor(() => requests.length === 1);
  fake.emitMessage({method:"item/agentMessage/delta",params:{threadId:"thread",turnId:"t",itemId:"live",delta:"now"}});
  await waitForMessage(replies, r => r.method === "item/agentMessage/delta");
  assert.equal(replies.some(r => r.id === "page"), false);
  const result = {data:[{turnId:"t",item:{id:"question",type:"agentMessage",text:"",questions:[{title:"Choose",options:["A","B"]}]}}],nextCursor:"older+/=",backwardsCursor:"newer"};
  fake.emitMessage({id:requests[0].id,result});
  assert.deepEqual((await waitForMessage(replies,r=>r.id==="page")).result,result);
  socket.send(JSON.stringify({id:"old-host",method:"thread/items/list",params:{threadId:"thread",limit:30}}));
  await waitFor(() => requests.length === 2);
  const error = {code:-32601,message:"thread/items/list not supported",data:{type:"unsupported"}};
  fake.emitMessage({id:requests[1].id,error});
  assert.deepEqual((await waitForMessage(replies,r=>r.id==="old-host")).error,error);
  assert.equal(fake.sent.filter(r=>r.method==="thread/turns/list").length,0);
  socket.send(JSON.stringify({ id: "fallback", method: "thread/turns/list", params: { threadId: "thread", limit: 1 } }));
  await waitFor(() => fake.sent.some(r => r.method === "thread/turns/list"));
  const fallback = fake.sent.find(r => r.method === "thread/turns/list");
  const turnPage = { data: [{ id: "turn", items: [{ id: "answer", type: "agentMessage", text: "reply" }] }], nextCursor: "older" };
  fake.emitMessage({ id: fallback.id, result: turnPage });
  assert.deepEqual((await waitForMessage(replies, r => r.id === "fallback")).result, turnPage);
  assert.deepEqual(sessionFileAccess, []);
});

test("repeated phone account status reads never force credential rotation", async t => {
  const relayServer = new WebSocket.Server({ port: 0 });
  await new Promise(resolve => relayServer.once("listening", resolve));
  let socket, bridge, fake;
  let rotations = 0;
  let expired = false;
  const replies = [];
  relayServer.on("connection", value => {
    socket = value;
    value.on("message", data => replies.push(JSON.parse(data.toString())));
  });
  const { startBridge } = loadBridgeWithTestDoubles({ createCodexTransportImpl() {
    fake = createFakeCodexTransport();
    const send = fake.send.bind(fake);
    fake.send = raw => {
      send(raw);
      const request = JSON.parse(raw);
      if (!["account/read", "getAuthStatus"].includes(request.method)) return;
      if (request.params.refreshToken) rotations++;
      const result = request.method === "account/read"
        ? { account: expired ? null : { type: "chatgpt", email: "user@example.test", planType: "pro" }, requiresOpenaiAuth: true }
        : { authMethod: "chatgpt", authToken: expired ? null : "private-test-token", requiresOpenaiAuth: true };
      queueMicrotask(() => fake.emitMessage({ id: request.id, result }));
    };
    return fake;
  } });
  t.after(() => { bridge?.stop(); socket?.close(); relayServer.close(); });
  bridge = startBridge({ printPairingQr: false, config: {
    relayUrl: `ws://127.0.0.1:${relayServer.address().port}`, pushServiceUrl: "", pushPreviewMaxChars: 160,
    refreshEnabled: false, refreshDebounceMs: 1, keepMacAwakeEnabled: false,
    codexEndpoint: "ws://test", refreshCommand: "", codexBundleId: "", codexAppPath: "",
  } });
  await waitFor(() => socket?.readyState === WebSocket.OPEN);
  for (const [index, method] of ["account/status/read", "getAuthStatus", "account/status/read"].entries()) {
    expired = index === 2;
    const id = `account-read-${index}`;
    socket.send(JSON.stringify({ id, method, params: {} }));
    const response = await waitForMessage(replies, message => message.id === id);
    assert.equal(response.result.status, expired ? "expired" : "authenticated");
    assert.equal(response.result.email, expired ? null : "user@example.test");
    assert.equal(response.result.planType, expired ? null : "pro");
    assert.equal(JSON.stringify(response).includes("private-test-token"), false);
    assert.equal(rotations, 0, "Viewing account status must not request token rotation");
  }
  assert.equal(fake.sent.filter(request => request.method === "getAuthStatus").length, 3);
});

test("cold account requests share initialization with background maintenance and a connecting phone", async t => {
  const relay = new WebSocket.Server({ host: "127.0.0.1", port: 0 });
  await new Promise(resolve => relay.once("listening", resolve));
  const replies = [];
  let socket;
  relay.on("connection", client => {
    socket = client;
    client.on("message", data => replies.push(JSON.parse(data.toString())));
  });
  const fake = createFakeCodexTransport();
  const { startBridge } = loadBridgeWithTestDoubles({ createCodexTransportImpl: () => fake });
  const previous = process.env.REMODEX_AUTH_SCHEDULE_ENABLED;
  process.env.REMODEX_AUTH_SCHEDULE_ENABLED = "1";
  const bridge = startBridge({ printPairingQr: false, config: {
    relayUrl: "ws://127.0.0.1:" + relay.address().port, codexEndpoint: "ws+unix:///test-only:/",
    refreshEnabled: false, keepMacAwakeEnabled: false, pushServiceUrl: "",
  } });
  if (previous == null) delete process.env.REMODEX_AUTH_SCHEDULE_ENABLED;
  else process.env.REMODEX_AUTH_SCHEDULE_ENABLED = previous;
  t.after(() => { bridge.stop(); socket?.close(); relay.close(); });
  // Wait for the actual startup maintenance tick with no phone present.
  await waitFor(() => fake.sent.some(m => m.method === "initialize"), 19_000);
  const initialize = fake.sent.find(m => m.method === "initialize");
  const rpc = (id,method) => socket.send(JSON.stringify({ id,method,params:{} }));
  rpc("account","account/status/read");
  rpc("profiles","account/profiles/list");
  rpc("phone-init","initialize");
  await wait(60);
  assert.deepEqual(fake.sent.map(m => m.method), ["initialize"]);
  fake.emitMessage({id:initialize.id,result:{}});
  await waitForMessage(replies,m => m.id === "phone-init");
  await waitFor(() => fake.sent.filter(m => m.method === "config/read").length === 3);
  assert.equal(fake.sent.filter(m => m.method === "initialize").length, 1);
  assert.equal(fake.sent[1].method, "initialized");
  for (const m of [...fake.sent]) {
    if (m.method === "config/read") fake.emitMessage({id:m.id,result:{config:{cli_auth_credentials_store:"keyring"}}});
    if (m.method === "account/read") fake.emitMessage({id:m.id,result:{account:{type:"chatgpt",email:"sample@example.test",planType:"pro"}}});
    if (m.method === "getAuthStatus") {
      assert.equal(m.params.refreshToken,false);
      fake.emitMessage({id:m.id,result:{authMethod:"chatgpt",authToken:"fixture"}});
    }
  }
  assert.equal((await waitForMessage(replies,m=>m.id==="account")).result.email,"sample@example.test");
  assert.equal((await waitForMessage(replies,m=>m.id==="profiles")).error.data.errorCode,"AUTH_PROFILES_UNAVAILABLE");
});

function loadBridgeWithTestDoubles({ createCodexTransportImpl, secureTransportImpl = createPlaintextSecureTransport, createAntigravityRuntimeImpl }) {
  const bridgePath = require.resolve("../src/bridge");
  const originalLoad = Module._load;
  delete require.cache[bridgePath];
  Module._load = function loadWithBridgeDoubles(request, parent, isMain) {
    if (parent?.filename === bridgePath && request === "./antigravity-runtime" && createAntigravityRuntimeImpl) {
      return {...originalLoad.call(this, request, parent, isMain), createAntigravityRuntime: createAntigravityRuntimeImpl};
    }
    if (parent?.filename === bridgePath && request === "./codex-transport") {
      return { createCodexTransport: createCodexTransportImpl };
    }
    if (parent?.filename === bridgePath && request === "./secure-transport") {
      return { createBridgeSecureTransport: secureTransportImpl };
    }
    if (parent?.filename === bridgePath && request === "./secure-device-state") {
      return createSecureDeviceStateDouble();
    }
    if (parent?.filename === bridgePath && request === "./package-version-status") {
      return { createBridgePackageVersionStatusReader: () => async () => ({ bridgeVersion: "test" }) };
    }
    return originalLoad.call(this, request, parent, isMain);
  };

  try {
    return require("../src/bridge");
  } finally {
    Module._load = originalLoad;
    delete require.cache[bridgePath];
  }
}

// Uses plaintext relay messages so this test can focus on bridge routing, not encryption.
function createPlaintextSecureTransport() {
  return {
    createPairingPayload() {
      return { v: 1, expiresAt: Date.now() + 60_000 };
    },
    bindLiveSendWireMessage() {},
    handleIncomingWireMessage(message, { onApplicationMessage }) {
      onApplicationMessage(message);
      return true;
    },
    queueOutboundApplicationMessage(message, sendWireMessage) {
      sendWireMessage(message);
    },
  };
}

function createSecureDeviceStateDouble() {
  return {
    loadOrCreateBridgeDeviceState() {
      return {
        macDeviceId: "mac-test",
        macIdentityPublicKey: "mac-key-test",
        trustedPhones: {},
      };
    },
    rememberLastSeenClientDeviceKind(deviceState) {
      return deviceState;
    },
    rememberLastSeenPhoneAppVersion(deviceState) {
      return deviceState;
    },
    resolveBridgeRelaySession(deviceState) {
      return {
        sessionId: "session-test",
        deviceState,
      };
    },
  };
}

function createFakeCodexTransport({
  threadReadResult = {
    conversationState: {
      turns: [],
      requests: [],
    },
  },
} = {}) {
  const listeners = {};
  const sent = [];
  return {
    sent,
    describe() {
      return "fake codex app-server";
    },
    send(message) {
      const parsed = JSON.parse(message);
      sent.push(parsed);
      if (parsed.method === "thread/read") {
        listeners.message?.(JSON.stringify({
          id: parsed.id,
          result: threadReadResult,
        }));
      }
    },
    onMessage(handler) {
      listeners.message = handler;
    },
    onClose(handler) {
      listeners.close = handler;
    },
    onError(handler) {
      listeners.error = handler;
    },
    onStarted(handler) {
      listeners.started = handler;
      setImmediate(() => handler({ mode: "test" }));
    },
    shutdown() {
      this.emitClose();
    },
    emitMessage(message) {
      listeners.message?.(JSON.stringify(message));
    },
    emitClose() {
      listeners.close?.();
    },
  };
}

function attachFrameReader(socket, onFrame) {
  let buffer = Buffer.alloc(0);
  socket.on("data", (chunk) => {
    buffer = Buffer.concat([buffer, chunk]);
    while (buffer.length >= 4) {
      const frameLength = buffer.readUInt32LE(0);
      if (buffer.length < 4 + frameLength) {
        return;
      }

      const payload = buffer.slice(4, 4 + frameLength).toString("utf8");
      buffer = buffer.slice(4 + frameLength);
      onFrame(JSON.parse(payload));
    }
  });
}

function writeFrame(socket, payload) {
  const body = Buffer.from(JSON.stringify(payload), "utf8");
  const header = Buffer.alloc(4);
  header.writeUInt32LE(body.length, 0);
  socket.write(Buffer.concat([header, body]));
}

async function waitForMessage(messages, predicate, timeoutMs = 5_000) {
  await waitFor(() => messages.find(predicate), timeoutMs);
  return messages.find(predicate);
}

async function waitFor(predicate, timeoutMs = 5_000) {
  const startedAt = Date.now();
  while (!predicate()) {
    if (Date.now() - startedAt > timeoutMs) {
      throw new Error("Timed out waiting for condition");
    }
    await wait(5);
  }
}

function safeParseJSON(value) {
  try {
    return JSON.parse(value);
  } catch {
    return null;
  }
}

function createIpcTestSocket(prefix) {
  const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), prefix));
  const socketPath = process.platform === "win32"
    ? `\\\\.\\pipe\\${path.basename(tempDir)}-ipc`
    : path.join(tempDir, "ipc.sock");
  return { tempDir, socketPath };
}

test("Codex completion invokes the bridge predictor before any phone connects or reads", async t => {
  const relayServer = new WebSocket.Server({ port: 0 });
  await new Promise(resolve => relayServer.once("listening", resolve));
  let fake, bridge;
  const { startBridge } = loadBridgeWithTestDoubles({ createCodexTransportImpl() {
    fake = createFakeCodexTransport();
    return fake;
  } });
  t.after(() => {
    bridge?.stop();
    for (const socket of relayServer.clients) socket.terminate();
    relayServer.close();
  });
  bridge = startBridge({ printPairingQr: false, config: {
    relayUrl: `ws://127.0.0.1:${relayServer.address().port}`, pushServiceUrl: "", pushPreviewMaxChars: 160,
    refreshEnabled: false, refreshDebounceMs: 1, keepMacAwakeEnabled: false,
    codexEndpoint: "ws://test", refreshCommand: "", codexBundleId: "", codexAppPath: "",
  } });
  fake.emitMessage({ method: "turn/completed", params: { threadId: "thread", turn: { id: "turn", status: "completed" } } });
  await waitFor(() => fake.sent.some(m => m.method === "getAuthStatus"));
  const auth = fake.sent.find(m => m.method === "getAuthStatus");
  assert.deepEqual(auth.params, { includeToken: true, refreshToken: false });
  fake.emitMessage({ id: auth.id, result: { authMethod: "apiKey" } });
});

test("authorization RPCs reach the bundled service through the normal bridge router", async t => {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'remodex-auth-router-'));
  const claims = Buffer.from(JSON.stringify({iat:1700000000,exp:4102444800})).toString('base64url');
  const credential = account => JSON.stringify({auth_mode:'chatgpt',last_refresh:'2026-01-01T00:00:00Z',
    tokens:{account_id:account,access_token:'header.'+claims+'.signature',refresh_token:'synthetic-'+account}});
  fs.mkdirSync(path.join(home,'auth-profiles','1'),{recursive:true,mode:0o700});
  fs.writeFileSync(path.join(home,'auth.json'),credential('current'),{mode:0o600});
  fs.writeFileSync(path.join(home,'auth-profiles','1','auth.json'),credential('saved'),{mode:0o600});
  const relay = new WebSocket.Server({port:0});
  await new Promise(resolve=>relay.once('listening',resolve));
  let socket, bridge, fake;
  const replies=[];
  relay.on('connection', value=>{
    socket=value;
    value.on('message',data=>replies.push(JSON.parse(data.toString())));
  });
  const {startBridge}=loadBridgeWithTestDoubles({createCodexTransportImpl() {
    fake=createFakeCodexTransport();
    const send=fake.send.bind(fake);
    fake.send=raw=>{
      send(raw);
      const request=JSON.parse(raw);
      if(request.method==='initialize') fake.emitMessage({id:request.id,result:{userAgent:'fixture'}});
      if(request.method==='config/read') {
        fake.emitMessage({id:request.id,result:{config:{cli_auth_credentials_store:'file'},
          layers:[{name:{type:'user',file:path.join(home,'config.toml')}}]}});
      }
      if(request.method==='getAuthStatus') fake.emitMessage({id:request.id,result:{authToken:'does-not-match'}});
    };
    return fake;
  }});
  t.after(()=>{bridge?.stop();socket?.close();relay.close();fs.rmSync(home,{recursive:true,force:true});});
  bridge=startBridge({printPairingQr:false,config:{relayUrl:'ws://127.0.0.1:'+relay.address().port,
    pushServiceUrl:'',refreshEnabled:false,keepMacAwakeEnabled:false,codexEndpoint:'',desktopIpcSocketPath:''}});
  await waitFor(()=>socket?.readyState===WebSocket.OPEN);
  let id=0;
  async function rpc(action, params={}) {
    const requestId='auth-'+(++id);
    socket.send(JSON.stringify({id:requestId,method:'account/profiles/'+action,params}));
    return waitForMessage(replies,reply=>reply.id===requestId);
  }
  const list=await rpc('list');
  assert.equal(list.result.managedBy,'remodex');
  const profile=list.result.profiles[0];
  const selected={profile:'1',revision:profile.revision};
  assert.equal((await rpc('reset-card',{...selected,revision:'0:0',creditId:'fake-card'})).error.data.errorCode,'PROFILE_CHANGED');
  socket.send(JSON.stringify({id:'raw-consume',method:'account/rateLimitResetCredit/consume',params:{creditId:'fake-card'}}));
  const guarded = await waitForMessage(replies, reply => reply.id === 'raw-consume');
  assert.equal(guarded.error.data.errorCode,'reset_confirmation_required');
  assert.equal((await rpc('check',selected)).result.credentialValidity,'not_verified');
  assert.equal((await rpc('status')).result.profiles[0].active,false);
  assert.equal((await rpc('refreshToken',{...selected,revision:'0:0'})).error.data.errorCode,'PROFILE_CHANGED');
  const history = (await rpc('refresh-history')).result;
  assert.equal(history.records[0].errorCode, 'PROFILE_CHANGED');
  const detail = (await rpc('refresh-history', {operationId: history.records[0].id})).result.record;
  assert.equal(detail.diagnostic.code, 'PROFILE_CHANGED');
  assert.equal(detail.status, 'failed');
  assert.equal((await rpc('import',{...selected,sourcePath:path.join(home,'auth.json')})).error.data.errorCode,'IMPORT_SOURCE_NOT_ALLOWED');
  const exported=await rpc('export',selected);
  assert.ok(exported.result.path.startsWith(path.join(home,'auth-profiles','maintenance')));
  assert.equal(fs.readFileSync(exported.result.path,'utf8'),credential('saved'));
  assert.ok(!JSON.stringify(replies).includes('synthetic-'));
  assert.ok(!JSON.stringify(replies).includes('header.'));
});

test("paired host metrics come from the bridge before any Codex initialization", async t => {
  const relay = new WebSocket.Server({port:0});
  await new Promise(resolve => relay.once("listening", resolve));
  let socket;
  const replies = [];
  relay.on("connection", peer => {
    socket = peer;
    peer.on("message", bytes => replies.push(JSON.parse(bytes.toString())));
  });
  const codex = createFakeCodexTransport();
  const {startBridge} = loadBridgeWithTestDoubles({createCodexTransportImpl: () => codex});
  const bridge = startBridge({printPairingQr:false, config:{
    relayUrl:`ws://127.0.0.1:${relay.address().port}`, pushServiceUrl:"", keepMacAwakeEnabled:false,
    refreshEnabled:false, codexEndpoint:"ws://test",
  }});
  t.after(() => { bridge.stop(); socket?.close(); relay.close(); });
  await waitFor(() => socket?.readyState === WebSocket.OPEN);
  const method = "remodex/host/systemInfo";
  socket.send(JSON.stringify({id:"host", method, params:{cwd:os.tmpdir()}}));
  const {result} = await waitForMessage(replies, reply => reply.id === "host");
  assert.equal(result.hostname, os.hostname());
  assert.ok(result.cpu.cores.some(core => Number.isInteger(core.percent)));
  assert.equal(result.disk.directory, os.tmpdir());
  assert.ok(result.disk.total > 0);
  socket.send(JSON.stringify({id:"invalid-host", method, params:{cwd:"relative"}}));
  const {error} = await waitForMessage(replies, reply => reply.id === "invalid-host");
  assert.equal(error.data.stage, method);
  assert.equal(error.data.diagnostic.type, "TypeError");
  assert.equal(codex.sent.some(request => request.method === method), false);
});

test('paired message editor uses native revert and preserves upstream rejection diagnostics', async t => {
  const root=fs.mkdtempSync(path.join(os.tmpdir(),'remodex-edit-router-'));
  const previous=process.env.REMODEX_DEVICE_STATE_DIR;
  process.env.REMODEX_DEVICE_STATE_DIR=root;
  const relay=new WebSocket.Server({port:0});await new Promise(r=>relay.once('listening',r));
  let socket,bridge,fake,rejectStart=true;
  let turns=[{id:'old',status:'completed'},{id:'latest',status:'completed'}];
  const replies=[],mutations=[];
  relay.on('connection',s=>{socket=s;s.on('message',v=>replies.push(JSON.parse(v.toString())));});
  const {startBridge}=loadBridgeWithTestDoubles({createCodexTransportImpl(){
    fake=createFakeCodexTransport();const send=fake.send.bind(fake);
    fake.send=raw=>{send(raw);const m=JSON.parse(raw);let result;
      if(m.method==='initialize')result={userAgent:'edit-fixture'};
      if(m.method==='thread/resume')result={thread:{id:'thread'},model:'fixture-model',reasoningEffort:'medium'};
      if(m.method==='thread/queue/list')result={data:[]};
      if(m.method==='thread/turns/list')result={data:turns.slice().reverse()};
      if(m.method==='thread/items/list')result={data:[{item:{type:'userMessage',id:'user-'+m.params.turnId,content:[{type:'text',text:'original',text_elements:[]}]}}]};
      if(m.method==='thread/revert'){mutations.push(m.method);turns=turns.filter(t=>t.id!=='latest');result={thread:{id:'thread'}};fake.emitMessage({method:'thread/reverted',params:{threadId:'thread'}});}
      if(m.method==='turn/start'){
        mutations.push(m.method);
        if(rejectStart){fake.emitMessage({id:m.id,error:{code:-32602,message:'fixture model denied',data:{reason:'model_denied'}}});return;}
        assert.equal(m.params.input[0].text,'corrected');assert.equal(m.params.model,'fixture-model');result={turn:{id:'replacement'}};
      }
      if(result)fake.emitMessage({id:m.id,result});
    };return fake;
  }});
  t.after(()=>{bridge?.stop();socket?.close();relay.close();if(previous===undefined)delete process.env.REMODEX_DEVICE_STATE_DIR;else process.env.REMODEX_DEVICE_STATE_DIR=previous;fs.rmSync(root,{recursive:true,force:true});});
  bridge=startBridge({printPairingQr:false,config:{relayUrl:'ws://127.0.0.1:'+relay.address().port,pushServiceUrl:'',refreshEnabled:false,keepMacAwakeEnabled:false,codexEndpoint:'ws+unix:///tmp/edit-fixture.sock:/',desktopIpcSocketPath:''}});
  await waitFor(()=>socket?.readyState===WebSocket.OPEN);
  socket.send(JSON.stringify({id:'edit-init',method:'initialize',params:{clientInfo:{name:'codexmobile_android'}}}));
  await waitForMessage(replies,m=>m.id==='edit-init');
  socket.send(JSON.stringify({id:'prepare-edit',method:'remodex/message/prepareEdit',params:{threadId:'thread',turnId:'latest',itemId:'user-latest'}}));
  const prepared=await waitForMessage(replies,m=>m.id==='prepare-edit');assert.deepEqual(prepared.result.texts,['original']);
  const params={...prepared.result,texts:['corrected'],requestId:require('node:crypto').randomUUID()};
  socket.send(JSON.stringify({id:'submit-edit',method:'remodex/message/editResend',params}));
  const rejected=await waitForMessage(replies,m=>m.id==='submit-edit');
  assert.equal(rejected.error.code,-32602);assert.equal(rejected.error.data.stage,'reverted');
  assert.equal(rejected.error.data.reason,'model_denied');assert.match(JSON.stringify(rejected.error.data.diagnostic),/fixture model denied/);
  assert(replies.some(m=>m.method==='thread/reverted'&&m.params.beforeTurnId==='latest'));
  rejectStart=false;
  socket.send(JSON.stringify({id:'retry-edit',method:'remodex/message/editResend',params}));
  assert.equal((await waitForMessage(replies,m=>m.id==='retry-edit')).result.status,'accepted');
  assert.deepEqual(mutations,['thread/revert','turn/start','turn/start']);
});


test('phone catalog sync uses authenticated bridge identity and never reaches Codex', async t => {
  const root=fs.mkdtempSync(path.join(os.tmpdir(),'remodex-phone-catalog-'));
  const previous=process.env.REMODEX_DEVICE_STATE_DIR;
  process.env.REMODEX_DEVICE_STATE_DIR=root;
  const relay=new WebSocket.Server({port:0});await new Promise(r=>relay.once('listening',r));
  let socket,bridge,handshake;
  const replies=[],fake=createFakeCodexTransport();
  relay.on('connection',s=>{socket=s;s.on('message',v=>replies.push(JSON.parse(v.toString())));});
  const {startBridge}=loadBridgeWithTestDoubles({createCodexTransportImpl:()=>fake,
    secureTransportImpl(options){handshake=()=>options.onSecureSessionReady({phoneDeviceId:'fixture-phone',handshakeMode:'resume',keyEpoch:1});return createPlaintextSecureTransport();}});
  t.after(()=>{bridge?.stop();socket?.close();relay.close();
    if(previous===undefined)delete process.env.REMODEX_DEVICE_STATE_DIR;else process.env.REMODEX_DEVICE_STATE_DIR=previous;
    fs.rmSync(root,{recursive:true,force:true});});
  bridge=startBridge({printPairingQr:false,config:{relayUrl:`ws://127.0.0.1:${relay.address().port}`,
    pushServiceUrl:'',keepMacAwakeEnabled:false,refreshEnabled:false,codexEndpoint:'ws+unix:///fixture.sock:/'}});
  await waitFor(()=>socket?.readyState===WebSocket.OPEN);
  const method='remodex/aiSessions/catalog/sync',params={version:1,currentDeviceId:'mac-test',devices:[{deviceId:'mac-test',name:'当前电脑'}]};
  socket.send(JSON.stringify({id:'not-ready',method,params}));
  assert.equal((await waitForMessage(replies,r=>r.id==='not-ready')).error.data.diagnostic.code,'PHONE_NOT_CONNECTED');
  handshake();socket.send(JSON.stringify({id:'sync',method,params}));
  assert.equal((await waitForMessage(replies,r=>r.id==='sync')).result.currentDeviceId,'mac-test');
  const file=path.join(root,'ai-service-catalog.json');
  assert.equal(JSON.parse(fs.readFileSync(file)).connected,true);
  socket.send(JSON.stringify({id:'wrong',method,params:{...params,currentDeviceId:'different'}}));
  const error=(await waitForMessage(replies,r=>r.id==='wrong')).error;
  assert.equal(error.data.stage,method);assert.equal(error.data.diagnostic.code,'HOST_ID_MISMATCH');
  socket.send(JSON.stringify({method:'remodex/aiSessions/catalog/clear'}));
  await waitFor(()=>JSON.parse(fs.readFileSync(file)).connected===false);
  assert(!fake.sent.some(r=>r.method?.startsWith('remodex/aiSessions/')));
});


test("AGY phone routing keeps approvals, history, catalogs and diagnostics out of Codex", async t => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'remodex-agy-router-'));
  const previous = process.env.REMODEX_DEVICE_STATE_DIR;
  process.env.REMODEX_DEVICE_STATE_DIR = root;
  const relay = new WebSocket.Server({port: 0});
  await new Promise(resolve => relay.once('listening', resolve));
  let socket, bridge, fake, agy;
  const replies = [];
  relay.on('connection', value => {socket = value; value.on('message', raw => replies.push(JSON.parse(raw.toString())));});
  const {createAntigravityRuntime} = require('../src/antigravity-runtime');
  const {AntigravityAcpClient} = require('../src/antigravity-acp-client');
  const {acpError} = require('../src/acp-stdio-client');
  const {startBridge} = loadBridgeWithTestDoubles({createCodexTransportImpl() {
    fake = createFakeCodexTransport();
    const send = fake.send.bind(fake);
    fake.send = raw => {
      send(raw); const m = JSON.parse(raw);
      if (m.method === 'initialize') fake.emitMessage({id:m.id,result:{userAgent:'fixture'}});
      if (m.method === 'thread/list') fake.emitMessage({id:m.id,result:{data:[{id:'native-codex',cwd:__dirname,title:'same'}],nextCursor:null}});
    };
    return fake;
  }, createAntigravityRuntimeImpl(options) {
    agy = createAntigravityRuntime({...options, command:process.execPath, discover:false, desktopDataDir:null,
      createClient:() => new AntigravityAcpClient({command:process.execPath,args:[path.join(__dirname,'fixtures/acp-agent.js'),'permission']}),
      account:{models: async () => ({enabled:true,data:[]}), status:async () => {
        throw acpError('AGY_COMMAND_REJECTED','fixture denied','usage',Object.assign(new Error('upstream denied'),{code:403}),{providerCode:'ACCOUNT_DENIED'});
      }},
    });
    return agy;
  }});
  t.after(async () => {bridge?.stop(); await agy?.shutdown(); socket?.close();relay.close();
    if(previous === undefined) delete process.env.REMODEX_DEVICE_STATE_DIR; else process.env.REMODEX_DEVICE_STATE_DIR = previous;
    fs.rmSync(root,{recursive:true,force:true});});
  bridge = startBridge({printPairingQr:false,config:{relayUrl:`ws://127.0.0.1:${relay.address().port}`,
    pushServiceUrl:'',refreshEnabled:false,keepMacAwakeEnabled:false,codexEndpoint:'ws://test',desktopIpcLiveSyncEnabled:false}});
  await waitFor(() => socket?.readyState === WebSocket.OPEN);
  async function rpc(id,method,params={}) {
    socket.send(JSON.stringify({id,method,params}));
    return waitForMessage(replies,m=>m.id===id);
  }
  await rpc('agy-init','initialize',{clientInfo:{name:'codexmobile_android'}});
  const started = await rpc('agy-new','thread/start',{runtimeProvider:'antigravity',cwd:__dirname});
  assert.ok(!started.error, JSON.stringify(started));
  const id = started.result.thread.id;
  await rpc('agy-turn','turn/start',{threadId:id,input:[{type:'text',text:'same'}]});
  const approval = await waitForMessage(replies,m=>m.method==='item/commandExecution/requestApproval');
  const beforeReplay = replies.length;
  await rpc('agy-resume','thread/resume',{threadId:id,excludeTurns:true});
  assert.ok(replies.slice(beforeReplay).some(m=>m.id===approval.id && m.method===approval.method));
  socket.send(JSON.stringify({id:approval.id,result:{decision:'accept'}}));
  await waitForMessage(replies,m=>m.method==='turn/completed');
  assert.equal((await rpc('agy-history','thread/items/list',{threadId:id})).result.data[0].item.type,'userMessage');
  const catalog = await rpc('agy-list','thread/list',{limit:30});
  assert.ok(catalog.result.data.some(t=>t.id===id));
  assert.ok(catalog.result.data.some(t=>t.id==='native-codex'));
  const readCatalog = agy.listThreadCatalog;
  agy.listThreadCatalog = () => {throw acpError('STORAGE_FAILED','fixture catalog failed','load',new SyntaxError('bad state'));};
  const degraded = await rpc('agy-list-degraded','thread/list',{limit:30});
  assert.ok(degraded.result.data.some(t=>t.id===id));
  assert.equal(degraded.result.remodexRuntimeErrors.antigravity.cause.type,'SyntaxError');
  agy.listThreadCatalog = readCatalog;
  const error = (await rpc('agy-account','remodex/antigravity/account/read')).error;
  assert.equal(error.data.diagnostic.stage,'usage');
  assert.equal(error.data.diagnostic.cause.code,403);
  assert.equal(error.data.diagnostic.data.providerCode,'ACCOUNT_DENIED');
  assert.equal((await rpc('agy-edit','remodex/message/editResend',{threadId:id})).error.code,-32601);
  assert.equal(fake.sent.some(m=>m.params?.threadId===id || m.params?.runtimeProvider==='antigravity'),false);
});

test("phone thread/list discovers existing desktop AGY chats and history routes to the correct source", async t => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'remodex-agy-existing-'));
  const previous = process.env.REMODEX_DEVICE_STATE_DIR;
  process.env.REMODEX_DEVICE_STATE_DIR = root;
  const relay = new WebSocket.Server({port: 0});
  await new Promise(resolve => relay.once('listening', resolve));
  const replies = [];
  let socket, bridge, fake, agy;
  relay.on('connection', value => {socket = value; value.on('message', raw => replies.push(JSON.parse(raw.toString())));});
  const {createAntigravityRuntime} = require('../src/antigravity-runtime');
  const {AntigravityAcpClient} = require('../src/antigravity-acp-client');
  const fixture = path.join(root, 'native.json');
  fs.writeFileSync(fixture, JSON.stringify({sessions: [{sessionId:'native-existing', cwd:__dirname, title:'Same title', updatedAt:'2026-12-07T01:00:00Z',
    updates:[{sessionUpdate:'user_message_chunk',content:{type:'text',text:'desktop question'}},
      {sessionUpdate:'agent_message_chunk',content:{type:'text',text:'desktop answer'}}]}]}));
  const {startBridge} = loadBridgeWithTestDoubles({createCodexTransportImpl() {
    fake = createFakeCodexTransport();
    const send = fake.send.bind(fake);
    fake.send = raw => {
      send(raw); const m = JSON.parse(raw);
      if (m.method === 'initialize') fake.emitMessage({id:m.id,result:{userAgent:'fixture'}});
      if (m.method === 'thread/list') fake.emitMessage({id:m.id,result:{data:m.params?.sectionId
        ? [{id:'pinned-first',updatedAt:1},{id:'pinned-second',updatedAt:2}]
        : [{id:'native-codex',cwd:__dirname,title:'Same title'}],nextCursor:null}});
    };
    return fake;
  }, createAntigravityRuntimeImpl(options) {
    return agy = createAntigravityRuntime({...options, command:process.execPath, desktopDataDir:'antigravity', readNativeCatalog: async () => null,
      hiddenThreadIds:['antigravity:native-existing'],
      createClient:() => new AntigravityAcpClient({command:process.execPath,args:[path.join(__dirname,'fixtures/acp-history-agent.js'),fixture]})});
  }});
  t.after(async () => {bridge?.stop(); await agy?.shutdown(); socket?.close(); relay.close();
    if(previous === undefined) delete process.env.REMODEX_DEVICE_STATE_DIR; else process.env.REMODEX_DEVICE_STATE_DIR = previous;
    fs.rmSync(root,{recursive:true,force:true});});
  bridge = startBridge({printPairingQr:false,config:{relayUrl:`ws://127.0.0.1:${relay.address().port}`,
    pushServiceUrl:'',refreshEnabled:false,keepMacAwakeEnabled:false,codexEndpoint:'ws://test',desktopIpcLiveSyncEnabled:false}});
  await waitFor(() => socket?.readyState === WebSocket.OPEN);
  async function rpc(id,method,params={}) {
    socket.send(JSON.stringify({id,method,params})); return waitForMessage(replies,m=>m.id===id);
  }
  await rpc('init','initialize',{clientInfo:{name:'codexmobile_android'}});
  const catalog = (await rpc('list','thread/list',{limit:30})).result;
  assert.deepEqual(new Set(catalog.data.map(row=>row.id)), new Set(['native-codex','antigravity:desktop:native-existing']));
  const pinned = (await rpc('pinned','thread/list',{sectionId:'01984de2-8f74-7c91-a3b2-5c5e937cf318',sortKey:'section_position',sortDirection:'asc',limit:40})).result;
  assert.deepEqual(pinned.data.map(row=>row.id), ['pinned-first','pinned-second']);
  assert.equal(replies.filter(m=>m.method==='thread/deleted').length,1);
  await rpc('list-again','thread/list',{limit:30});
  assert.equal(replies.filter(m=>m.method==='thread/deleted').length,1);
  const id = 'antigravity:desktop:native-existing';
  const sectionId = '01984de2-8f74-7c91-a3b2-5c5e937cf318';
  assert.ok((await rpc('pin', 'thread/section/move', {threadId:id, sectionId})).result);
  const withPin = (await rpc('pinned-agy','thread/list',{sectionId,limit:40})).result;
  assert.deepEqual(withPin.data.map(row=>row.id), ['pinned-first','pinned-second',id]);
  assert.ok((await rpc('visit', 'remodex/antigravity/thread/visit', {threadId:id})).result.thread.recencyAt);
  assert.ok((await rpc('unpin', 'thread/section/move', {threadId:id,sectionId:null})).result);
  assert.deepEqual((await rpc('unpinned','thread/list',{sectionId,limit:40})).result.data.map(row=>row.id), ['pinned-first','pinned-second']);
  const history = (await rpc('history','thread/items/list',{threadId:id})).result;
  assert.equal(history.data[0].item.text,'desktop answer');
  assert.equal(history.data[1].item.content[0].text,'desktop question');
  assert.equal(fake.sent.some(m=>m.params?.threadId===id),false);
});
