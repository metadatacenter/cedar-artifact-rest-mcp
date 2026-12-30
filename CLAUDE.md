# For Claude (or any new contributor)

Start with these, in order:

1. **[README.md](./README.md)** — what this project is, how to build and run it, the tool
   inventory, configuration, and current status.
2. **[DESIGN.md](./DESIGN.md)** — the architectural principles. Read this *before* adding a tool,
   or you'll be tempted to put logic here that belongs in the calling LLM or in
   `cedar-artifact-mcp`. This MCP is a thin, honest conduit to the CEDAR REST API.
3. **[CEDAR MCP Servers Roadmap](https://github.com/metadatacenter/cedar-development/blob/develop/ops/MCP-ROADMAP.md)** — what is left to do, here and across the
   four servers. DESIGN.md states what is out of scope.
4. **[MCP Servers Runbook](https://github.com/metadatacenter/cedar-development/blob/develop/ops/MCP-RUNBOOK.md#shared-conventions)** — the conventions all four servers
   share: jar names, descriptions as documentation, secrets, standard output and errors.

After those, the code is self-explanatory. Patterns to mirror:

- **CRUD tools are generated, not hand-written.** The five artifact kinds differ only by path
  segment and tool noun (`ArtifactType`), so `ArtifactCrudTools.all(http)` builds the
  `get/create/update/delete`, details, report, version and lifecycle tools; the server registers
  them in a loop. Add a kind by extending
  the enum, not by writing four classes. One-off tools such as `search_resources` and
  `validate_artifact` each have a class returning an `ArtifactCrudTools.RegisteredTool`.
- **All network I/O goes through the `CedarHttp` seam.** Handlers never touch `HttpClient`
  directly — they call `http.request(...)`. This is what makes them unit-testable against a fake
  transport (see `CedarRestToolsTest`). Don't bypass it.
- **An artifact travels in the serialization it was written in.** The server reads and writes both
  YAML and JSON, so a body goes as it came and a response is asked for in the form the caller wants.
  Nothing is converted, a sparse instance included — the server completes that. `ArtifactCodec`
  owns every inspection of an artifact, and nothing here reads one into the model: keep it that way,
  or the `cedar-artifact-library` dependency comes back.
- **`create` leaves identity to the server; `update` preserves the `@id`.** See DESIGN.md
  Principle 4.
- **Errors are content** (DESIGN.md Principle 5): a non-2xx response is an `isError` result
  carrying the HTTP status and server body — never a thrown protocol error.
- **Mutating tools are flagged in their descriptions.** `delete_*` is destructive, `publish_*`
  cannot be undone and `set_*_open` changes public visibility. Their descriptions tell the LLM to
  confirm with the user. Be concrete about the `@id` behaviour and the danger of writes.
- **The API key goes only into the `Authorization` header.** `CedarConfig` reads it from
  `CEDAR_API_KEY`, and the redactor covers every reply.

## Testing

- **Default checks require no live server or credentials.** Test every handler with a fake
  `CedarHttp`. The security suite also checks outgoing requests on loopback. `./mvnw verify`
  exercises the packaged jar over stdio, including search against a loopback stub.
- **The whole-stack smoke drives the built jar against a real server.** The REST tier's `mcp`
  suite (`cedar-development/ops/e2e/rest/suites/mcp.mjs`) starts `target/cedar-artifact-rest-mcp.jar`
  over stdio as the first test user and takes templates through validate, create, get, update and
  delete on the local stack. It fails when the jar is older than its sources, so rebuild with
  `mvn package` before a smoke run.

## Build conventions

- Java 21 source/target.
- The shade plugin needs explicit filters to strip Jackson 2.x annotation classes bundled inside
  `cedar-model-library` / `cedar-model-validation-library` (they shadow the Jackson 3.x
  annotations the MCP SDK requires). See `pom.xml`; do not remove them.

## What's not in scope

This MCP manages **artifacts** through the resource server and supports read-only discovery
through `GET /search`. Deep search, folder browsing, and management of folders, categories,
users, groups and permissions are out of scope (DESIGN.md). Artifact
*construction*, conversion, and client-side validation live in `cedar-artifact-mcp`; the two
compose (build there, persist here). If you're tempted to add file I/O or model-building logic
here, stop — it belongs elsewhere.
