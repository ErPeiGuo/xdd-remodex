const {failure} = require('./ai-session-rpc');
const string = (description, maxLength = 256) => ({type: 'string', minLength: 1, maxLength, description});
const hostId = string('Exact hostId from list_projects; never substitute another host.');
const threadId = string('Native Codex thread id on the specified host.');
const requestId = string('UUID for this operation. Reuse it for retries; query get_operation_status after a timeout.');
const model = string('Only supply an override when the user explicitly selects it. Otherwise inherit via sourceHostId/sourceThreadId.');
const source = {sourceHostId: hostId, sourceThreadId: threadId};
const location = {hostId, projectId: string('Exact projectId returned by list_projects; may be a registered ID or a host-bound directory ID.'), cwd: string('Existing absolute directory within the selected project; required for multiple roots.', 4096)};
const create = {...location, requestId, title: string('Explicit new title; not copied from the current thread.', 256),
  prompt: string('Only the user-authorized task description. Do not include parent chat history.', 65536), model, ...source};
const definitions = [
  ['list_hosts', 'List the authorized services in the live client catalog, their real host identities and connection status. currentHostId comes from explicit client selection, never the first host or local hostname. Offer host choices when selectionRequired; do not substitute an offline selected service.', {}, [], true],
  ['list_projects', 'Read-only union of registered Codex projects and existing session working directories on the selected hosts. Returns source, nativeProjectId, availability, cwd, Git status and completeness/errors; directory IDs are valid for create_thread. Offline hosts stay visible.', {hostId}, [], true],
  ['create_thread', 'Create an independent empty-history thread in the specified existing project and start its task. Never forks, creates a worktree, or falls back to another host/directory/model. Requires explicit user authorization to create a separate task.', create, ['hostId','projectId','requestId','title','prompt'], false],
  ['fork_thread', 'Inherit history only when the user explicitly asks to fork. Creates on the same source host, optionally starts the explicitly supplied prompt. Use create_thread for an independent task.',
    {...create, confirmInheritHistory: {type: 'boolean', const: true}}, ['hostId','projectId','requestId','title','sourceThreadId','confirmInheritHistory'], false],
  ['send_message_to_thread', 'Send a follow-up to an idle existing thread; preserve its model unless explicitly overridden. Refuses a running thread; never forks.',
    {hostId, threadId, requestId, prompt: create.prompt, model}, ['hostId','threadId','requestId','prompt'], false],
  ['get_thread_status', 'Read live state, latest turn and failure from the selected host. Does not resume, start or change the thread.',
    {hostId, threadId}, ['hostId','threadId'], true],
  ['get_operation_status', 'Query the durable creation/send receipt by requestId, including partial creation and ambiguous startup. Never automatically retries a mutation.',
    {hostId, requestId}, ['hostId','requestId'], true],
  ['stop_thread', 'Request interruption of the current task. Does not delete, revert, archive or undo files. Query status to confirm it stopped.',
    {hostId, threadId, turnId: string('Optional expected current turn; refuse if it changed.')}, ['hostId','threadId'], false],
];
const TOOLS = definitions.map(([name, description, properties, required, readOnlyHint]) => ({name, description,
  inputSchema: {type: 'object', properties, required, additionalProperties: false},
  annotations: {readOnlyHint, destructiveHint: !readOnlyHint, openWorldHint: true}}));

function validate(name, args) {
  const tool = TOOLS.find(t => t.name === name);
  if (!tool) throw failure('TOOL_UNAVAILABLE', `Unknown Remodex tool: ${name}. Use tools/list to inspect the complete set.`);
  if (!args || typeof args !== 'object' || Array.isArray(args)) throw failure('INVALID_ARGUMENT', 'Arguments must be an object.');
  for (const key of tool.inputSchema.required) if (!Object.hasOwn(args, key)) throw failure('INVALID_ARGUMENT', `Missing ${key}.`);
  for (const [key, value] of Object.entries(args)) {
    const rule = tool.inputSchema.properties[key];
    if (!rule || typeof value !== rule.type || (rule.type === 'string' && (!value.trim() || value.length > rule.maxLength)) ||
        (rule.const !== undefined && value !== rule.const)) throw failure('INVALID_ARGUMENT', `Invalid ${key}.`);
  }
  if (args.sourceHostId && !args.sourceThreadId) throw failure('INVALID_ARGUMENT', 'sourceHostId requires sourceThreadId.');
  if (name === 'fork_thread' && args.sourceHostId && args.sourceHostId !== args.hostId)
    throw failure('CROSS_HOST_FORK_UNSUPPORTED', 'Forking history across hosts is unsupported; choose the actual source host.');
  return args;
}
module.exports = {TOOLS, validate};
