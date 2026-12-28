# cedar-artifact-rest-mcp

An MCP server that manages CEDAR **artifacts** — templates, elements, fields, instances, and standalone value constraints —
through the CEDAR [**resource-server REST API**](https://resource.metadatacenter.org/api/). It is the I/O counterpart to
[`cedar-artifact-mcp`](../cedar-artifact-mcp). That one builds, converts, and validates artifacts
in memory; this one persists them to, and fetches them from, a live CEDAR server.

It deliberately covers **only the artifact corner** of that REST API — create / fetch / update /
delete / validate for templates, elements, fields, instances, and standalone value constraints. The rest of the CEDAR REST
surface — folders, search, users, groups, permissions, categories — is **out of scope** (hence the
name; see [DESIGN.md](./DESIGN.md)). It is not, and is not meant to be, a full CEDAR REST client.

See [DESIGN.md](./DESIGN.md) for the principles and scope, and the
[CEDAR MCP Servers Roadmap](https://github.com/metadatacenter/cedar-development/blob/develop/ops/MCP-ROADMAP.md) for
deferred work.

## Example workflow

A typical session looks like the following — natural-language prompts the user gives the LLM,
which it translates into REST MCP tool calls against a live CEDAR server. This MCP is the
**persistence half** of the pipeline — author and shape an artifact in memory with
[`cedar-artifact-mcp`](../cedar-artifact-mcp), then hand it here to validate, save, fetch, update,
or remove it.

Artifacts travel as YAML. The CEDAR server reads and writes both YAML and JSON, so a body goes to
it exactly as the caller wrote it and a response comes back in the serialization the caller asked
for — YAML unless they pass `format: json`. Nothing is converted along the way, which is why the
YAML below is what actually crossed the wire rather than a rendering of something else.

Assume the LLM already has a Patient Study template in hand, authored with `cedar-artifact-mcp`
(shown in the minimal YAML authoring form). It names no artifact yet: CEDAR assigns identity when
the template is created.

```yaml
type: template
name: "Patient Study"
children:
  - key: "Patient Name"
    type: text-field
    name: "Patient Name"
  - key: "Age"
    type: numeric-field
    name: "Age"
    datatype: xsd:int
```

*Check it against CEDAR's validator before I save it.*

```json
{"validates":"true","warnings":[],"errors":[]}
```

`validate_artifact` posts the template to the server's authoritative validator and returns its
report. Nothing is created — it is a dry run, usable on any artifact including ones pulled from
elsewhere.

*Save it to CEDAR.*

```yaml
type: template
name: "Patient Study"
id: "https://repo.metadatacenter.org/templates/74533fe4-d182-419e-bde5-30829f48dc41"
children:
  - key: "Patient Name"
    type: text-field
    name: "Patient Name"
  - key: "Age"
    type: numeric-field
    name: "Age"
    datatype: xsd:int
```

`create_template` returns a compact, read-only rendering of what CEDAR stored. It retains the
template's root identity while omitting child artifact IDs, property IRIs, provenance, version,
status, and model version. CEDAR did mint those omitted values; ask for full YAML before an edit.

*Fetch it back.*

`get_template` with that IRI returns the same compact display document by default. For an edit,
call it with `compact: false`, edit that full YAML, and pass the full result to `update_template`;
pass `format: json` when something downstream needs CEDAR's JSON-LD instead.

*Create an instance called Patient Study for Alice, with Patient Name = Alice and Age = 30.*

The LLM builds the instance with `cedar-artifact-mcp` against the stored template — sparse, naming
only what it holds:

```yaml
type: instance
name: "Patient Study"
isBasedOn: "https://repo.metadatacenter.org/templates/74533fe4-d182-419e-bde5-30829f48dc41"
children:
  Patient Name:
    value: "Alice"
  Age:
    datatype: xsd:int
    value: "30"
```

and `create_instance` writes it:

```yaml
type: instance
name: "Patient Study"
id: "https://repo.metadatacenter.org/template-instances/cba3c72a-ff4f-40ff-bf54-411d259d63cc"
isBasedOn: "https://repo.metadatacenter.org/templates/74533fe4-d182-419e-bde5-30829f48dc41"
children:
  Patient Name:
    value: "Alice"
  Age:
    datatype: xsd:int
    value: "30"
```

The server completed the instance against its template before storing it — a stored instance's JSON
has to carry every field the template declares, and YAML cannot write an empty one — and renders it
back sparse on the way out. A caller sees neither step.

*Delete the template.*

```
Deleted template: https://repo.metadatacenter.org/templates/74533fe4-d182-419e-bde5-30829f48dc41
```

`delete_template` is irreversible; the tool description tells the LLM to confirm with the user
first.

## Tools

Each tool is a thin wrapper over one CEDAR **resource-server** REST endpoint — `get` / `create` /
`update` / `delete` for each of the five artifact kinds, plus server-side validation. The five
kinds differ only by endpoint path, so the tools are generated per kind and behave identically
within an operation; they're documented once per operation below. An artifact travels in the
serialization it was written in and comes back in the one the caller asked for (see
[DESIGN.md](./DESIGN.md) Principle 3): YAML by default, JSON with `format: json`. A non-2xx server
response is surfaced as an error result carrying the status and body (errors are content, never
thrown).

| Group | Tools |
|---|---|
| Fetch | `get_template` · `get_element` · `get_field` · `get_instance` · `get_value_constraint` |
| Create | `create_template` · `create_element` · `create_field` · `create_instance` · `create_value_constraint` |
| Update | `update_template` · `update_element` · `update_field` · `update_instance` · `update_value_constraint` |
| Delete | `delete_template` · `delete_element` · `delete_field` · `delete_instance` · `delete_value_constraint` |
| Validate | `validate_artifact` |
| Diagnostics | `ping` |

**Conventions.** Supply a type-qualified selector such as `templates/<uuid>` or the artifact's
full CEDAR `@id` IRI. The client emits `/templates/<uuid>` for canonical UUID identities and keeps
legacy `.net` or foreign-host identities absolute. URL-encoding is handled for you, and an
identifier holding a control character or a `.` or `..` path segment is refused. Document
identities remain full IRIs, including when updating through a short selector. Discovery (search,
folder listing) is **out of scope**: fetch what you can name, or what a `create` just returned.

### `get_{template,element,field,instance,value_constraint}(id)`

Fetches an artifact by its `type/uuid` selector or full `@id` IRI (`GET /{type}/{uuid}`). Returns the
artifact as compact, read-only YAML by default. It retains the root ID but omits nested artifact
IDs and repository metadata. Fetch with `compact: false` before editing; pass `format: json` for
JSON-LD.

### `create_{template,element,field,instance,value_constraint}(artifact, folder_id?)`

Creates a new artifact on the server (`POST /{type}` or `POST /{type}?folder_id=...`), placed in
your home folder unless `folder_id` (`folders/<uuid>` or full folder `@id` IRI) is supplied.
**Writes to the server.** Top-level identity is stripped from the body so the **server** mints the
artifact's own `@id` (and any missing child identifiers), while authored child property IRIs travel
verbatim in the request. Returns a compact rendering carrying only the root ID. A YAML body needs no `version` or `status`; the server defaults them to `0.0.1` and `draft`.
A JSON body must carry both (see DESIGN.md). A sparse instance is completed by the server, so lean
YAML is all a caller has to write.

### `update_{template,element,field,instance,value_constraint}(id, artifact)`

Updates an existing artifact (`PUT /{type}/{id}`). **Writes to the server.** The `id` argument and
the body's `@id` must agree; unlike `create`, the artifact's own identity is kept. Returns the
stored artifact, re-read after the write — the `PUT` itself answers with the artifact's folder
record rather than the artifact. The returned YAML is compact and read-only; fetch with
`compact: false` before another update.

### `delete_{template,element,field,instance,value_constraint}(id)`

Permanently deletes an artifact by IRI (`DELETE /{type}/{id}`). **Destructive and irreversible** —
confirm with the user before calling. Returns a confirmation on success.

### `get_{template,element,field,instance,value_constraint}_details(id)`

Returns the resource-server metadata record (`GET /{type}/{id}/details`, JSON): folder path,
ownership, permissions, timestamps, publication state, and counts. Read-only.

### `get_{template,element,field,instance,value_constraint}_report(id)`

Returns the resource-server report (`GET /{type}/{id}/report`, JSON) for the artifact. Read-only.

### `get_{template,element,field,value_constraint}_versions(id)`

Lists all versions in the artifact's version series (`GET /{type}/{id}/versions`, JSON). Available
for the four versioned schema artifact kinds (not instances). Read-only.

### `validate_artifact(artifact)`

Validates an artifact through `POST /artifact-validations/{resource_type}` and returns the
server's report unchanged. The tool reads the YAML `type` or JSON `@type`. A field bound
to a constraint still uses field validation. A standalone `value-constraint` uses its own
validation endpoint on servers that support it. Supply JSON or full or minimal YAML for
standalone constraints. The server checks permissions and stores nothing. Definition writes depend
on server policy. Bind a field with `constraint: {id: <published revision IRI>, version: <exact version>}`.
Keep field wording and defaults local and omit inline YAML rules. Fetch the stored template as
JSON for a form that needs the effective rules.

### `ping(message)`

Echoes `message` back, confirming the MCP server is reachable. Does **not** contact the CEDAR
server (needs no API key) — a pure liveness check.

## Configuration

Set in the MCP client's config (e.g. `~/.claude.json`), never in source or chat:

```json
"cedar-artifact-rest": {
  "command": "/usr/bin/java",
  "args": ["-jar", "/path/to/cedar-artifact-rest-mcp/target/cedar-artifact-rest-mcp.jar"],
  "env": {
    "CEDAR_API_KEY": "apiKey <your-key>",
    "CEDAR_BASE_URL": "https://resource.metadatacenter.org"
  }
}
```

- `CEDAR_API_KEY` — required for any live call (bare or `apiKey `-prefixed).
- `CEDAR_BASE_URL` — defaults to production (`https://resource.metadatacenter.org`); point it at a
  local CEDAR stack for development. It must be an absolute `http` or `https` URL without user
  information, a query or a fragment.

Every request goes only to the scheme and authority of `CEDAR_BASE_URL`. A redirect is reported
as an error and never followed, so the key cannot travel to another origin. A whole exchange must
finish within 60 seconds, and a response body over 32 MiB is abandoned unread. The key is removed
from every error message and error body before the caller sees it.

## Build

```bash
mvn package          # builds the shaded jar and its stable target/cedar-artifact-rest-mcp.jar copy
mvn test             # unit tests (run against a fake HTTP transport; no live server needed)
mvn verify           # + integration tests over stdio, against a stub HTTP transport
```

### Testing Against a Real Server

The whole-stack smoke's REST tier drives this server against the local CEDAR stack. Its `mcp`
suite, in `cedar-development/ops/e2e/rest/suites/mcp.mjs`, starts `target/cedar-artifact-rest-mcp.jar`
over stdio as the first test user. It takes canned templates from the sibling `cedar-artifact-library`
checkout through `validate_artifact`, `create_template`, `get_template` and `delete_template`, and one
template through `update_template`. Each step is confirmed through the resource server. The suite
fails when the jar is older than its sources, so run `mvn package` before the smoke.
