# cedar-artifact-rest-mcp

[![CI](https://github.com/metadatacenter/cedar-artifact-rest-mcp/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/metadatacenter/cedar-artifact-rest-mcp/actions/workflows/ci.yml)

An MCP server that manages CEDAR **artifacts** — templates, elements, fields, instances, and standalone value constraints —
through the CEDAR [**resource-server REST API**](https://resource.metadatacenter.org/api/). It is the I/O counterpart to
[`cedar-artifact-mcp`](https://github.com/metadatacenter/cedar-artifact-mcp). That one builds, converts, and validates artifacts
in memory; this one persists them to, and fetches them from, a live CEDAR server.

Use `search_resources` to find accessible resources by text, possible answers or filters.
Discovery is limited to read-only `GET /search`. Deep search, folder browsing, user and group
management, permissions and category management are outside this MCP's scope.

See [DESIGN.md](./DESIGN.md) for the principles and scope, and the
[CEDAR MCP Servers Roadmap](https://github.com/metadatacenter/cedar-development/blob/develop/ops/MCP-ROADMAP.md) for
deferred work.

## Example workflow

A typical session looks like the following — natural-language prompts the user gives the LLM,
which it translates into REST MCP tool calls against a live CEDAR server. This MCP is the
**persistence half** of the pipeline — author and shape an artifact in memory with
[`cedar-artifact-mcp`](https://github.com/metadatacenter/cedar-artifact-mcp), then hand it here to validate, save, fetch, update,
or remove it.

**Before writing**, call [`ping`](#pingmessage) with a short message such as `check`. Confirm that
the running process points at the intended CEDAR server. An unset or blank base URL selects
**production**.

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

The server completes a sparse YAML instance against the template named by `isBasedOn`.
Omit static fields, unanswered ordinary fields and empty entries in a repeating field.
Keep a cleared Boolean as `{datatype: xsd:boolean, value: null}`, including its position in a list.
A repeated element can retain an empty occurrence with `type: element-instance`.

An attribute-value field sits under `children` at its own key, and its mapping holds the
attributes by name. An attribute may not take a key that an answer or an element can have, such as
`value`, `id` or `type`. Preserve each attribute's `propertyIri`, even for an unanswered attribute. The template cannot restore a dynamic
attribute mapping, so both compact and full instance YAML carry it. For a template that
declares a `Custom Properties` group, an instance can look like this.

```yaml
type: instance
name: "Sample"
isBasedOn: "https://repo.metadatacenter.org/templates/10000000-0000-4000-8000-000000000001"
children:
  Custom Properties:
    color:
      propertyIri: "https://example.org/color"
      value: "red"
    size:
      propertyIri: "https://example.org/size"
```

*Delete the template.*

```
Deleted template: https://repo.metadatacenter.org/templates/74533fe4-d182-419e-bde5-30829f48dc41
```

`delete_template` is irreversible; the tool description tells the LLM to confirm with the user
first.

## Tools

The server registers **55 tools**. All five artifact kinds support create, fetch, update,
delete, details, reports and public visibility. The four versioned kinds also support versions,
publication, draft renumbering and next drafts. An artifact travels in the
serialization it was written in and comes back in the one the caller asked for (see
[DESIGN.md](./DESIGN.md) Principle 3): YAML by default, JSON with `format: json`. A non-2xx server
response is surfaced as an error result carrying the status and body (errors are content, never
thrown).

| Group | Tools |
|---|---|
| Search | `search_resources` |
| Fetch | `get_template` · `get_element` · `get_field` · `get_instance` · `get_value_constraint` |
| Create | `create_template` · `create_element` · `create_field` · `create_instance` · `create_value_constraint` |
| Update | `update_template` · `update_element` · `update_field` · `update_instance` · `update_value_constraint` |
| Delete | `delete_template` · `delete_element` · `delete_field` · `delete_instance` · `delete_value_constraint` |
| Details | `get_template_details` · `get_element_details` · `get_field_details` · `get_instance_details` · `get_value_constraint_details` |
| Reports | `get_template_report` · `get_element_report` · `get_field_report` · `get_instance_report` · `get_value_constraint_report` |
| Versions | `get_template_versions` · `get_element_versions` · `get_field_versions` · `get_value_constraint_versions` |
| Publish | `publish_template` · `publish_element` · `publish_field` · `publish_value_constraint` |
| Renumber draft | `renumber_template_draft` · `renumber_element_draft` · `renumber_field_draft` · `renumber_value_constraint_draft` |
| Next draft | `create_template_draft` · `create_element_draft` · `create_field_draft` · `create_value_constraint_draft` |
| Public visibility | `set_template_open` · `set_element_open` · `set_field_open` · `set_instance_open` · `set_value_constraint_open` |
| Value constraint use | `list_value_constraint_references` |
| Validate | `validate_artifact` |
| Diagnostics | `ping` |

**Conventions.** Supply a type-qualified selector such as `templates/<uuid>` or the artifact's
full CEDAR `@id` IRI. The client emits `/templates/<uuid>` for canonical UUID identities and keeps
legacy `.net` or foreign-host identities absolute. URL-encoding is handled for you, and an
identifier holding a control character or a `.` or `..` path segment is refused. Document
identities remain full IRIs, including when updating through a short selector. Use a search
result's artifact `@id` with the corresponding `get_*` tool to fetch its body.

### `search_resources`

Returns one page from `GET /search` as JSON text. All arguments are optional. Supply raw
strings, including literal `+`, `%`, `&` and `#`. The tool URL-encodes each value once.
Omit `q` to search by filters alone. An empty argument object requests the default page
of resources the caller can access. Numeric parameters take JSON integers up to 2,147,483,647
with a lower maximum of 500 for `limit`.

Plain words in `q` search names, descriptions and versions. Use `[pv]` to find fields and
value constraints by indexed possible answers, including synonyms, codes, CURIEs and IRIs.
Answers can come from explicit lists or local expansions of up to 1,000 terms. Use `[pv]=`
for a whole answer, exact code, CURIE or IRI. Quote multiword answers. The server parses
expressions with `AND`, `OR`, `NOT`, parentheses and the wildcards `*` and `?`.

Find fields and constraints with a matching answer and at most ten indexed answers.

```json
{"q":"[pv]smoker","resource_types":"field,value-constraint","max_values":10}
```

Find standalone constraints whose two answers are Yes and No.

```json
{"q":"[pv]=Yes AND [pv]=No","resource_types":"value-constraint","value_count":2}
```

Match a whole phrase or an exact identifier.

```json
{"q":"[pv]=\"Former Smoker\" OR [pv]=HP:0000003 OR [pv]=https://example.org/terms#C1"}
```

| Optional filter | Accepted input |
|---|---|
| `resource_types` | Comma-separated string of `folder`, `field`, `element`, `template`, `instance`, `value-constraint`. Omit for all types. |
| `datatype` | Restrict to value constraints. Use a comma-separated string of up to 20 distinct datatypes, each `iri` or a prefixed name such as `xsd:string`. |
| `value_count` | Exact positive integer count of indexed answers on a field or value constraint. Incompatible with either range bound. |
| `min_values`, `max_values` | Inclusive positive integer bounds. Supply either or both, with minimum ≤ maximum. |
| `category_id` | Full HTTP or HTTPS category identifier. Can be combined with sharing. |
| `sharing` | `shared-with-me` or `shared-with-everybody`. Omit or pass an empty string for all accessible resources. |
| `version` | `latest`, `latest-by-status` or `all` (default) for versioned resources. |
| `publication_status` | `bibo:draft`, `bibo:published` or `all` (default) for versioned resources. |
| `sort` | Comma-separated string of `name`, `lastUpdatedOnTS`, `createdOnTS`, `foldersFirst`. Prefix a field with `-` for descending order, e.g. `foldersFirst,-createdOnTS`. Omit to preserve search ranking. |
| `limit`, `offset` | Integer page size from 1 to 500 (default 100) and nonnegative integer rows to skip (default 0). The server enforces its configured result window for indexed searches. |

The tool returns the complete page unchanged, including `resources`, `totalCount`,
`currentOffset`, `nodeListQueryType` and any `paging` links. A summary may include `valueCount`
(the indexed answer count) and `matchedValues` (matching strings). Missing metadata stays
absent. To request another page, repeat the search with the next offset. The tool never
follows links or groups revisions.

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
For JSON schema artifacts supply both (see DESIGN.md). For an instance, the server completes
sparse YAML against its template. Supply a complete instance when sending JSON-LD.

### `update_{template,element,field,instance,value_constraint}(id, artifact)`

Updates an existing artifact (`PUT /{type}/{id}`). **Writes to the server.** The `id` argument and
the body's `@id` must agree; unlike `create`, the artifact's own identity is kept. Returns the
stored artifact, re-read after the write — the `PUT` itself answers with the artifact's folder
record rather than the artifact. The returned YAML is compact and read-only; fetch with
`compact: false` before another update.

`update_template` cannot change the schema of a draft that has instances. The server refuses such an
update with HTTP 409 and `errorReasonKey` `templateReferencedInInstances`, even when it only adds an
optional field. The answer counts every instance, and `numberOfHiddenInstances` counts those the
caller cannot read. Publish the template and apply the change to a new draft instead. An update that
leaves the schema alone, such as a new description, is saved as usual.

`allow_breaking_update: true` saves a change to existing fields and elements despite the instances,
which can become invalid. Confirm with the user before passing it. The server still refuses to add,
remove or replace a field or element.

### `delete_{template,element,field,instance,value_constraint}(id)`

Permanently deletes an artifact by IRI (`DELETE /{type}/{id}`). **Destructive and irreversible** —
confirm with the user before calling. Returns a confirmation on success.

### `get_{template,element,field,instance,value_constraint}_details(id)`

Returns the resource-server metadata record (`GET /{type}/{id}/details`, JSON): folder path,
ownership, permissions, timestamps, publication state, and counts. Read-only.

### `get_{template,element,field,instance,value_constraint}_report(id)`

Returns the resource-server report (`GET /{type}/{id}/report`, JSON) for the artifact. Read-only.

### `get_{template,element,field,value_constraint}_versions(id)`

Lists the versions the caller can read in the artifact's version series, newest first
(`GET /{type}/{id}/versions`, JSON). Available for the four versioned schema artifact kinds
(not instances). Read-only.

### Lifecycle

A template, element, field or value constraint begins as a draft. Publishing fixes its content
under a version number. A published version changes only through a successor, which begins as a
draft of its own.

1. `create_template` stores a draft, and `update_template` edits it. Once the draft has instances,
   its schema changes only through a new version.
2. `publish_template` publishes it at `1.0.0`. Its content can no longer change.
3. `create_template_draft` starts `1.1.0` from the published version, under a new identifier.
4. `update_template` and `publish_template` act on that new identifier.

Instances have no versions and are never published. Public visibility is separate from
publication. A draft can be public, and a published artifact stays private until it is opened.

### `publish_{template,element,field,value_constraint}(id, version)`

Publishes a draft (`PATCH /{type}/{id}/publication`). **Writes to the server and cannot be undone.**
A published version never returns to draft, and its content can never be edited. Confirm with the
user before calling. The artifact must be a draft, the latest version in its series and owned by the
caller. `version` must not be lower than the draft's own. The identifier does not change. Returns the
published artifact, re-read after the write.

| Status | Meaning |
|---|---|
| `400` | The artifact is already published, or the version is invalid or too low. |
| `403` | The caller does not own the artifact, or the deployment has disabled value constraint writes. |
| `409` | A later version exists. |
| `412` | The artifact changed while the tool was publishing it. Read it again before retrying. |
| `503` | A terminology source could not be verified. The draft is unchanged. |

### `renumber_{template,element,field,value_constraint}_draft(id, version)`

Changes the semantic version (`pav:version`) of a head draft without publishing it
(`PATCH /{type}/{id}/version` with `If-Match`). **Writes to the server.** Confirm with the user
before calling. The artifact must be a draft with no successor (the head of its version series),
and the caller must own it and have permission to update it. `version` must be three dot-separated
non-negative integers above `0.0.0` and strictly greater than any published predecessor's version
(check `get_*_versions`). The identifier, content and draft status do not change. Returns the
renumbered draft, re-read after the write.

| Status | Meaning |
|---|---|
| `400` | The version is invalid or not above the published predecessor's version, or the artifact is already published. |
| `403` | The caller does not own the artifact, lacks update permission, or the deployment has disabled value constraint writes. |
| `409` | The draft is not the head of its series (a successor exists) or another lifecycle transition conflicted. |
| `412` | The artifact changed while the tool was renumbering it. Read it again before retrying. |
| `428` | The request reached the server without an `If-Match` precondition. |

### `create_{template,element,field,value_constraint}_draft(id, version, folder_id, propagate_sharing?)`

Starts the next version of a published artifact (`POST /command/create-draft-artifact`). **Writes to
the server.** The draft is a new artifact with its own `@id`, and the published version is unchanged.
The source must be published, the latest version in its series and owned by the caller, who also needs
write access to the folder. `version` must be higher than the published one. A published version has at
most one successor, so a second call answers `409`. Use `get_*_versions` to find the draft that exists.

`folder_id` takes `folders/<uuid>` or a full folder `@id` IRI. To keep the draft beside its source,
take the last folder in `pathInfo` from `get_*_details`. The draft is unshared unless
`propagate_sharing` is `true`, which copies the source's sharing settings. Returns the new draft.

The server's command can also copy a template's instances into a new folder and accept an identifier
chosen by the caller. The tool offers neither. The first writes many artifacts from one call, and
the server assigns identifiers.

### `set_{template,element,field,instance,value_constraint}_open(id, open)`

Changes whether an artifact is public in OpenView (`PATCH /{type}/{id}` with `{"isOpen": …}`).
**Writes to the server and changes public visibility.** With `open: true`, anyone can read the
artifact without signing in. Confirm with the user before calling, and check an instance for personal
or confidential answers first. `open: false` withdraws access from then on. It cannot recall a copy
someone already made, and the artifact stays public while a folder that contains it is open.

The caller needs permission to manage OpenView on the artifact. `canMakeOpen` and `canMakeNotOpen` in
`get_*_details` report it. Returns the updated metadata record as JSON. The content, version and
publication status do not change.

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

Echoes the message and reports the running MCP build and the resource server configured at
startup. For example, a test server behind a path prefix might give this reply.

```text
pong: check (cedar-artifact-rest-mcp 1.0.3) CEDAR target: https://sandbox.example:9443 (explicit CEDAR_BASE_URL, non-root base path hidden)
```

The target shows the scheme, host and effective port (80 for HTTP or 443 for HTTPS if omitted).
It distinguishes the production default from an explicit URL and flags the production host even
when set explicitly. If a base path is hidden, check it privately in the client configuration.
Multiple deployments can share an origin. An invalid URL is reported without showing its value.
The configured API key is redacted even in the echo. Keep secrets out of the message.

Ping needs no key and makes no network requests or DNS lookups. It confirms the MCP is running
but cannot verify the deployment, connectivity or permissions. If the target is invalid,
unexpected or missing from the reply, stop before writing. Check the configuration and jar,
restart the MCP client to spawn a new process, then ping again.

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
- `CEDAR_BASE_URL` — defaults to production (`https://resource.metadatacenter.org`) when unset
  or blank. Point it at a local CEDAR stack for development. Use an absolute `http` or `https`
  URL with a host and an optional port from 1 to 65535. Omit user information, queries, fragments
  and literal `.` or `..` path segments. Ping reports an invalid target if Java cannot parse a
  server host or if an IPv6 address includes a local interface identifier.

**[Restart the MCP client](https://github.com/metadatacenter/cedar-development/blob/develop/ops/MCP-RUNBOOK.md#restart-after-rebuilds-or-configuration-changes)
after a configuration change or a jar rebuild**, and run `ping` again before writing.

Every request goes only to the scheme and authority of `CEDAR_BASE_URL`. A redirect is reported
as an error and never followed, so the key cannot travel to another origin. A whole exchange must
finish within 60 seconds, and a response body over 32 MiB is abandoned unread. The key is removed
from every error message and error body before the caller sees it.

## Build

```bash
# Java 21
./mvnw test                       # fake transport and loopback-only HTTP tests
./mvnw package                    # also build target/cedar-artifact-rest-mcp.jar
./mvnw verify                     # also test JSON-RPC over stdio
./mvnw clean verify -Pnullaway    # the same, with the null-safety check
```

`cedarcli build java` builds the jar too. The
[MCP servers runbook](https://github.com/metadatacenter/cedar-development/blob/develop/ops/MCP-RUNBOOK.md#build) covers
building, jar names and conventions for all four CEDAR servers.

### Testing Against a Real Server

The whole-stack smoke's REST tier drives this server against the local CEDAR stack. Its `mcp`
suite, in `cedar-development/ops/e2e/rest/suites/mcp.mjs`, starts `target/cedar-artifact-rest-mcp.jar`
over stdio as the first test user. It takes canned templates from the sibling `cedar-artifact-library`
checkout through `validate_artifact`, `create_template`, `get_template` and `delete_template`, and one
template through `update_template`. Each step is confirmed through the resource server. The suite
fails when the jar is older than its sources, so rebuild it before the smoke.
