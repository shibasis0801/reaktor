# Reaktor tool adapters

`ToolNode` owns tool definitions and suspending handlers inside a Reaktor graph.
`ToolAdapter` extends the framework's `Adapter<ToolNode>`. `McpAdapter` translates
JSON-RPC requests and results; `WebMcpAdapter` registers the same definitions with
`document.modelContext`. Neither adapter supplies product authorization.

```mermaid
flowchart LR
    MCP["MCP host"] --> MA["McpAdapter"]
    Browser["Browser agent"] --> WA["WebMcpAdapter"]
    MA --> TA["ToolAdapter"]
    WA --> TA
    TA --> Node["Graph-owned ToolNode"]
    Node --> Handlers["Shared definitions and handlers"]
    Handlers --> PF["Pagefind search and filters"]
    Handlers --> App["Application tools"]
```

Keep schemas, descriptions, handlers and effect metadata in `ToolDefinition` and
`Tool`. Add another protocol by deriving a `ToolAdapter`; its responsibility is
registration and protocol conversion. The graph owns execution and disposal.
MCP transports call the suspending `McpAdapter.handle` method, allowing their own
request cancellation to reach the handler. Transport-specific cancellation
notifications and authentication remain the transport host's responsibility.

```kotlin
val tools = ToolNode(graph, listOf(
    Tool(ToolDefinition("status", "Read status", readOnly = true)) {
        ToolResult(buildJsonObject { put("status", "ready") })
    }
))
graph.attach(tools)
val mcp = McpAdapter(tools, "example", "1.0")
val response = mcp.handle(requestBody)
```

Graph detachment closes the node and both adapters. Caller cancellation, browser
execution signals, and adapter closure cancel active handlers. A handler failure
becomes an MCP tool error or an explicit WebMCP error value. `ToolResult.content`
preserves MCP image and other content blocks. The existing synchronous
`ReaktorMcpServer` and resource APIs remain available.

The `reaktor-mcp` TypeScript package bridges browser callbacks into this Kotlin
tool node. Create a site graph using this library's exported runtime:

```ts
import { createBrowserToolGraph, WebMcpAdapter } from 'reaktor-mcp';
import { loadPagefind, pagefindTools } from 'reaktor-mcp/pagefind';

const graph = createBrowserToolGraph('documentation');
const tools = new WebMcpAdapter(graph,
  pagefindTools(() => loadPagefind('/docs/pagefind/pagefind.js')));
await tools.register(); // false when the browser does not expose WebMCP
// graph.close() when the site host unmounts
```

Separately linked Kotlin/JS libraries have their own branded classes and coroutine
runtimes. Do not pass a graph from another library's export into this facade.
The JS graph default dispatcher is also owned by its compiled runtime; it avoids
the coroutine library's shared `window` dispatcher cache. Navigation inherits its
graph's dispatcher and cancellation parent.
Manna's current web session owns a headless browser-tool graph alongside its UI
graph and closes both together. Kotlin Surface hosts can attach `ToolNode` directly
when the app and adapters are linked into the same runtime.

Pagefind is a tool provider: its search and filter handlers can also be called
through `handleMcp`. Search validates and bounds inputs, loads only the requested
result window, and returns plain excerpts, section URLs and source metadata.
Cancellation discards pending results; Pagefind's own search API does not expose
network cancellation. Use a same-origin index, or configure module CORS at its
host. Private content must stay behind the host's authorization policy.

The search tool accepts a query of at most 200 characters, up to 20 results, an
offset of at most 1,000 and bounded Pagefind filters. It returns plain excerpts
instead of inserting Pagefind's highlighted HTML. Metadata identifies the exact
document and corpus revisions used to build the index. Search and filter results
carry WebMCP's `untrustedContentHint`; tool annotations describe behavior and do
not grant authority.

`reaktor-mcp/pagefind/build` provides Node-only `buildPagefind` and
`documentationRecords` helpers. The latter selects explicitly public documents
and preserves document IDs, section IDs, content revisions, corpus revisions,
verification and sources. Call `closePagefind()` after the build process has
finished using Pagefind. Runtime browser imports do not include the indexer.

Reaktordocs builds `/docs/pagefind/` from its public corpus. Manna builds a
same-origin copy at `/pagefind/docs/` using the sibling public corpus when present,
otherwise the published public corpus. Its build verifies each document's
identity and revision. Rebuild the docs corpus before rebuilding Manna after a
documentation change.

Manna exposes `manna_context` and `manna_navigate` alongside the two search tools.
Context contains the current page kind and declared page labels. Navigation
accepts declared pages with no record parameter. The browser tools are installed
for an active workspace session and disposed when that session closes. The
browser module loads only when `document.modelContext` exists.

Build Kotlin exports through `:reaktor-mcp:jsBrowserProductionLibraryDistribution`
before typechecking the TypeScript facade. Verify with `:reaktor-mcp:jvmTest`,
`:reaktor-mcp:jsNodeTest`, and `pnpm --dir reaktor-mcp/ts test`.
After producing the Kotlin exports, run `pnpm run pagefind:docs` and
`pnpm run test:webmcp` in Manna's `targets/appWeb`. The smoke test launches a
temporary Chrome profile with experimental web features enabled; it checks the
native API, a real Pagefind index, MCP parity, errors, cancellation and cleanup.
`pnpm exec playwright test tests/manna-webmcp.spec.ts` additionally checks the
signed-in application, page navigation and unregistering tools on logout. Set
`MANNA_WEBMCP_ORIGIN` to check a built preview or the deployed frontend; its API
requests are intercepted by the existing test workspace.

The implementation targets Chrome's current [imperative WebMCP API](https://developer.chrome.com/docs/ai/webmcp/imperative-api).
WebMCP registration does not establish that a given Chrome profile's built-in
Gemini panel is enabled to discover or invoke the tools.

## Reaktor+ on an admin computer

One selected supervised workspace owner supplies the machine's website service.
Enable it with the current `reaktor-agent workspace plus --dir /absolute/workspace`
distribution. The fixed discovery URL is
`http://127.0.0.1:9317/reaktor-plus/v1`. Manna and Reaktor Docs call it directly
from the admin's browser. An absent service means local Reaktor+ is unavailable;
it does not establish or revoke the website user's product permissions.

```ts
import { discoverReaktorPlus } from 'reaktor-mcp';

const client = await discoverReaktorPlus();
const requestId = crypto.randomUUID();
const answer = await client.ask('What is 17 times 23?', requestId);
```

Discovery admits exactly `https://manna.ac` and `https://reaktor.build`, returning
a separate in-memory credential for each origin and the fixed `/browser/mcp`
endpoint. It exposes only `inference.ask`. Browser code never receives the
workspace owner bearer. The browser may request
[local network permission](https://developer.chrome.com/blog/local-network-access).
Neither website asks the user to paste an endpoint or token.

Keep the request ID when reconnecting after a lost reply. The owner records the
question's SHA-256 before starting isolated Antigravity inference and retains its
answer in private owner state. A repeated ID returns that answer, a changed
question is refused, and an admitted request without a terminal receipt is
reported as unknown rather than started again. Discovery credentials rotate on
service restart, so reconnect before retrying with the original ID. The maximum
question length is 6,000 characters and one browser question runs at a time with
a 90-second runtime budget.

This first local admin path uses the operator's Antigravity account. Docs adds
only published public excerpts and checks the returned citations against its
corpus revision. Manna's local ask sends only the typed question. Product record
context, backend inference and hosted service credentials belong to the later
`IntelligenceApi` integration in the tooling unification HLD.

## Negotiated MCP behavior

| Feature | 2025-06-18 | 2025-11-25 | 2026-07-28 |
| --- | --- | --- | --- |
| Opening method | `initialize` | `initialize` | `server/discover` |
| Ping | Yes | Yes | Method unavailable |
| Tool reply | Content | Content | `complete`, `task` or `input_required` |
| Discovery | Cursor pages | Cursor pages | Cursor pages with server metadata |
| Resource events | Subscribe by URI | Subscribe by URI | URI or `subscriptions/listen` |
| HTTP progress | Progress token | Progress token | Progress token, including admitted checks |
| Request cancellation | By request ID | By request ID | By request ID |
| Task control | Unavailable | Unavailable | Get, update and cancel with a configured task owner |
| Human input | Advertised form | Advertised form | Input requests and opaque request state |
| Large reads | Text pages | Text pages | Text pages |

Unsupported legacy initialization offers fall back to 2025-11-25. Unknown per-request versions and conflicting
HTTP and JSON metadata produce protocol errors. A Streamable HTTP session opens with POST. Use the returned
`Mcp-Session-Id` for later POST requests, GET for the event stream, and DELETE to close the session.
Only `initialize` opens a session. The endpoint refuses a `server/discover` probe that carries no session id,
because 2026-07-28 clients keep no session. Those clients then fall back to `initialize`. Accept the probe only
once every request, including `subscriptions/listen`, works without a session id.
Only clients with an open event stream and advertised form support receive `elicitation/create`.
A proof-bound request needs a signed device receipt. The owner validates each decision and expiry.

Discovery uses descriptor format `reaktor.mcp/1`. The default limits are 50 entries and 64 KiB per list result,
768 UTF-8 bytes per description, and 64 KiB per resource page. Schemas stay intact. An oversized descriptor
returns an explicit error. The discovery metadata reports the active limits. A smaller positive `limit`
is optional. Send `nextCursor` as `cursor` with the original method and parameters. Restart from the first
page after a stale cursor error. For paged text, concatenate the returned text before decoding the document.
Hosts can also return private `answer://` references for large tool results. Follow each page's `next` URI
and verify the supplied digest after reassembly.

Progress is opt-in through `_meta.progressToken`. A request cancellation interrupts the active exchange
and detaches its progress stream. Use `tasks/cancel` for an admitted task. The owner decides which of its
runs can be cancelled. Disconnecting the event stream does not revoke an existing operation receipt.
