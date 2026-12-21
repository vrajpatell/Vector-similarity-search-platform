# Authentication and authorization

vse authenticates HTTP requests with **API keys sent as bearer tokens** (RFC 6750) and authorizes
them with three **roles** and per-key **index patterns**. All checks happen in one place
(`io.vse.server.security.Security`) before a route does any work.

## Modes

| mode | how it is chosen | who may do what |
|---|---|---|
| `open` | default on a loopback host (`127.0.0.1`, `localhost`, `::1`), or `--security open` | everyone is an administrator |
| `api-key` | `--api-keys-file` (or `--security api-key`) | per key: role and index patterns |
| `read-only` | `--security read-only` | anyone may search, read and run bounded benchmarks; writes, index management and demo loading are refused with `403 read_only_exception`, even with credentials |

The server binds to `127.0.0.1` by default. **On any other address it refuses to start** unless
you choose a mode explicitly, so a server reachable from the network never accepts
unauthenticated writes by accident:

```
vse: refusing to listen on [0.0.0.0] without authentication. Set --api-keys-file ...
```

Every flag has an environment variable: `VSE_SECURITY`, `VSE_API_KEYS_FILE`, `VSE_HOST`.

## Roles and permissions

| permission | routes | reader | writer | admin |
|---|---|:-:|:-:|:-:|
| read | `_search`, `GET _doc`, `GET/HEAD /{index}`, `_stats`, `_count`, `_cat/indices`, `/_stats`, `/_metrics`, `_security/_authenticate` | ✓ | ✓ | ✓ |
| write | `PUT/POST/DELETE _doc`, `_bulk`, `_flush` | | ✓ | ✓ |
| manage | `PUT/DELETE /{index}`, `_forcemerge`, `POST /_demo/products`, `/_backup/*` | | | ✓ |
| bench | `/_bench`, `/_viz/hnsw/*` | | | ✓ |

Always public: `GET /`, `/_health`, `/_health/live`, `/_health/ready`, `/_cluster/health` and the
console's static files under
`/_ui/`. The console asks for a key when the API answers 401. It keeps the key in
`sessionStorage` for that tab only.

**Index patterns.** Each key lists patterns such as `["logs-*"]`, where `*` matches any run of
characters. A request on an index outside the key's patterns gets `403` *before* the index is
looked up, so a key cannot probe which other indices exist. `_cat/indices`, `/_stats` and `/_metrics` list
only the indices the key may read.

**Responses.** A missing or invalid key returns `401` with `WWW-Authenticate: Bearer realm="vse"`.
A valid key without the permission or index returns `403 security_exception`.

## Managing keys

Keys are 256-bit random tokens. The keys file stores only their SHA-256 digests, so the file is
not itself a secret. Still keep it outside the repository and readable only by the server. Mint
a key with:

```bash
java -cp target/vse.jar io.vse.server.security.ApiKeys ingest writer 'products*'
```

It prints the key once and the entry to add to the file:

```json
{"keys": [
  {"name": "ingest", "role": "writer", "indices": ["products*"], "sha256": "<64 hex digits>"},
  {"name": "ops",    "role": "admin",  "indices": ["*"],         "sha256": "<64 hex digits>"}
]}
```

Store the key itself in your secret manager. To revoke a key, remove its entry and restart the
server. Rotation means adding the new entry, moving clients over, then removing the old one.

What the server does with credentials:

- It accepts keys only in the `Authorization` header, never in URLs or query strings.
- It compares digests in constant time and checks every entry.
- Log lines name the key (`name`) and the route; they never contain the key, its digest or the
  header.

Malformed files stop startup: a missing name, a duplicate name or digest, an unknown role, or a
value that is not a 64-hex digest (for example a plaintext key pasted by mistake).

## Transport security

vse speaks plain HTTP. Bearer tokens must not cross an untrusted network in clear text: terminate
TLS in front of vse (a reverse proxy, a load balancer or a service mesh) and keep vse itself bound
to a private address.

## Demo data and replacement safety

`POST /_demo/products` needs `manage`, and the server checks it before reading the body. The
loader:

1. Validates every parameter (name, `n`, `dims`, `type`) before touching any index.
2. Refuses with `409` if the target index exists, unless the request sends `"replace": true`.
3. Builds the catalogue in a staging index (`<name>.staging-<random>`) and swaps it in only once
   it is complete. Until then the old index stays searchable, and a failed load deletes only the
   staging index.
4. On a persistent engine, moves the old directory aside (`data/replaced/`) before the swap and
   moves it back if the swap fails. It deletes the old directory only after the new index is
   open.

A crash in the middle leaves either a `*.staging-*` index or a `data/replaced/` directory. The
server never deletes either on its own; it logs them at startup.

## Limitations

- One key file per server; changes need a restart.
- No per-document security, no audit log beyond the server log, no TLS in the server itself.
- `open` mode exists for local development and private networks; do not expose it.
