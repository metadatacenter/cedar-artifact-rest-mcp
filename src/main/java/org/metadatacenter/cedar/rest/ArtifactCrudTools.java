package org.metadatacenter.cedar.rest;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;
import org.jspecify.annotations.Nullable;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * Builds the CRUD tools — {@code get / create / update / delete} for each {@link ArtifactType} —
 * against a {@link CedarHttp}. The five artifact kinds differ only by path segment and tool noun,
 * so the tools are generated rather than written out as 20 near-identical classes; the server
 * registers them in a loop.
 *
 * <p>Conventions: artifact selectors use type/uuid; document IDs remain IRIs. An artifact travels in the
 * serialization the caller used and comes back in the one requested, YAML by default. Compact YAML
 * is a read-only display form; callers request full YAML before editing. The server reads and writes
 * YAML and JSON, so neither direction is transcoded here. {@code create} strips the identifier the
 * artifact arrived with, since the server mints it. Non-2xx responses surface the server's status
 * and body as an error result (errors are content).
 */
final class ArtifactCrudTools
{
  /**
   * The lean YAML value vocabulary shared by every tool that accepts a template instance.
   * Keep this as one block: create, update, and validate must teach the same wire shape.
   */
  static final String INSTANCE_VALUE_VOCABULARY =
      "\n\nChild values under 'children:', keyed by the template's child key:\n"
          + "  text, textarea, email, phone   value: Bob\n"
          + "  numeric                        datatype: xsd:int, value: 42\n"
          + "  boolean                        datatype: xsd:boolean, value: false (true or false unquoted, null for blank)\n"
          + "  duration                       datatype: xsd:duration, value: P1DT2H\n"
          + "  temporal                       datatype: xsd:date, value: 2026-05-04\n"
          + "  radio, checkbox, list          value: Option A   (one of the field's declared literals)\n"
          + "  controlled term, link, ext-*   id: <IRI>, label: disease   (IRI-valued, not a literal)\n"
          + "  language-tagged literal        value: Bob, language: en\n"
          + "  multi-instance field           a list of the above, e.g. [{value: one}, {value: two}]\n"
          + "  element                        children: {...}; multi-instance, a list of those\n"
          + "Two rules the template states and a generated instance must honour: a multi-instance "
          + "field's own minItems/maxItems (they differ per field — one may demand three entries while "
          + "its neighbour allows one), and static fields (section break, page break, rich text, image, "
          + "video) which carry no value at all and are omitted entirely.\n"
          + "An attribute-value field uses a top-level group alongside 'children:', named with the "
          + "template's field key. Each entry is keyed by the user-chosen attribute name and has the "
          + "literal field shape (value, with optional language); for example:\n"
          + "  Custom Properties:\n"
          + "    color:\n"
          + "      value: red\n"
          + "    size:\n"
          + "      value: large\n"
          + "Attribute values are literal-only: use value, not id.";

  /** A built tool paired with its handler, ready to hand to {@code McpServer...toolCall}. */
  record RegisteredTool(
      McpSchema.Tool tool,
      BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest, McpSchema.CallToolResult> handler) {}

  private ArtifactCrudTools() {}

  static List<RegisteredTool> all(CedarHttp http)
  {
    List<RegisteredTool> tools = new ArrayList<>();
    for (ArtifactType type : ArtifactType.values()) {
      tools.add(getTool(type, http));
      tools.add(createTool(type, http));
      tools.add(updateTool(type, http));
      tools.add(deleteTool(type, http));
      tools.add(detailsTool(type, http));
      tools.add(reportTool(type, http));
      if (type != ArtifactType.INSTANCE) {
        tools.add(versionsTool(type, http));
      }
    }
    tools.add(publishValueConstraintTool(http));
    tools.add(listValueConstraintReferencesTool(http));
    return tools;
  }

  // ---------------------------------------------------------------- get

  private static RegisteredTool getTool(ArtifactType type, CedarHttp http)
  {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("id", idProperty(type));
    properties.put("format", formatProperty());
    properties.put("compact", compactProperty());

    Map<String, Object> schema = ToolSchemas.object(properties, List.of("id"));

    McpSchema.Tool tool = McpSchema.Tool.builder("get_" + type.noun, schema)
        .title("Fetch a CEDAR " + type.noun + " from the server")
        .description(
            "Fetches a CEDAR " + type.noun + " from the CEDAR server by type/uuid or its full @id IRI. Returns the "
                + "artifact as compact, read-only YAML by default, or as JSON if you pass format: json. "
                + "Compact YAML keeps the root ID but omits nested artifact IDs and repository metadata. Pass "
                + "compact: false for the full form, which is the one an update must be given back. "
                + "Reproduce the returned artifact verbatim — do not drop id/@id lines or summarize."
                + authoringPointer(type))
        .build();

    BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest, McpSchema.CallToolResult> handler =
        (exchange, request) -> {
          Map<String, Object> args = args(request);
          String id = str(args, "id");
          if (id == null || id.isBlank())
            return error("id is required (type/uuid or the artifact's full @id IRI)");
          ArtifactFormat accept = wanted(args);
          boolean compact = compactWanted(args);
          CedarHttp.CedarResponse response;
          try {
            response = http.request("GET", readPath(type, id, accept, compact), null, null, accept);
          } catch (RuntimeException e) {
            return error(e.getMessage());
          }
          return response.isSuccess() ? success(response.body()) : serverError(response);
        };

    return new RegisteredTool(tool, handler);
  }

  // ---------------------------------------------------------------- create

  private static RegisteredTool createTool(ArtifactType type, CedarHttp http)
  {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("artifact", artifactProperty(type));
    properties.put("folder_id", folderIdProperty());
    properties.put("format", formatProperty());

    Map<String, Object> schema = ToolSchemas.object(properties, List.of("artifact"));

    McpSchema.Tool tool = McpSchema.Tool.builder("create_" + type.noun, schema)
        .title("Create a CEDAR " + type.noun + " on the server")
        .description(
            "Creates a new CEDAR " + type.noun + " on the CEDAR server (placed in your home "
                + "folder unless folder_id is supplied). Do not supply a top-level artifact "
                + "identifier: the server mints the artifact's @id (and any missing child "
                + "identifiers), and any top-level id the artifact carries is dropped before it is "
                + "sent; authored child property IRIs travel verbatim in the request. The created "
                + "artifact comes back as compact, read-only YAML, or as JSON only if you pass "
                + "format: json, carrying the identifiers the server assigned. WRITES to the "
                + "server. Supply the artifact inline as minimal or expanded YAML; JSON is also "
                + "accepted. Pass it verbatim, don't reformat." + uploadHint(type) + noHandBuiltJsonLd()
                + instanceValueVocabulary(type))
        .build();

    BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest, McpSchema.CallToolResult> handler =
        (exchange, request) -> {
          Map<String, Object> args = args(request);
          String text = str(args, "artifact");
          if (text == null || text.isBlank())
            return error("artifact is required and must not be blank");
          Upload upload;
          try {
            upload = prepareUpload(text, true);
          } catch (RuntimeException e) {
            return error("artifact could not be read as YAML or JSON: " + e.getMessage());
          }
          String createPath;
          try {
            createPath = createPath(type, args);
          } catch (IllegalArgumentException e) {
            return error(e.getMessage());
          }
          ArtifactFormat accept = wanted(args);
          CedarHttp.CedarResponse response;
          try {
            response = http.request("POST", createPath,
                upload.body(), upload.format(), accept);
          } catch (RuntimeException e) {
            return error(e.getMessage());
          }
          return response.isSuccess() ? created(type, http, accept, response) : serverError(response);
        };

    return new RegisteredTool(tool, handler);
  }

  // ---------------------------------------------------------------- update

  private static RegisteredTool updateTool(ArtifactType type, CedarHttp http)
  {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("id", idProperty(type));
    properties.put("artifact", artifactProperty(type));
    properties.put("format", formatProperty());

    if (type == ArtifactType.FIELD || type == ArtifactType.ELEMENT || type == ArtifactType.TEMPLATE) {
      properties.put("detach_bindings", Map.of(
          "type", "boolean",
          "default", false,
          "description",
          "Pass true only when intentionally detaching one or more _valueConstraintRef bindings from a draft "
              + type.noun + " so the server allows removing them (?detach_bindings=true)."));
    }
    Map<String, Object> schema = ToolSchemas.object(properties, List.of("id", "artifact"));

    McpSchema.Tool tool = McpSchema.Tool.builder("update_" + type.noun, schema)
        .title("Update a CEDAR " + type.noun + " on the server")
        .description(
            "Updates an existing CEDAR " + type.noun + " on the server (PUT) by type/uuid or its full @id IRI. The "
                + "@id in the artifact body must match the id argument. Returns the stored artifact "
                + "as compact, read-only YAML, or as JSON only if you pass "
                + "format: json. WRITES to the server. The body must be the FULL YAML form, which "
                + "carries the id alongside the version, status, model version and provenance: fetch "
                + "it with get_" + type.noun + " and compact: false, edit that, and pass it back. The "
                + "compact form is refused, because CEDAR will not store a body that names an "
                + "artifact without those keys beside it. JSON is also accepted. Pass it "
                + "verbatim, don't reformat." + uploadHint(type) + noHandBuiltJsonLd()
                + instanceValueVocabulary(type))
        .build();

    BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest, McpSchema.CallToolResult> handler =
        (exchange, request) -> {
          Map<String, Object> args = args(request);
          String id = str(args, "id");
          if (id == null || id.isBlank())
            return error("id is required (type/uuid or the artifact's full @id IRI)");
          String text = str(args, "artifact");
          if (text == null || text.isBlank())
            return error("artifact is required and must not be blank");
          Upload upload;
          try {
            // Reject a body naming a different artifact before sending anything to the server.
            // Only checked when the caller supplied an identifier in the body.
            String named = ArtifactCodec.identifierOf(text);
            if (named != null && !CedarResourceAddress.selector(named).equals(CedarResourceAddress.selector(id)))
              return error("the artifact names " + named + ", which is not the " + type.noun
                  + " being updated (" + id + "). Pass the artifact this id identifies, or drop the "
                  + "id from the body to write it against the id argument.");
            upload = prepareUpload(text, false);
          } catch (RuntimeException e) {
            return error("artifact could not be read as YAML or JSON: " + e.getMessage());
          }
          CedarHttp.CedarResponse response;
          try {
            CedarHttp.CedarResponse current = readForPrecondition(type, id, http);
            if (!current.isSuccess())
              return serverError(current);
            // JSON on the way back: a successful PUT answers with the folder record of the artifact
            // — its path, permissions and folder — not the artifact, and that record has no YAML
            // form. The stored artifact is re-fetched below in the serialization asked for.
            boolean detachBindings = (type == ArtifactType.FIELD || type == ArtifactType.ELEMENT
                || type == ArtifactType.TEMPLATE) && Boolean.TRUE.equals(args.get("detach_bindings"));
            String putPath = idPath(type, id) + (detachBindings ? "?detach_bindings=true" : "");
            response = http.request("PUT", putPath,
                upload.body(), upload.format(), ArtifactFormat.JSON, current.etag());
          } catch (RuntimeException e) {
            return error(e.getMessage());
          }
          if (!response.isSuccess())
            return serverError(response);
          return refetch(type, id, http, wanted(args), response);
        };

    return new RegisteredTool(tool, handler);
  }

  /**
   * Answer a create with the stored artifact, re-read after the write. The POST already answers with
   * the created artifact, but CEDAR takes no compact parameter on a write, so that copy is the
   * expanded one; a second read is the only way a create can answer in the form the rest of this
   * surface exchanges. JSON has a single form and travels back as it arrived. Where the re-read
   * cannot happen the artifact still exists, so the POST's own copy is answered with instead, saying
   * why it is the expanded form.
   */
  private static McpSchema.CallToolResult created(ArtifactType type, CedarHttp http,
      ArtifactFormat accept, CedarHttp.CedarResponse writeResponse)
  {
    if (accept != ArtifactFormat.YAML)
      return success(writeResponse.body());

    String id;
    try {
      id = ArtifactCodec.identifierOf(writeResponse.body());
    } catch (RuntimeException e) {
      id = null;
    }
    if (id == null)
      return success(writeResponse.body() + "\n\nNote: the created " + type.noun + " names no "
          + "identifier, so it could not be re-read; the copy above is the expanded form.");

    CedarHttp.CedarResponse fetched;
    try {
      fetched = http.request("GET", readPath(type, id, accept, true), null, null, accept);
    } catch (RuntimeException e) {
      return success(writeResponse.body() + "\n\nNote: the " + type.noun + " was created, but "
          + "re-reading it failed (" + e.getMessage() + "); the copy above is the expanded form.");
    }
    if (fetched.isSuccess())
      return success(fetched.body());
    return success(writeResponse.body() + "\n\nNote: the " + type.noun + " was created, but "
        + "re-reading it returned HTTP " + fetched.status() + "; the copy above is the expanded "
        + "form.");
  }

  /**
   * Answer an update with the stored artifact, fetched after the write. The PUT itself answers with
   * the folder record rather than the artifact, so returning that would make update the one tool in
   * the surface whose result is not the artifact it just wrote. If the fetch fails the write still
   * happened, so the folder record is returned instead, with what went wrong.
   */
  private static McpSchema.CallToolResult refetch(ArtifactType type, String id, CedarHttp http,
      ArtifactFormat format, CedarHttp.CedarResponse writeResponse)
  {
    CedarHttp.CedarResponse fetched;
    try {
      fetched = http.request("GET", readPath(type, id, format, true), null, null, format);
    } catch (RuntimeException e) {
      return success(writeResponse.body() + "\n\nNote: the " + type.noun + " was updated, but "
          + "re-reading it failed (" + e.getMessage() + "), so the server's write response is "
          + "returned in its place.");
    }
    if (fetched.isSuccess())
      return success(fetched.body());
    return success(writeResponse.body() + "\n\nNote: the " + type.noun + " was updated, but "
        + "re-reading it returned HTTP " + fetched.status() + ", so the server's write response is "
        + "returned in its place.");
  }

  // ---------------------------------------------------------------- delete

  private static RegisteredTool deleteTool(ArtifactType type, CedarHttp http)
  {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("id", idProperty(type));

    Map<String, Object> schema = ToolSchemas.object(properties, List.of("id"));

    McpSchema.Tool tool = McpSchema.Tool.builder("delete_" + type.noun, schema)
        .title("Delete a CEDAR " + type.noun + " on the server")
        .description(
            "Permanently deletes a CEDAR " + type.noun + " from the server by type/uuid or its full @id IRI. "
                + "DESTRUCTIVE and irreversible — confirm with the user before calling. WRITES to the "
                + "server.")
        .build();

    BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest, McpSchema.CallToolResult> handler =
        (exchange, request) -> {
          Map<String, Object> args = args(request);
          String id = str(args, "id");
          if (id == null || id.isBlank())
            return error("id is required (type/uuid or the artifact's full @id IRI)");
          CedarHttp.CedarResponse response;
          try {
            CedarHttp.CedarResponse current = readForPrecondition(type, id, http);
            if (!current.isSuccess())
              return serverError(current);
            response = http.request("DELETE", idPath(type, id), null, null, ArtifactFormat.JSON,
                current.etag());
          } catch (RuntimeException e) {
            return error(e.getMessage());
          }
          if (response.isSuccess())
            return success("Deleted " + type.noun + ": " + id);
          return serverError(response);
        };

    return new RegisteredTool(tool, handler);
  }


  // ---------------------------------------------------------------- details, report, versions

  private static RegisteredTool detailsTool(ArtifactType type, CedarHttp http)
  {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("id", idProperty(type));

    Map<String, Object> schema = ToolSchemas.object(properties, List.of("id"));

    McpSchema.Tool tool = McpSchema.Tool.builder("get_" + type.noun + "_details", schema)
        .title("Fetch details for a CEDAR " + type.noun)
        .description(
            "Returns the CEDAR resource-server metadata record for a " + type.noun
                + " (GET /" + type.pathSegment + "/{id}/details as JSON): ownership, folder path, "
                + "timestamps, sharing permissions, version/publication metadata, and derived counts. "
                + "Read-only.")
        .build();

    BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest, McpSchema.CallToolResult> handler =
        (exchange, request) -> getSubresource(type, "/details", request, http);

    return new RegisteredTool(tool, handler);
  }

  private static RegisteredTool reportTool(ArtifactType type, CedarHttp http)
  {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("id", idProperty(type));

    Map<String, Object> schema = ToolSchemas.object(properties, List.of("id"));

    McpSchema.Tool tool = McpSchema.Tool.builder("get_" + type.noun + "_report", schema)
        .title("Fetch report for a CEDAR " + type.noun)
        .description(
            "Returns the CEDAR resource-server report for a " + type.noun
                + " (GET /" + type.pathSegment + "/{id}/report as JSON), including validation or "
                + "summary diagnostics computed by the server. Read-only.")
        .build();

    BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest, McpSchema.CallToolResult> handler =
        (exchange, request) -> getSubresource(type, "/report", request, http);

    return new RegisteredTool(tool, handler);
  }

  private static RegisteredTool versionsTool(ArtifactType type, CedarHttp http)
  {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("id", idProperty(type));

    Map<String, Object> schema = ToolSchemas.object(properties, List.of("id"));

    McpSchema.Tool tool = McpSchema.Tool.builder("get_" + type.noun + "_versions", schema)
        .title("List versions of a CEDAR " + type.noun)
        .description(
            "Returns all versions in the version series of a CEDAR " + type.noun
                + " (GET /" + type.pathSegment + "/{id}/versions as JSON), with each version's "
                + "identifier, version number, and publication status. Read-only.")
        .build();

    BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest, McpSchema.CallToolResult> handler =
        (exchange, request) -> getSubresource(type, "/versions", request, http);

    return new RegisteredTool(tool, handler);
  }

  private static McpSchema.CallToolResult getSubresource(
      ArtifactType type, String suffix, McpSchema.CallToolRequest request, CedarHttp http)
  {
    Map<String, Object> args = args(request);
    String id = str(args, "id");
    if (id == null || id.isBlank())
      return error("id is required (type/uuid or the artifact's full @id IRI)");
    CedarHttp.CedarResponse response;
    try {
      response = http.request("GET", idPath(type, id) + suffix, null, null, ArtifactFormat.JSON);
    } catch (RuntimeException e) {
      return error(e.getMessage());
    }
    return response.isSuccess() ? success(response.body()) : serverError(response);
  }

  // ---------------------------------------------------------------- value constraint lifecycle & usage

  private static RegisteredTool publishValueConstraintTool(CedarHttp http)
  {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("id", idProperty(ArtifactType.VALUE_CONSTRAINT));
    properties.put("version", Map.of(
        "type", "string",
        "description", "Semantic version to publish the draft under, e.g. '1.0.0'."));
    properties.put("format", formatProperty());

    Map<String, Object> schema = ToolSchemas.object(properties, List.of("id", "version"));

    McpSchema.Tool tool = McpSchema.Tool.builder("publish_value_constraint", schema)
        .title("Publish a draft CEDAR value constraint")
        .description(
            "Publishes a draft CEDAR value constraint at the requested semantic version (PATCH "
                + "/value-constraints/{id}/publication with If-Match). Published revisions are immutable "
                + "and can be bound by fields. WRITES to the server.")
        .build();

    BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest, McpSchema.CallToolResult> handler =
        (exchange, request) -> {
          Map<String, Object> args = args(request);
          String id = str(args, "id");
          if (id == null || id.isBlank())
            return error("id is required (type/uuid or the value constraint's full @id IRI)");
          String version = str(args, "version");
          if (version == null || version.isBlank())
            return error("version is required (e.g. '1.0.0')");
          CedarHttp.CedarResponse response;
          try {
            CedarHttp.CedarResponse current = readForPrecondition(ArtifactType.VALUE_CONSTRAINT, id, http);
            if (!current.isSuccess())
              return serverError(current);
            String payload = ArtifactCodec.compactJson(
                JsonNodeFactory.instance.objectNode().put("newVersion", version));
            response = http.request("PATCH", idPath(ArtifactType.VALUE_CONSTRAINT, id) + "/publication",
                payload, ArtifactFormat.JSON, ArtifactFormat.JSON, current.etag());
          } catch (RuntimeException e) {
            return error(e.getMessage());
          }
          if (!response.isSuccess())
            return serverError(response);
          return refetch(ArtifactType.VALUE_CONSTRAINT, id, http, wanted(args), response);
        };

    return new RegisteredTool(tool, handler);
  }

  private static RegisteredTool listValueConstraintReferencesTool(CedarHttp http)
  {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("id", idProperty(ArtifactType.VALUE_CONSTRAINT));

    Map<String, Object> schema = ToolSchemas.object(properties, List.of("id"));

    McpSchema.Tool tool = McpSchema.Tool.builder("list_value_constraint_references", schema)
        .title("List saved schemas referencing a value constraint")
        .description(
            "Returns the permission-scoped list of saved fields, elements, templates and value constraints "
                + "referencing this value-constraint revision (GET /value-constraints/{id}/references), "
                + "including totalCount and restrictedCount for unreadable dependents.")
        .build();

    BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest, McpSchema.CallToolResult> handler =
        (exchange, request) -> {
          Map<String, Object> args = args(request);
          String id = str(args, "id");
          if (id == null || id.isBlank())
            return error("id is required (type/uuid or the value constraint's full @id IRI)");
          CedarHttp.CedarResponse response;
          try {
            response = http.request("GET", idPath(ArtifactType.VALUE_CONSTRAINT, id) + "/references",
                null, null, ArtifactFormat.JSON);
          } catch (RuntimeException e) {
            return error(e.getMessage());
          }
          return response.isSuccess() ? success(response.body()) : serverError(response);
        };

    return new RegisteredTool(tool, handler);
  }

  // ---------------------------------------------------------------- helpers

  /** A body ready for the server and the serialization it is written in. */
  record Upload(String body, ArtifactFormat format) {}

  /**
   * Prepare an artifact for a write: it is sent exactly as the caller wrote it, less the identity on
   * a create. Nothing else is done to it, an instance included — a sparse one is completed by the
   * server, against the template its {@code isBasedOn} names.
   *
   * <p>An update keeps the identity, and must: the artifact server refuses a PUT whose body carries
   * no {@code @id}. That is why an update needs the full form rather than the compact one — the
   * resource server refuses a body that names an artifact without the system-recorded keys beside
   * it, so the two rules leave only the full form to satisfy both. Read with {@code compact: false}
   * to obtain it.
   */
  static Upload prepareUpload(String text, boolean forCreate)
  {
    return new Upload(forCreate ? ArtifactCodec.askServerToMintIdentifier(text) : text,
        ArtifactCodec.formatOf(text));
  }

  /** A non-2xx as an error result carrying the server's status and body. */
  private static McpSchema.CallToolResult serverError(CedarHttp.CedarResponse response)
  {
    return error("CEDAR returned HTTP " + response.status() + ": " + response.body());
  }

  /** The serialization the caller asked the artifact back in; YAML unless they said json. */
  private static ArtifactFormat wanted(Map<String, Object> args)
  {
    return ArtifactFormat.fromArgument(str(args, "format"));
  }

  /** Type-specific authoring guidance for both create and update. */
  private static String uploadHint(ArtifactType type)
  {
    if (type == ArtifactType.VALUE_CONSTRAINT)
      return " Use type: value-constraint with its own name, description, datatype and rules. "
          + "Keep defaults, requiredness and display settings on the field. Definition writes may be disabled.";
    if (type == ArtifactType.FIELD || type == ArtifactType.ELEMENT || type == ArtifactType.TEMPLATE)
      return " Bind fields with constraint: {id: <published revision IRI>, version: <exact version>} "
          + "instead of inline YAML rules. Keep each field's own name and description.";
    return type == ArtifactType.INSTANCE
        ? " A sparse instance is fine — the server completes it against the template its isBasedOn "
            + "names, so pass the lean YAML directly. Do not fill in empty fields: YAML has no way "
            + "to write one."
        : "";
  }

  /**
   * Tells the caller not to build CEDAR JSON-LD by hand, and names the three shapes that make it a
   * losing errand. Every tool that accepts an artifact carries this: an LLM holding a template's
   * JSON Schema will otherwise derive the matching JSON-LD from it, which is reasonable, laborious,
   * and wrong in ways the schema does not advertise.
   */
  private static String noHandBuiltJsonLd()
  {
    return " Do not hand-author CEDAR JSON-LD. Its @context block, the @id every nested element "
        + "instance carries, and the attribute-value shape are all easy to get wrong and are not "
        + "obvious from a template's JSON Schema. Author minimal YAML instead and let the "
        + "server produce the JSON.";
  }

  /** Append the shared instance vocabulary only to tools that take an instance artifact. */
  private static String instanceValueVocabulary(ArtifactType type)
  {
    return type == ArtifactType.INSTANCE ? INSTANCE_VALUE_VOCABULARY : "";
  }


  private static Map<String, Object> folderIdProperty()
  {
    return Map.of("type", "string", "description",
        "Optional target folder selector (folders/<uuid>) or full CEDAR folder @id IRI. "
            + "Omit to place the new artifact in your home folder.");
  }

  private static String createPath(ArtifactType type, Map<String, Object> args)
  {
    if (!args.containsKey("folder_id") || args.get("folder_id") == null)
      return "/" + type.pathSegment;
    Object raw = args.get("folder_id");
    if (!(raw instanceof String folderId))
      throw new IllegalArgumentException("folder_id must be a string (folders/<uuid> or full folder @id IRI)");
    if (folderId.isBlank())
      throw new IllegalArgumentException("folder_id must not be blank when provided");
    requireAddressableFolder(folderId);
    String selector = CedarResourceAddress.selector(folderId);
    if (!selector.contains("://") && selector.contains("/") && !selector.startsWith("folders/"))
      throw new IllegalArgumentException("Expected a folders/<uuid> selector or full folder @id IRI");
    return "/" + type.pathSegment + "?folder_id=" + URLEncoder.encode(selector, StandardCharsets.UTF_8);
  }

  private static void requireAddressableFolder(String folderId)
  {
    String hint = "; pass a folders/<uuid> selector or the folder's full @id IRI";
    for (int i = 0; i < folderId.length(); i++)
      if (Character.isISOControl(folderId.charAt(i)))
        throw new IllegalArgumentException("folder_id holds a control character" + hint);
    String decoded;
    try {
      decoded = URLDecoder.decode(folderId.replace("+", "%2B"), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      decoded = folderId;
    }
    for (String form : List.of(folderId, decoded))
      for (String segment : form.split("[/\\\\]", -1))
        if (segment.equals(".") || segment.equals(".."))
          throw new IllegalArgumentException("folder_id holds a '" + segment + "' path segment" + hint);
  }

  private static Map<String, Object> idProperty(ArtifactType type)
  {
    return Map.of("type", "string", "description",
        "The " + type.noun + " selector, " + type.pathSegment + "/<uuid>, or its full CEDAR @id IRI. "
            + "The client emits a short typed route for canonical UUID identities; artifact document IDs remain full IRIs.");
  }

  /**
   * Points a caller fetching a template at the cheap way to author an instance from it. Placed on
   * the fetch rather than only on create because the choice of representation is made here: a caller
   * that has already pulled the template as JSON tends to keep working in JSON, and by the time it
   * reads create_instance the expensive path is under way.
   */
  private static String authoringPointer(ArtifactType type)
  {
    return type == ArtifactType.TEMPLATE
        ? " To author an instance of this template, send create_instance minimal YAML naming this "
            + "template in isBasedOn — you do not need to send the template back, and you do not "
            + "need to derive JSON-LD from its JSON Schema."
        : "";
  }

  private static Map<String, Object> artifactProperty(ArtifactType type)
  {
    return Map.of("type", "string", "description",
        "The CEDAR " + type.noun + " as minimal or expanded YAML; JSON is also accepted. Compact "
            + "YAML returned by reads is a display form and must not be supplied to a storage tool. "
            + "Pass the authoring form inline, verbatim."
            + (type == ArtifactType.INSTANCE
                ? " Author it as minimal YAML rather than as CEDAR JSON-LD; see the tool description "
                    + "for the child value vocabulary."
                : ""));
  }

  private static Map<String, Object> compactProperty()
  {
    return Map.of(
        "type", "boolean",
        "description",
        "Which YAML form to return. True, the default, is the compact read-only display form: it "
            + "keeps the root ID but omits nested artifact IDs and repository metadata. False is the full form, which carries the "
            + "id alongside the version, status, model version and provenance CEDAR records. Ask for "
            + "false when the artifact is going to be edited and stored again: an update is refused "
            + "unless its body is the full form. Ignored for JSON, which has one form.");
  }

  /** Whether a read wants the compact form; true unless the caller said otherwise. */
  private static boolean compactWanted(Map<String, Object> args)
  {
    Object value = args.get("compact");
    return !(value instanceof Boolean asked) || asked;
  }

  private static Map<String, Object> formatProperty()
  {
    return Map.of(
        "type", "string",
        "enum", List.of("yaml", "json"),
        "description",
        "Output format for the returned artifact. Leave it unset (or \"yaml\") to get compact, "
            + "read-only YAML. Pass \"json\" "
            + "only when a downstream tool can't read YAML. YAML is the default.");
  }

  /**
   * Read an artifact for the entity tag a write must assert against.
   *
   * <p>CEDAR answers 428 to an update or a delete that carries no {@code If-Match}, so a write costs
   * a read first. The compact YAML form is read because it is the smallest of the three, and the
   * body is discarded: CEDAR reads the revision out of whichever representation's tag it is given,
   * so {@code "3-yaml-compact-v2"} asserts revision 3 exactly as {@code "3"} does.
   */
  private static CedarHttp.CedarResponse readForPrecondition(ArtifactType type, String id, CedarHttp http)
  {
    return http.request("GET", readPath(type, id, ArtifactFormat.YAML, true), null, null, ArtifactFormat.YAML);
  }

  private static String idPath(ArtifactType type, String id)
  {
    requireAddressable(type, id);
    String selector = CedarResourceAddress.selector(id);
    if (!selector.contains("://") && selector.contains("/") && !selector.startsWith(type.pathSegment + "/"))
      throw new IllegalArgumentException("Expected a " + type.pathSegment + "/<uuid> selector");
    return "/" + type.pathSegment + "/" + URLEncoder.encode(CedarResourceAddress.pathId(id), StandardCharsets.UTF_8);
  }

  /**
   * Refuses an identifier no artifact carries and a path could misread: one holding a control
   * character, or a {@code .} or {@code ..} segment, as written or once percent-decoded. The
   * identifier is percent-encoded into a single path segment, but a lone {@code ..} survives that
   * encoding and would climb out of the collection, and a server or proxy that decodes
   * {@code %2F} before resolving the path would see the segments inside it.
   */
  private static void requireAddressable(ArtifactType type, String id)
  {
    String hint = "; pass a " + type.pathSegment + "/<uuid> selector or the artifact's full @id IRI";
    for (int i = 0; i < id.length(); i++)
      if (Character.isISOControl(id.charAt(i)))
        throw new IllegalArgumentException("the id holds a control character" + hint);
    String decoded;
    try {
      decoded = URLDecoder.decode(id.replace("+", "%2B"), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      decoded = id;
    }
    for (String form : List.of(id, decoded))
      for (String segment : form.split("[/\\\\]", -1))
        if (segment.equals(".") || segment.equals(".."))
          throw new IllegalArgumentException("the id holds a '" + segment + "' path segment" + hint);
  }

  /**
   * The path a read fetches an artifact from. CEDAR renders YAML in two forms and serves the
   * expanded one unless a read asks for the other, so a YAML read names the compact form
   * explicitly: that is the read-only display form this MCP returns by default.
   * JSON has a single form and takes no such parameter. CEDAR rejects the parameter on a write,
   * so only reads carry it.
   */
  private static String readPath(ArtifactType type, String id, ArtifactFormat accept, boolean compact)
  {
    return idPath(type, id) + (accept == ArtifactFormat.YAML && compact ? "?compact=true" : "");
  }

  private static Map<String, Object> args(McpSchema.CallToolRequest request)
  {
    return request.arguments() == null ? Map.of() : request.arguments();
  }

  private static @Nullable String str(Map<String, Object> args, String key)
  {
    Object raw = args.get(key);
    return raw == null ? null : raw.toString();
  }

  private static McpSchema.CallToolResult success(String text)
  {
    return McpSchema.CallToolResult.builder()
        .content(List.of(McpSchema.TextContent.builder(text).build()))
        .isError(false)
        .build();
  }

  static McpSchema.CallToolResult error(@Nullable String message)
  {
    return McpSchema.CallToolResult.builder()
        .content(List.of(McpSchema.TextContent.builder(
            message == null || message.isBlank() ? "the request failed" : message).build()))
        .isError(true)
        .build();
  }
}
