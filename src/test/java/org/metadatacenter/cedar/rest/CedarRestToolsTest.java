package org.metadatacenter.cedar.rest;

import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the CRUD + validate tools against a fake {@link CedarHttp} — no live CEDAR server. Covers
 * request construction (path, method, body, negotiated formats), the create identifier rule, IRI
 * URL-encoding, the re-read after an update, the delete confirmation, error surfacing, and validate
 * kind detection.
 */
final class CedarRestToolsTest
{
  private static final String TEMPLATE_TYPE_IRI = "https://schema.metadatacenter.org/core/Template";
  private static final String TEMPLATE_IRI = "https://repo.metadatacenter.org/templates/T1";
  private static final String OTHER_IRI = "https://repo.metadatacenter.org/templates/T2";
  private static final String INSTANCE_IRI = "https://repo.metadatacenter.org/template-instances/I1";
  private static final String FIELD_IRI =
      "https://repo.metadatacenter.org/template-fields/30000000-0000-4000-8000-000000000001";
  private static final String CONSTRAINT_IRI =
      "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001";

  /** One request the fake transport saw. */
  record Call(String method, String path, String body, ArtifactFormat bodyFormat, ArtifactFormat accept,
      String ifMatch) {}

  /** The entity tag every fake read hands back, for a write to assert against. */
  static final String ETAG = "\"7-yaml-compact-v2\"";

  /** Records every request and returns a canned response to each. */
  static class FakeHttp implements CedarHttp
  {
    final List<Call> calls = new ArrayList<>();
    private final int status;
    private final String responseBody;

    FakeHttp(int status, String responseBody) { this.status = status; this.responseBody = responseBody; }

    @Override public CedarResponse request(String method, String pathAndQuery, String body,
        ArtifactFormat bodyFormat, ArtifactFormat accept, String ifMatch)
    {
      calls.add(new Call(method, pathAndQuery, body, bodyFormat, accept, ifMatch));
      return respond(method, pathAndQuery);
    }

    CedarResponse respond(String method, String pathAndQuery)
    {
      return new CedarResponse(status, responseBody, ETAG);
    }

    /** The write in a sequence that also reads for the precondition. */
    Call write()
    {
      return calls.stream().filter(c -> !c.method().equals("GET")).findFirst().orElseThrow();
    }

    Call last() { return calls.get(calls.size() - 1); }

    Call first() { return calls.get(0); }
  }

  @Test void registers_fifty_two_artifact_tools_plus_validate()
  {
    var names = ArtifactCrudTools.all(new FakeHttp(200, "{}")).stream().map(rt -> rt.tool().name()).toList();
    assertEquals(52, names.size(), "7 tools x 5 types + 4 version tools x 4 types + references; got " + names);
    for (String op : List.of("get", "create", "update", "delete"))
      for (String noun : List.of("template", "element", "field", "instance", "value_constraint"))
        assertTrue(names.contains(op + "_" + noun), "missing " + op + "_" + noun + "; got " + names);
    for (String noun : List.of("template", "element", "field", "value_constraint"))
      for (String name : List.of("publish_" + noun, "renumber_" + noun + "_draft", "create_" + noun + "_draft",
          "set_" + noun + "_open"))
        assertTrue(names.contains(name), "missing " + name + "; got " + names);
    assertTrue(names.contains("set_instance_open"));
    assertFalse(names.contains("publish_instance") || names.contains("renumber_instance_draft")
        || names.contains("create_instance_draft"),
        "instances are not versioned; got " + names);
    assertTrue(names.contains("list_value_constraint_references"));
    assertEquals("validate_artifact", ValidateArtifactTool.create(new FakeHttp(200, "{}")).tool().name());
  }

  @Test void instance_create_update_and_validate_share_the_same_value_vocabulary()
  {
    FakeHttp http = new FakeHttp(200, "{}");
    String create = tool(http, "create_instance").tool().description();
    String update = tool(http, "update_instance").tool().description();
    String validate = ValidateArtifactTool.create(http).tool().description();

    for (String description : List.of(create, update, validate)) {
      assertTrue(description.contains("datatype: xsd:boolean, value: false"));
      assertTrue(description.contains("datatype: xsd:duration, value: P1DT2H"));
      assertTrue(description.contains("datatype: xsd:boolean, value: null"), description);
      assertTrue(description.contains("propertyIri: https://example.org/size"), description);
      assertTrue(description.contains("type: element-instance"), description);
      assertFalse(description.contains("YAML has no way"), description);
      assertTrue(description.endsWith(ArtifactCrudTools.INSTANCE_VALUE_VOCABULARY), description);
      assertTrue(description.contains("attributeGroups:\n    Custom Properties:\n      color:\n        propertyIri: https://example.org/color\n        value: red"), description);
      assertFalse(description.contains("no compact-form spelling"), description);
      assertFalse(description.contains("Omit them"), description);
    }
  }

  @Test void copying_an_instance_keeps_native_boolean_answers_and_a_typed_blank()
  {
    String yaml = "type: instance\nid: " + INSTANCE_IRI + "\nchildren:\n  Frozen:\n"
        + "    - {datatype: xsd:boolean, value: false}\n"
        + "    - {datatype: xsd:boolean, value: null}\n"
        + "    - {datatype: xsd:boolean, value: true}\n";
    FakeHttp http = new FakeHttp(201, yaml);
    var yamlResult = invoke(http, "create_instance", Map.of("artifact", yaml));
    assertFalse(yamlResult.isError(), text(yamlResult));
    Map<String, Object> expected = new Yaml().load(yaml);
    expected.remove("id");
    assertEquals(expected, new Yaml().load(http.write().body()));

    String json = """
        {"@id":"%s","Frozen":[{"@type":"xsd:boolean","@value":false},
          {"@type":"xsd:boolean","@value":null},{"@type":"xsd:boolean","@value":true}]}
        """.formatted(INSTANCE_IRI);
    http = new FakeHttp(201, json);
    var jsonResult = invoke(http, "create_instance", Map.of("artifact", json));
    assertFalse(jsonResult.isError(), text(jsonResult));
    assertEquals(ArtifactCodec.asObjectNode(json).putNull("@id"), ArtifactCodec.asObjectNode(http.write().body()));
  }

  @Test void create_sends_the_yaml_unchanged_and_asks_for_yaml_back()
  {
    FakeHttp http = new FakeHttp(201, "type: template\nname: Demo\n");
    String yaml = "type: template\nname: Demo\n";

    McpSchema.CallToolResult result = invoke(http, "create_template", Map.of("artifact", yaml));

    assertFalse(result.isError(), text(result));
    assertEquals("POST", http.last().method());
    assertEquals("/templates", http.last().path());
    assertEquals(yaml, http.last().body(), "YAML must travel to the server unaltered");
    assertEquals(ArtifactFormat.YAML, http.last().bodyFormat());
    assertEquals(ArtifactFormat.YAML, http.last().accept());
  }

  @Test void create_strips_an_identifier_the_caller_supplied()
  {
    FakeHttp http = new FakeHttp(201, "type: template\n");
    invoke(http, "create_template", Map.of("artifact",
        "type: template\nname: Demo\nid: " + TEMPLATE_IRI + "\n"));

    assertFalse(http.last().body().contains(TEMPLATE_IRI),
        "the server mints identifiers; a supplied one must not be sent: " + http.last().body());
    assertTrue(http.last().body().contains("Demo"), "the rest of the artifact survives");
  }

  @Test void create_strips_an_identifier_and_leaves_every_unquoted_value_as_written()
  {
    // Dropping the identifier writes the YAML out again. The server reads YAML 1.2 core scalars and
    // keeps the text an instance value was written with, so each value must reach it as the caller
    // wrote it. YAML 1.1 rules read 007 and 010 as octal, yes and on as booleans, 1:20 as 80 and
    // 1_000 as 1000, and wrote those back.
    List<String> spellings = List.of("007", "010", "yes", "on", "1:20", "1_000");
    StringBuilder yaml = new StringBuilder("type: instance\nname: Copy\nid: " + INSTANCE_IRI
        + "\nisBasedOn: " + TEMPLATE_IRI + "\nchildren:\n");
    for (int i = 0; i < spellings.size(); i++)
      yaml.append("  Field").append(i).append(":\n    value: ").append(spellings.get(i)).append('\n');
    FakeHttp http = new FakeHttp(201, "type: instance\n");

    invoke(http, "create_instance", Map.of("artifact", yaml.toString()));

    String body = http.write().body();
    assertFalse(body.contains(INSTANCE_IRI), "the identifier must not be sent: " + body);
    MappingNode children = (MappingNode) entry((MappingNode) new Yaml().compose(new StringReader(body)), "children");
    for (int i = 0; i < spellings.size(); i++) {
      ScalarNode value = (ScalarNode) entry((MappingNode) entry(children, "Field" + i), "value");
      assertEquals(spellings.get(i), value.getValue(), "every value must keep its text: " + body);
    }
  }

  @Test void bound_field_read_and_update_keep_the_binding_and_snapshot_verbatim()
  {
    for (String field : List.of(BOUND_YAML, BOUND_JSON)) {
      FakeHttp http = new FakeHttp(200, field);
      String format = field.equals(BOUND_JSON) ? "json" : "yaml";
      McpSchema.CallToolResult read = invoke(http, "get_field", Map.of(
          "id", FIELD_IRI, "format", format, "compact", false));
      assertFalse(read.isError(), text(read));
      assertEquals(field, text(read));
      McpSchema.CallToolResult saved = invoke(http, "update_field", Map.of(
          "id", FIELD_IRI, "artifact", text(read), "format", format, "compact", false));
      assertFalse(saved.isError(), text(saved));
      assertEquals(field, http.write().body());
      assertEquals(field, text(saved));
    }
  }

  @Test void copy_bound_field_removes_only_the_field_identifier()
  {
    FakeHttp http = new FakeHttp(201, BOUND_YAML);
    McpSchema.CallToolResult yaml = invoke(http, "create_field", Map.of("artifact", BOUND_YAML));
    assertFalse(yaml.isError(), text(yaml));
    Map<String, Object> expected = new Yaml().load(BOUND_YAML);
    expected.remove("id");
    assertEquals(expected, new Yaml().load(http.write().body()));

    http = new FakeHttp(201, BOUND_JSON);
    McpSchema.CallToolResult json = invoke(http, "create_field", Map.of(
        "artifact", BOUND_JSON, "format", "json"));
    assertFalse(json.isError(), text(json));
    assertEquals(ArtifactCodec.asObjectNode(BOUND_JSON).putNull("@id"),
        ArtifactCodec.asObjectNode(http.write().body()));
  }

  @Test void standalone_constraints_and_bound_fields_use_distinct_validation_routes()
  {
    String yaml = "type: value-constraint\nname: Specimen identifier\ndatatype: xsd:string\nminLength: 6\n";
    String json = "{\"@type\":\"https://schema.metadatacenter.org/core/ValueConstraint\","
        + "\"@id\":\"" + CONSTRAINT_IRI + "\"}";
    for (String artifact : List.of(yaml, json, BOUND_YAML, BOUND_JSON)) {
      String kind = artifact.equals(yaml) || artifact.equals(json) ? "value-constraint" : "field";
      FakeHttp http = new FakeHttp(200, "{\"canSave\":true,\"isValid\":true}");
      McpSchema.CallToolResult result = ValidateArtifactTool.create(http).handler()
          .apply(null, ToolCalls.request("validate_artifact", Map.of("artifact", artifact)));
      assertFalse(result.isError(), text(result));
      assertEquals("/artifact-validations/" + kind, http.last().path());
      assertEquals(artifact, http.last().body());
      assertEquals(http.responseBody, text(result));
    }
  }

  @Test void standalone_crud_targets_the_revision_and_keeps_its_own_metadata()
  {
    String path = "/value-constraints/10000000-0000-4000-8000-000000000001";
    String definition = """
        type: value-constraint
        name: Specimen identifier
        description: Identifier syntax across visits
        datatype: xsd:string
        minLength: 6
        id: %s
        version: 0.0.1
        status: draft
        modelVersion: 1.7.0
        """.formatted(CONSTRAINT_IRI);
    FakeHttp http = new FakeHttp(200, definition);
    assertEquals(definition, text(invoke(http, "get_value_constraint",
        Map.of("id", CONSTRAINT_IRI, "compact", false))));
    assertEquals(path, http.last().path());
    assertFalse(invoke(http, "create_value_constraint", Map.of("artifact", definition)).isError());
    assertEquals("/value-constraints", http.write().path());
    assertEquals("POST", http.write().method());
    assertNull(ArtifactCodec.identifierOf(http.write().body()));
    assertTrue(http.write().body().contains("Identifier syntax across visits"));
    assertEquals(path + "?compact=true", http.last().path());

    http.calls.clear();
    assertFalse(invoke(http, "update_value_constraint",
        Map.of("id", path.substring(1), "artifact", definition)).isError());
    assertEquals(new Call("PUT", path, definition, ArtifactFormat.YAML, ArtifactFormat.JSON, ETAG), http.write());
    assertEquals(path + "?compact=true", http.last().path());
    http.calls.clear();
    assertFalse(invoke(http, "delete_value_constraint", Map.of("id", CONSTRAINT_IRI)).isError());
    assertEquals(new Call("DELETE", path, null, null, ArtifactFormat.JSON, ETAG), http.write());
    http.calls.clear();
    assertTrue(invoke(http, "get_value_constraint", Map.of("id", FIELD_IRI)).isError());
    assertTrue(http.calls.isEmpty());
  }

  @Test void a_constraint_identifier_cannot_be_sent_to_a_field_endpoint()
  {
    String uuid = "10000000-0000-4000-8000-000000000001";
    for (String id : List.of(CONSTRAINT_IRI, "value-constraints/" + uuid)) {
      assertEquals("value-constraints/" + uuid, CedarResourceAddress.selector(id));
      assertEquals(uuid, CedarResourceAddress.pathId(id));
      FakeHttp http = new FakeHttp(200, "{}");
      McpSchema.CallToolResult result = invoke(http, "get_field", Map.of("id", id));
      assertTrue(result.isError(), text(result));
      assertTrue(text(result).contains("template-fields/<uuid>"), text(result));
      assertTrue(http.calls.isEmpty());
    }
  }

  // Shapes from cedar-test-artifacts/contracts/value-constraints/bound/text.
  private static final String BOUND_YAML = """
      type: text-field
      name: Specimen ID at collection
      description: Enter the identifier on the collection tube.
      constraint:
        id: %s
        version: 1.2.2
      id: %s
      status: draft
      version: 0.0.1
      modelVersion: 1.7.0
      """.formatted(CONSTRAINT_IRI, FIELD_IRI);
  private static final String BOUND_JSON = """
      {
        "@id": "%s",
        "@type": "https://schema.metadatacenter.org/core/TemplateField",
        "schema:name": "Specimen ID at collection",
        "schema:schemaVersion": "1.7.0",
        "_valueConstraintRef": {"id":"%s", "version":"1.2.2"},
        "_valueConstraints": {"requiredValue":false, "minLength":6, "maxLength":16, "regex":"^SP-[A-Z0-9]+$"}
      }
      """.formatted(FIELD_IRI, CONSTRAINT_IRI);

  @Test void create_strips_the_json_ld_identifier_too()
  {
    FakeHttp http = new FakeHttp(201, "{}");
    invoke(http, "create_template", Map.of("artifact",
        "{\"@type\":\"" + TEMPLATE_TYPE_IRI + "\",\"schema:name\":\"Demo\","
            + "\"@id\":\"" + TEMPLATE_IRI + "\"}"));

    assertEquals(ArtifactFormat.JSON, http.last().bodyFormat(), "JSON in, JSON on the wire");
    assertFalse(http.last().body().contains(TEMPLATE_IRI), "got: " + http.last().body());
    assertTrue(http.last().body().contains("\"@id\":null"),
        "JSON says 'mint me one' with an explicit null; got: " + http.last().body());
  }

  @Test void create_posts_then_returns_the_artifact_re_read_in_compact_form()
  {
    // The POST answers with the created artifact, but CEDAR takes no compact parameter on a write,
    // so the tool answers with the compact copy it reads back.
    String compact = "type: template\nname: Demo\nid: " + TEMPLATE_IRI + "\n";
    FakeHttp http = new FakeHttp(200, compact) {
      @Override CedarResponse respond(String method, String pathAndQuery)
      {
        return method.equals("POST")
            ? new CedarResponse(201, "type: template\nname: Demo\nid: " + TEMPLATE_IRI
                + "\nstatus: draft\nmodelVersion: 1.6.0\n")
            : super.respond(method, pathAndQuery);
      }
    };

    McpSchema.CallToolResult result = invoke(http, "create_template",
        Map.of("artifact", "type: template\nname: Demo\n"));

    assertFalse(result.isError(), text(result));
    assertEquals(2, http.calls.size(), "a POST and the re-read that follows it");
    assertEquals("POST", http.first().method());
    assertEquals("GET", http.last().method());
    assertTrue(http.last().path().endsWith("?compact=true"),
        "the re-read exists to get the compact form, so it must name it");
    assertEquals(compact, text(result));
  }

  @Test void create_asking_for_json_does_not_re_read()
  {
    FakeHttp http = new FakeHttp(201, "{\"@id\":\"" + TEMPLATE_IRI + "\"}");

    invoke(http, "create_template", Map.of(
        "artifact", "type: template\nname: Demo\n", "format", "json"));

    assertEquals(1, http.calls.size(), "JSON has one form; there is nothing to re-read for");
    assertEquals("POST", http.last().method());
  }

  @Test void create_falls_back_to_the_write_response_when_the_re_read_fails()
  {
    FakeHttp http = new FakeHttp(404, "{\"errorKey\":\"notFound\"}") {
      @Override CedarResponse respond(String method, String pathAndQuery)
      {
        return method.equals("POST")
            ? new CedarResponse(201, "type: template\nname: Demo\nid: " + TEMPLATE_IRI + "\n")
            : super.respond(method, pathAndQuery);
      }
    };

    McpSchema.CallToolResult result = invoke(http, "create_template",
        Map.of("artifact", "type: template\nname: Demo\n"));

    assertFalse(result.isError(), "the artifact exists; a failed re-read is not a failed create");
    assertTrue(text(result).contains(TEMPLATE_IRI), "the created artifact still comes back");
    assertTrue(text(result).contains("expanded form"),
        "the caller must be told which form it got: " + text(result));
  }

  @Test void get_returns_the_server_body_verbatim()
  {
    String yaml = "type: template\nname: Demo\n";
    FakeHttp http = new FakeHttp(200, yaml);

    McpSchema.CallToolResult result = invoke(http, "get_template", Map.of("id", TEMPLATE_IRI));

    assertFalse(result.isError(), text(result));
    assertEquals(yaml, text(result), "the server's YAML is returned as it arrived");
    assertEquals("GET", http.last().method());
    assertEquals(ArtifactFormat.YAML, http.last().accept());
    assertNull(http.last().body());
  }

  @Test void get_asks_for_json_when_the_caller_does()
  {
    FakeHttp http = new FakeHttp(200, "{\"@id\":\"x\"}");
    invoke(http, "get_template", Map.of("id", TEMPLATE_IRI, "format", "json"));

    assertEquals(ArtifactFormat.JSON, http.last().accept());
  }

  @Test void get_url_encodes_the_iri_into_the_path()
  {
    FakeHttp http = new FakeHttp(200, "type: template\n");
    invoke(http, "get_template", Map.of("id", "https://repo.metadatacenter.org/templates/abc"));

    String path = http.last().path();
    String withoutQuery = path.contains("?") ? path.substring(0, path.indexOf('?')) : path;
    assertEquals("/templates/https%3A%2F%2Frepo.metadatacenter.org%2Ftemplates%2Fabc", withoutQuery);
  }

  @Test void canonical_and_type_qualified_selectors_share_the_short_route()
  {
    String uuid = "d8aaaf17-2044-4e96-b3f8-1ff1c6cc73e6";
    for (String id : List.of("templates/" + uuid, "https://repo.metadatacenter.org/templates/" + uuid)) {
      FakeHttp http = new FakeHttp(200, "type: template\n");
      invoke(http, "get_template", Map.of("id", id));
      assertEquals("/templates/" + uuid + "?compact=true", http.last().path());
    }
    String legacy = "https://repo.metadatacenter.net/templates/" + uuid;
    FakeHttp http = new FakeHttp(200, "type: template\n");
    invoke(http, "get_template", Map.of("id", legacy));
    assertTrue(http.last().path().contains("repo.metadatacenter.net%2Ftemplates%2F" + uuid));
  }

  @Test void a_selector_cannot_change_the_tool_resource_type()
  {
    FakeHttp http = new FakeHttp(200, "{}");
    var result = invoke(http, "get_template", Map.of("id", "template-fields/d8aaaf17-2044-4e96-b3f8-1ff1c6cc73e6"));
    assertTrue(result.isError());
    assertTrue(text(result).contains("templates/<uuid>"));
  }

  @Test void get_asks_for_the_compact_yaml_representation()
  {
    FakeHttp http = new FakeHttp(200, "type: template\n");
    invoke(http, "get_template", Map.of("id", TEMPLATE_IRI));

    assertTrue(http.last().path().endsWith("?compact=true"),
        "a YAML read must name the compact representation, else CEDAR serves the expanded one");
  }

  @Test void get_asks_for_the_full_form_when_told_not_to_compact()
  {
    FakeHttp http = new FakeHttp(200, "type: template\n");

    invoke(http, "get_template", Map.of("id", TEMPLATE_IRI, "compact", false));

    assertFalse(http.last().path().contains("compact"),
        "CEDAR serves the compact form unless a read declines it, and an update needs the full one");
  }

  @Test void get_compacts_unless_the_caller_says_otherwise()
  {
    FakeHttp http = new FakeHttp(200, "type: template\n");

    invoke(http, "get_template", Map.of("id", TEMPLATE_IRI, "compact", true));

    assertTrue(http.last().path().endsWith("?compact=true"));
  }

  @Test void get_leaves_compact_off_when_it_asks_for_json()
  {
    FakeHttp http = new FakeHttp(200, "{\"@id\":\"x\"}");
    invoke(http, "get_template", Map.of("id", TEMPLATE_IRI, "format", "json"));

    assertFalse(http.last().path().contains("compact"),
        "JSON has one form and CEDAR takes no compact parameter for it");
  }

  @Test void update_puts_the_artifact_then_returns_the_re_read_one()
  {
    // The PUT answers with the folder record; the tool answers with the artifact it re-reads.
    FakeHttp http = new FakeHttp(200, "type: template\nname: Demo\n") {
      @Override CedarResponse respond(String method, String pathAndQuery)
      {
        return method.equals("PUT")
            ? new CedarResponse(200, "{\"resourceType\":\"template\",\"pathInfo\":[]}")
            : super.respond(method, pathAndQuery);
      }
    };

    McpSchema.CallToolResult result = invoke(http, "update_template", Map.of(
        "id", TEMPLATE_IRI, "artifact", "type: template\nname: Demo\nid: " + TEMPLATE_IRI + "\n"));

    assertFalse(result.isError(), text(result));
    assertEquals(3, http.calls.size(), "a read for the precondition, the PUT, and the re-read");
    assertEquals("GET", http.first().method(), "the tag a write asserts against comes from a read");

    Call put = http.write();
    assertEquals("PUT", put.method());
    assertEquals(ETAG, put.ifMatch(), "CEDAR answers 428 to an update that asserts no revision");
    assertTrue(put.body().contains(TEMPLATE_IRI),
        "the artifact server refuses a PUT whose body carries no @id, so the identity is kept");
    assertEquals(ArtifactFormat.JSON, put.accept(),
        "the folder record a PUT answers with has no YAML form");

    assertEquals("GET", http.last().method());
    assertEquals(ArtifactFormat.YAML, http.last().accept());
    assertEquals("type: template\nname: Demo\n", text(result));
  }

  @Test void update_template_sends_the_override_only_when_asked()
  {
    String artifact = "type: template\nname: Demo\nid: " + TEMPLATE_IRI + "\n";
    Map<String, Object> unset = Map.of("id", TEMPLATE_IRI, "artifact", artifact);
    Map<String, Object> refused = Map.of("id", TEMPLATE_IRI, "artifact", artifact, "allow_breaking_update", false);
    Map<String, Object> allowed = Map.of("id", TEMPLATE_IRI, "artifact", artifact, "allow_breaking_update", true);
    Map<String, Object> both = Map.of("id", TEMPLATE_IRI, "artifact", artifact, "allow_breaking_update", true,
        "detach_bindings", true);

    for (Map<String, Object> args : List.of(unset, refused))
      assertFalse(putPath("update_template", args).contains("?"), args.toString());
    assertTrue(putPath("update_template", allowed).endsWith("?allow_breaking_update=true"));
    assertTrue(putPath("update_template", both).endsWith("?detach_bindings=true&allow_breaking_update=true"));
  }

  @Test void only_templates_take_the_override()
  {
    assertFalse(putPath("update_field", Map.of("id", TEMPLATE_IRI.replace("/templates/", "/template-fields/"),
        "artifact", "type: text-field\nname: Demo\n", "allow_breaking_update", true)).contains("?"));
    for (ArtifactCrudTools.RegisteredTool registered : ArtifactCrudTools.all(new FakeHttp(200, ""))) {
      boolean template = registered.tool().name().equals("update_template");
      assertEquals(template, registered.tool().inputSchema().toString().contains("allow_breaking_update"),
          registered.tool().name());
      assertEquals(template, registered.tool().description().contains("allow_breaking_update"),
          registered.tool().name());
    }
  }

  @Test void update_template_relays_the_refusal_for_a_template_in_use()
  {
    String refusal = "{\"errorKey\":\"templateNotUpdated\",\"errorReasonKey\":\"templateReferencedInInstances\","
        + "\"parameters\":{\"numberOfInstances\":3,\"numberOfHiddenInstances\":2}}";
    FakeHttp http = new FakeHttp(200, "type: template\nname: Demo\n") {
      @Override CedarResponse respond(String method, String pathAndQuery)
      {
        return method.equals("GET") ? super.respond(method, pathAndQuery) : new CedarResponse(409, refusal);
      }
    };

    McpSchema.CallToolResult result = invoke(http, "update_template", Map.of(
        "id", TEMPLATE_IRI, "artifact", "type: template\nname: Demo\nid: " + TEMPLATE_IRI + "\n"));

    assertTrue(result.isError());
    assertTrue(text(result).contains("HTTP 409") && text(result).contains("templateReferencedInInstances")
        && text(result).contains("\"numberOfHiddenInstances\":2"), text(result));
    assertEquals("PUT", http.last().method(), "a refused update is not re-read or retried");
  }

  private static String putPath(String tool, Map<String, Object> args)
  {
    FakeHttp http = new FakeHttp(200, "type: template\nname: Demo\n");
    McpSchema.CallToolResult result = invoke(http, tool, args);
    assertFalse(result.isError(), text(result));
    return http.write().path();
  }

  @Test void delete_asserts_the_revision_its_read_reported()
  {
    FakeHttp http = new FakeHttp(204, "");

    invoke(http, "delete_template", Map.of("id", TEMPLATE_IRI));

    assertEquals("GET", http.first().method(), "a delete reads first, for the tag");
    assertEquals("DELETE", http.last().method());
    assertEquals(ETAG, http.last().ifMatch(), "CEDAR answers 428 to a delete that asserts no revision");
  }

  @Test void update_refuses_a_body_naming_a_different_artifact()
  {
    FakeHttp http = new FakeHttp(200, "type: template\n");

    McpSchema.CallToolResult result = invoke(http, "update_template", Map.of(
        "id", TEMPLATE_IRI, "artifact", "type: template\nname: Demo\nid: " + OTHER_IRI + "\n"));

    assertTrue(result.isError());
    // A body naming a different artifact is refused locally before any request is sent.
    assertEquals(0, http.calls.size(), "a mismatch is refused before anything reaches the server");
    assertTrue(text(result).contains(OTHER_IRI), text(result));
  }

  @Test void update_surfaces_a_failed_precondition_read_rather_than_writing()
  {
    FakeHttp http = new FakeHttp(404, "{\"errorKey\":\"notFound\"}");

    McpSchema.CallToolResult result = invoke(http, "update_template", Map.of(
        "id", TEMPLATE_IRI, "artifact", "type: template\nname: Demo\n"));

    assertTrue(result.isError());
    assertEquals(1, http.calls.size(), "the read failed, so no write was attempted");
    assertEquals("GET", http.last().method());
  }

  @Test void update_falls_back_to_the_write_response_when_the_re_read_fails()
  {
    FakeHttp http = new FakeHttp(200, "type: template\nname: Demo\n") {
      private int gets = 0;

      @Override CedarResponse respond(String method, String pathAndQuery)
      {
        if (method.equals("PUT"))
          return new CedarResponse(200, "{\"resourceType\":\"template\"}");
        // The first read supplies the precondition and succeeds. The re-read after the write is the
        // one that fails, which is the case this covers.
        return ++gets == 1 ? super.respond(method, pathAndQuery)
            : new CedarResponse(404, "{\"errorKey\":\"notFound\"}");
      }
    };

    McpSchema.CallToolResult result = invoke(http, "update_template", Map.of(
        "id", TEMPLATE_IRI, "artifact", "type: template\nname: Demo\nid: " + TEMPLATE_IRI + "\n"));

    assertFalse(result.isError(), "the write succeeded, so the result is not an error");
    assertTrue(text(result).contains("was updated, but re-reading it returned HTTP 404"), text(result));
  }

  @Test void delete_confirms_on_204()
  {
    FakeHttp http = new FakeHttp(204, "");
    McpSchema.CallToolResult result = invoke(http, "delete_template", Map.of("id", TEMPLATE_IRI));

    assertEquals("DELETE", http.last().method());
    assertFalse(result.isError());
    assertTrue(text(result).contains("Deleted template"), "got: " + text(result));
  }

  /** The refusals a write meets: an invalid body, a caller without the right, and a concurrent edit. */
  private static final List<Integer> REFUSALS = List.of(400, 403, 412);

  /** Reads succeed and every write is answered with the given refusal. */
  static FakeHttp refusingWrites(int status)
  {
    return new FakeHttp(200, "type: template\nname: Demo\n") {
      @Override CedarResponse respond(String method, String pathAndQuery)
      {
        return method.equals("GET") ? super.respond(method, pathAndQuery)
            : new CedarResponse(status, "{\"errorKey\":\"refused" + status + "\"}", null);
      }
    };
  }

  private static void assertRefused(McpSchema.CallToolResult result, int status, String tool)
  {
    assertTrue(result.isError(), tool + " must report a " + status + " as an error: " + text(result));
    assertTrue(text(result).contains("HTTP " + status) && text(result).contains("refused" + status),
        tool + " must carry the status and the server's body; got: " + text(result));
  }

  @Test void create_reports_a_refused_write_as_an_error()
  {
    for (ArtifactType type : ArtifactType.values())
      for (int status : REFUSALS) {
        FakeHttp http = refusingWrites(status);
        String tool = "create_" + type.noun;
        McpSchema.CallToolResult result = invoke(http, tool,
            Map.of("artifact", "type: " + type.noun + "\nname: Demo\n"));

        assertRefused(result, status, tool);
        assertEquals(List.of("POST"), http.calls.stream().map(Call::method).toList(),
            tool + ": nothing is read back after a refused create");
      }
  }

  @Test void update_reports_a_refused_write_as_an_error_without_re_reading()
  {
    for (ArtifactType type : ArtifactType.values())
      for (int status : REFUSALS) {
        FakeHttp http = refusingWrites(status);
        String tool = "update_" + type.noun;
        McpSchema.CallToolResult result = invoke(http, tool, Map.of(
            "id", type.pathSegment + "/U1", "artifact", "type: " + type.noun + "\nname: Demo\n"));

        assertRefused(result, status, tool);
        assertEquals(List.of("GET", "PUT"), http.calls.stream().map(Call::method).toList(),
            tool + ": the stored artifact is not read back as if the write had happened");
      }
  }

  @Test void delete_reports_a_refused_write_as_an_error()
  {
    for (ArtifactType type : ArtifactType.values())
      for (int status : REFUSALS) {
        FakeHttp http = refusingWrites(status);
        String tool = "delete_" + type.noun;
        McpSchema.CallToolResult result = invoke(http, tool, Map.of("id", type.pathSegment + "/D1"));

        assertRefused(result, status, tool);
        assertFalse(text(result).contains("Deleted"), tool + ": " + text(result));
        assertEquals(List.of("GET", "DELETE"), http.calls.stream().map(Call::method).toList(), tool);
      }
  }

  @Test void non_2xx_surfaces_as_error_with_status_and_body()
  {
    McpSchema.CallToolResult result = invoke(new FakeHttp(404, "{\"errorKey\":\"notFound\"}"),
        "get_template", Map.of("id", "https://repo.metadatacenter.org/templates/missing"));

    assertTrue(result.isError(), "a 404 must be an error result");
    assertTrue(text(result).contains("404") && text(result).contains("notFound"),
        "error should carry status and server body; got: " + text(result));
  }

  @Test void missing_api_key_is_diagnosed_before_a_live_request()
  {
    CedarHttp http = new DefaultCedarHttp(new CedarConfig("http://127.0.0.1:1", ""));

    McpSchema.CallToolResult result = invoke(http, "get_template", Map.of("id", TEMPLATE_IRI));

    assertTrue(result.isError());
    assertTrue(text(result).contains("CEDAR_API_KEY"), text(result));
    assertTrue(text(result).contains("restart the MCP server"), text(result));
  }

  @Test void validate_reads_the_kind_from_the_yaml_type()
  {
    FakeHttp http = new FakeHttp(200, "{\"validates\":\"true\",\"warnings\":[],\"errors\":[]}");
    String yaml = "type: element\nname: Address\n";

    McpSchema.CallToolResult result = ValidateArtifactTool.create(http).handler()
        .apply(null, ToolCalls.request("validate_artifact", Map.of("artifact", yaml)));

    assertFalse(result.isError(), text(result));
    assertEquals("/artifact-validations/element", http.last().path());
    assertEquals(yaml, http.last().body(), "the YAML is validated as written");
    assertEquals(ArtifactFormat.YAML, http.last().bodyFormat());
  }

  @Test void validate_reads_the_kind_from_the_json_ld_type()
  {
    FakeHttp http = new FakeHttp(200, "{\"validates\":\"true\"}");
    String json = "{\"@type\":\"" + TEMPLATE_TYPE_IRI + "\",\"schema:name\":\"X\"}";

    McpSchema.CallToolResult result = ValidateArtifactTool.create(http).handler()
        .apply(null, ToolCalls.request("validate_artifact", Map.of("artifact", json)));

    assertFalse(result.isError(), text(result));
    assertEquals("/artifact-validations/template", http.last().path());
    assertEquals(json, http.last().body(), "JSON should be validated as-is");
    assertEquals(ArtifactFormat.JSON, http.last().bodyFormat());
  }

  @Test void create_requires_artifact()
  {
    McpSchema.CallToolResult result = invoke(new FakeHttp(201, "{}"), "create_field", Map.of());
    assertTrue(result.isError());
    assertTrue(text(result).contains("artifact"));
  }

  @Test void instance_writes_and_validation_preserve_typed_blanks_and_named_attributes()
  {
    String yaml = SPARSE_INSTANCE_YAML + """
        children:
          Frozen:
            - {datatype: xsd:boolean, value: false}
            - {datatype: xsd:boolean, value: null}
            - {datatype: xsd:boolean, value: true}
          Visits:
            - type: element-instance
        attributeGroups:
          Custom Properties:
            color:
              propertyIri: https://example.org/color
              value: red
            size:
              propertyIri: https://example.org/size
        """;
    FakeHttp http = new FakeHttp(201, yaml);
    var created = invoke(http, "create_instance", Map.of("artifact", yaml));
    assertFalse(created.isError(), text(created));
    assertEquals(yaml, http.write().body());

    String stored = yaml + "id: " + INSTANCE_IRI + "\n";
    http = new FakeHttp(200, stored);
    var updated = invoke(http, "update_instance", Map.of("id", INSTANCE_IRI, "artifact", stored));
    assertFalse(updated.isError(), text(updated));
    assertEquals("PUT", http.write().method());
    assertEquals(stored, http.write().body());

    http = new FakeHttp(200, "{}");
    var validated = ValidateArtifactTool.create(http).handler()
        .apply(null, ToolCalls.request("validate_artifact", Map.of("artifact", yaml)));
    assertFalse(validated.isError(), text(validated));
    assertEquals(yaml, http.last().body());
    assertEquals(ArtifactFormat.YAML, http.last().bodyFormat());
  }

  @Test void create_instance_sends_the_sparse_yaml_as_it_was_written()
  {
    // The server completes it against its template; nothing is fetched or converted here.
    FakeHttp http = new FakeHttp(201, "type: instance\n");

    McpSchema.CallToolResult result = invoke(http, "create_instance",
        Map.of("artifact", SPARSE_INSTANCE_YAML));

    assertFalse(result.isError(), text(result));
    assertEquals(1, http.calls.size(), "no template lookup: the write is the only call");
    assertEquals("POST", http.last().method());
    assertEquals("/template-instances", http.last().path());
    assertEquals(SPARSE_INSTANCE_YAML, http.last().body(), "the YAML travels unaltered");
    assertEquals(ArtifactFormat.YAML, http.last().bodyFormat());
  }

  private static final String LIFECYCLE_UUID = "11111111-1111-4111-8111-111111111111";
  private static final String DRAFT_UUID = "22222222-2222-4222-8222-222222222222";
  private static final String FOLDER = "folders/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
  private static final List<ArtifactType> VERSIONED = List.of(ArtifactType.TEMPLATE, ArtifactType.ELEMENT,
      ArtifactType.FIELD, ArtifactType.VALUE_CONSTRAINT);

  private static String iri(ArtifactType type, String uuid)
  {
    return "https://repo.metadatacenter.org/" + type.pathSegment + "/" + uuid;
  }

  /** A server that answers writes with a folder record and artifact reads with the artifact. */
  private static FakeHttp lifecycleServer(ArtifactType type, int writeStatus, int rereadStatus)
  {
    return new FakeHttp(200, "") {
      @Override CedarResponse respond(String method, String pathAndQuery)
      {
        if (!method.equals("GET"))
          return new CedarResponse(writeStatus, "{\"@id\":\"" + iri(type, DRAFT_UUID) + "\",\"isOpen\":true}", null);
        if (pathAndQuery.endsWith("/details"))
          return new CedarResponse(200, "{}", "\"graph-4\"");
        boolean written = calls.stream().anyMatch(c -> !c.method().equals("GET"));
        return written && rereadStatus != 200
            ? new CedarResponse(rereadStatus, "gone", null)
            : new CedarResponse(200, "type: " + type.noun + "\nname: Stored\n", ETAG);
      }
    };
  }

  @Test void publish_asserts_the_artifact_revision_and_returns_the_published_artifact()
  {
    for (ArtifactType type : VERSIONED) {
      FakeHttp http = lifecycleServer(type, 200, 200);
      var result = invoke(http, "publish_" + type.noun, Map.of("id", iri(type, LIFECYCLE_UUID), "version", "1.0.0"));

      assertFalse(result.isError(), text(result));
      assertEquals("type: " + type.noun + "\nname: Stored\n", text(result));
      String read = "/" + type.pathSegment + "/" + LIFECYCLE_UUID + "?compact=true";
      assertEquals(List.of(
          new Call("GET", read, null, null, ArtifactFormat.YAML, null),
          new Call("PATCH", "/" + type.pathSegment + "/" + LIFECYCLE_UUID + "/publication",
              "{\"newVersion\":\"1.0.0\"}", ArtifactFormat.JSON, ArtifactFormat.JSON, ETAG),
          new Call("GET", read, null, null, ArtifactFormat.YAML, null)), http.calls);
    }
  }

  @Test void renumber_draft_asserts_the_artifact_revision_and_returns_the_renumbered_artifact()
  {
    for (ArtifactType type : VERSIONED) {
      FakeHttp http = lifecycleServer(type, 200, 200);
      var result = invoke(http, "renumber_" + type.noun + "_draft",
          Map.of("id", iri(type, LIFECYCLE_UUID), "version", "2.0.0"));

      assertFalse(result.isError(), text(result));
      assertEquals("type: " + type.noun + "\nname: Stored\n", text(result));
      String read = "/" + type.pathSegment + "/" + LIFECYCLE_UUID + "?compact=true";
      assertEquals(List.of(
          new Call("GET", read, null, null, ArtifactFormat.YAML, null),
          new Call("PATCH", "/" + type.pathSegment + "/" + LIFECYCLE_UUID + "/version",
              "{\"newVersion\":\"2.0.0\"}", ArtifactFormat.JSON, ArtifactFormat.JSON, ETAG),
          new Call("GET", read, null, null, ArtifactFormat.YAML, null)), http.calls);
    }

    FakeHttp jsonHttp = lifecycleServer(ArtifactType.TEMPLATE, 200, 200);
    var jsonResult = invoke(jsonHttp, "renumber_template_draft",
        Map.of("id", "templates/" + LIFECYCLE_UUID, "version", "2.0.0", "format", "json"));
    assertFalse(jsonResult.isError(), text(jsonResult));
    assertEquals(ArtifactFormat.JSON, jsonHttp.last().accept());
    assertEquals("/templates/" + LIFECYCLE_UUID, jsonHttp.last().path());
    assertTrue(ArtifactCrudTools.all(jsonHttp).stream()
        .noneMatch(rt -> rt.tool().name().equals("renumber_instance_draft")));
  }

  @Test void renumber_draft_refuses_missing_or_wrong_type_arguments_before_any_request()
  {
    for (Map<String, Object> bad : List.<Map<String, Object>>of(
        Map.of("version", "2.0.0"),
        Map.of("id", "   ", "version", "2.0.0"),
        Map.of("id", "templates/" + LIFECYCLE_UUID),
        Map.of("id", "templates/" + LIFECYCLE_UUID, "version", " "),
        Map.of("id", "template-fields/" + LIFECYCLE_UUID, "version", "2.0.0"))) {
      FakeHttp http = lifecycleServer(ArtifactType.TEMPLATE, 200, 200);
      var result = invoke(http, "renumber_template_draft", bad);
      assertTrue(result.isError(), bad + ": " + text(result));
      assertTrue(http.calls.isEmpty(), bad + " sent " + http.calls);
    }
  }

  @Test void create_draft_names_the_source_and_folder_and_returns_the_new_draft()
  {
    for (ArtifactType type : VERSIONED)
      for (String id : List.of(iri(type, LIFECYCLE_UUID), type.pathSegment + "/" + LIFECYCLE_UUID, LIFECYCLE_UUID)) {
        FakeHttp http = lifecycleServer(type, 201, 200);
        var result = invoke(http, "create_" + type.noun + "_draft", Map.of("id", id, "version", "1.1.0",
            "folder_id", "https://repo.metadatacenter.org/" + FOLDER));

        assertFalse(result.isError(), text(result));
        assertEquals("type: " + type.noun + "\nname: Stored\n", text(result));
        assertEquals(List.of(
            new Call("POST", "/command/create-draft-artifact", "{\"@id\":\"" + type.pathSegment + "/"
                + LIFECYCLE_UUID + "\",\"newVersion\":\"1.1.0\",\"folderId\":\"" + FOLDER
                + "\",\"propagateSharing\":false}", ArtifactFormat.JSON, ArtifactFormat.JSON, null),
            new Call("GET", "/" + type.pathSegment + "/" + DRAFT_UUID + "?compact=true", null, null,
                ArtifactFormat.YAML, null)), http.calls);
      }
  }

  @Test void create_draft_copies_sharing_only_when_asked_and_keeps_a_legacy_identity_absolute()
  {
    String legacy = "https://repo.metadatacenter.net/templates/" + LIFECYCLE_UUID;
    FakeHttp http = lifecycleServer(ArtifactType.TEMPLATE, 201, 200);
    var result = invoke(http, "create_template_draft", Map.of("id", legacy, "version", "1.1.0",
        "folder_id", FOLDER, "propagate_sharing", true, "format", "json"));
    assertFalse(result.isError(), text(result));
    assertTrue(http.write().body().contains("\"@id\":\"" + legacy + "\""), http.write().body());
    assertTrue(http.write().body().contains("\"propagateSharing\":true"), http.write().body());
    assertEquals(ArtifactFormat.JSON, http.last().accept());
  }

  @Test void create_draft_refuses_missing_or_mistyped_arguments_before_any_request()
  {
    Map<String, Object> valid = Map.of("id", "templates/" + LIFECYCLE_UUID, "version", "1.1.0", "folder_id", FOLDER);
    for (Map.Entry<String, Object> change : List.<Map.Entry<String, Object>>of(
        Map.entry("id", ""), Map.entry("version", " "), Map.entry("folder_id", " "), Map.entry("folder_id", 7),
        Map.entry("folder_id", "templates/" + LIFECYCLE_UUID), Map.entry("propagate_sharing", "true"),
        Map.entry("id", "template-fields/" + LIFECYCLE_UUID), Map.entry("id", iri(ArtifactType.FIELD, LIFECYCLE_UUID)),
        Map.entry("id", "https://repo.metadatacenter.net/template-fields/" + LIFECYCLE_UUID),
        Map.entry("id", "templates/not-a-uuid"))) {
      FakeHttp http = lifecycleServer(ArtifactType.TEMPLATE, 201, 200);
      Map<String, Object> args = new java.util.HashMap<>(valid);
      args.put(change.getKey(), change.getValue());
      var result = invoke(http, "create_template_draft", args);
      assertTrue(result.isError(), change + ": " + text(result));
      assertTrue(http.calls.isEmpty(), change + " sent " + http.calls);
    }
    for (String missing : valid.keySet()) {
      FakeHttp http = lifecycleServer(ArtifactType.TEMPLATE, 201, 200);
      Map<String, Object> args = new java.util.HashMap<>(valid);
      args.remove(missing);
      assertTrue(invoke(http, "create_template_draft", args).isError(), missing);
      assertTrue(http.calls.isEmpty(), missing);
    }
  }

  @Test void set_open_patches_one_property_against_the_graph_revision()
  {
    for (ArtifactType type : ArtifactType.values())
      for (boolean open : List.of(true, false)) {
        FakeHttp http = lifecycleServer(type, 200, 200);
        var result = invoke(http, "set_" + type.noun + "_open", Map.of("id", iri(type, LIFECYCLE_UUID), "open", open));

        assertFalse(result.isError(), text(result));
        assertTrue(text(result).contains("\"isOpen\":true"), text(result));
        String path = "/" + type.pathSegment + "/" + LIFECYCLE_UUID;
        assertEquals(List.of(
            new Call("GET", path + "/details", null, null, ArtifactFormat.JSON, null),
            new Call("PATCH", path, "{\"isOpen\":" + open + "}", ArtifactFormat.JSON_MERGE_PATCH,
                ArtifactFormat.JSON, "\"graph-4\"")), http.calls);
      }
    assertEquals("application/merge-patch+json", ArtifactFormat.JSON_MERGE_PATCH.mediaType());
    assertEquals(ArtifactFormat.YAML, ArtifactFormat.fromArgument("json_merge_patch"));
  }

  @Test void set_open_requires_a_boolean_before_any_request()
  {
    for (Object open : List.of("true", "false", 1, List.of(true))) {
      FakeHttp http = lifecycleServer(ArtifactType.TEMPLATE, 200, 200);
      assertTrue(invoke(http, "set_template_open", Map.of("id", TEMPLATE_IRI, "open", open)).isError(), open.toString());
      assertTrue(http.calls.isEmpty(), open.toString());
    }
    FakeHttp http = lifecycleServer(ArtifactType.TEMPLATE, 200, 200);
    assertTrue(invoke(http, "set_template_open", Map.of("id", TEMPLATE_IRI)).isError());
    assertTrue(http.calls.isEmpty());
  }

  @Test void lifecycle_writes_report_a_refusal_without_re_reading()
  {
    Map<String, Map<String, Object>> writes = Map.of(
        "publish_template", Map.of("id", TEMPLATE_IRI, "version", "1.0.0"),
        "renumber_template_draft", Map.of("id", TEMPLATE_IRI, "version", "2.0.0"),
        "create_template_draft", Map.of("id", TEMPLATE_IRI, "version", "1.1.0", "folder_id", FOLDER),
        "set_template_open", Map.of("id", TEMPLATE_IRI, "open", true));
    for (int status : List.of(400, 403, 409, 412, 428, 503))
      writes.forEach((name, args) -> {
        FakeHttp http = refusingWrites(status);
        assertRefused(invoke(http, name, args), status, name);
        assertFalse(http.last().method().equals("GET"), name + " read again after a refusal: " + http.calls);
      });
    for (String name : List.of("publish_template", "renumber_template_draft", "set_template_open")) {
      FakeHttp http = new FakeHttp(404, "{\"errorKey\":\"notFound\"}");
      var result = invoke(http, name, writes.get(name));
      assertTrue(result.isError() && text(result).contains("HTTP 404"), text(result));
      assertEquals(1, http.calls.size(), name + " wrote after its read failed");
    }
  }

  @Test void lifecycle_writes_fall_back_to_the_record_when_the_re_read_fails()
  {
    FakeHttp http = lifecycleServer(ArtifactType.TEMPLATE, 200, 404);
    var published = invoke(http, "publish_template", Map.of("id", TEMPLATE_IRI, "version", "1.0.0"));
    assertFalse(published.isError(), text(published));
    assertTrue(text(published).contains("was published, but re-reading it returned HTTP 404"), text(published));

    http = lifecycleServer(ArtifactType.TEMPLATE, 200, 404);
    var renumbered = invoke(http, "renumber_template_draft", Map.of("id", TEMPLATE_IRI, "version", "2.0.0"));
    assertFalse(renumbered.isError(), text(renumbered));
    assertTrue(text(renumbered).contains("was renumbered, but re-reading it returned HTTP 404"), text(renumbered));

    http = lifecycleServer(ArtifactType.TEMPLATE, 201, 404);
    Map<String, Object> draft = Map.of("id", TEMPLATE_IRI, "version", "1.1.0", "folder_id", FOLDER);
    var drafted = invoke(http, "create_template_draft", draft);
    assertFalse(drafted.isError(), text(drafted));
    assertTrue(text(drafted).contains(DRAFT_UUID) && text(drafted).contains("was created as a draft"), text(drafted));

    http = new FakeHttp(201, "{}");
    var unnamed = invoke(http, "create_template_draft", draft);
    assertFalse(unnamed.isError(), text(unnamed));
    assertTrue(text(unnamed).contains("names no identifier"), text(unnamed));
    assertEquals(1, http.calls.size());
  }

  @Test void lifecycle_descriptions_state_what_cannot_be_undone_and_what_becomes_public()
  {
    FakeHttp http = new FakeHttp(200, "{}");
    for (ArtifactType type : ArtifactType.values()) {
      String open = tool(http, "set_" + type.noun + "_open").tool().description();
      for (String phrase : List.of("WRITES", "CHANGES PUBLIC VISIBILITY", "without signing in", "Confirm with the user"))
        assertTrue(open.contains(phrase), open);
      if (type == ArtifactType.INSTANCE)
        continue;
      String publish = tool(http, "publish_" + type.noun).tool().description();
      for (String phrase : List.of("WRITES", "PUBLISHING CANNOT BE UNDONE", "Confirm the", "latest version"))
        assertTrue(publish.contains(phrase), publish);
      String renumber = tool(http, "renumber_" + type.noun + "_draft").tool().description();
      for (String phrase : List.of("WRITES", "pav:version", "Confirm the", "no successor", "strictly greater"))
        assertTrue(renumber.contains(phrase), renumber);
      String draft = tool(http, "create_" + type.noun + "_draft").tool().description();
      for (String phrase : List.of("WRITES", "must be published and the latest", "at most one successor", "Confirm the"))
        assertTrue(draft.contains(phrase), draft);
    }
  }

  @Test void publish_value_constraint_fetches_etag_and_patches_publication()
  {
    String vcId = "https://repo.metadatacenter.org/value-constraints/11111111-1111-4111-8111-111111111111";
    FakeHttp http = new FakeHttp(200, "type: value-constraint\nstatus: bibo:published\n");

    McpSchema.CallToolResult result = invoke(http, "publish_value_constraint",
        Map.of("id", vcId, "version", "1.0.0"));

    assertFalse(result.isError(), text(result));
    assertEquals(3, http.calls.size());
    assertEquals("GET", http.first().method());
    assertEquals("PATCH", http.write().method());
    assertTrue(http.write().path().endsWith("/publication"), http.write().path());
    assertEquals(ETAG, http.write().ifMatch());
    assertEquals("{\"newVersion\":\"1.0.0\"}", http.write().body());
    assertEquals(ArtifactFormat.JSON, http.write().bodyFormat());
  }

  @Test void list_value_constraint_references_calls_references_endpoint()
  {
    String vcId = "https://repo.metadatacenter.org/value-constraints/11111111-1111-4111-8111-111111111111";
    String body = "{\"totalCount\":2,\"restrictedCount\":1,\"references\":[{\"@id\":\"https://repo.metadatacenter.org/template-fields/f1\"}]}";
    FakeHttp http = new FakeHttp(200, body);

    McpSchema.CallToolResult result = invoke(http, "list_value_constraint_references", Map.of("id", vcId));

    assertFalse(result.isError(), text(result));
    assertEquals(1, http.calls.size());
    assertEquals("GET", http.last().method());
    assertTrue(http.last().path().endsWith("/references"), http.last().path());
    assertEquals(ArtifactFormat.JSON, http.last().accept());
    assertEquals(body, text(result));
  }

  @Test void update_field_with_detach_bindings_appends_query_parameter()
  {
    String fieldId = "https://repo.metadatacenter.org/template-fields/22222222-2222-4222-8222-222222222222";
    String yaml = "type: text-field\nname: Detached\n";
    FakeHttp http = new FakeHttp(200, yaml);

    McpSchema.CallToolResult result = invoke(http, "update_field",
        Map.of("id", fieldId, "artifact", yaml, "detach_bindings", true));

    assertFalse(result.isError(), text(result));
    assertEquals("PUT", http.write().method());
    assertTrue(http.write().path().endsWith("?detach_bindings=true"), http.write().path());
  }


  @Test void create_with_folder_id_appends_encoded_query_param_for_all_types()
  {
    String folderIri = "https://repo.metadatacenter.org/folders/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
    String folderSelector = "folders/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
    for (ArtifactType type : ArtifactType.values()) {
      FakeHttp http = new FakeHttp(201, "type: " + type.noun + "\nname: Placed\n");
      McpSchema.CallToolResult result = invoke(http, "create_" + type.noun, Map.of(
          "artifact", "type: " + type.noun + "\nname: Placed\n",
          "folder_id", folderIri));
      assertFalse(result.isError(), type + ": " + text(result));
      assertEquals("POST", http.write().method());
      assertEquals("/" + type.pathSegment + "?folder_id=folders%2Faaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
          http.write().path(), type.toString());

      FakeHttp http2 = new FakeHttp(201, "type: " + type.noun + "\nname: Placed\n");
      McpSchema.CallToolResult result2 = invoke(http2, "create_" + type.noun, Map.of(
          "artifact", "type: " + type.noun + "\nname: Placed\n",
          "folder_id", folderSelector));
      assertFalse(result2.isError(), type + ": " + text(result2));
      assertEquals("/" + type.pathSegment + "?folder_id=folders%2Faaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
          http2.write().path(), type.toString());
    }
  }

  @Test void create_rejects_blank_or_non_folder_folder_id()
  {
    FakeHttp http = new FakeHttp(201, "type: template\nname: Demo\n");
    McpSchema.CallToolResult blank = invoke(http, "create_template", Map.of(
        "artifact", "type: template\nname: Demo\n", "folder_id", "   "));
    assertTrue(blank.isError(), text(blank));
    assertTrue(http.calls.isEmpty());

    McpSchema.CallToolResult wrongType = invoke(http, "create_template", Map.of(
        "artifact", "type: template\nname: Demo\n",
        "folder_id", "templates/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"));
    assertTrue(wrongType.isError(), text(wrongType));
    assertTrue(http.calls.isEmpty());
  }

  @Test void details_report_and_versions_tools_hit_expected_read_only_endpoints()
  {
    String uuid = "11111111-1111-4111-8111-111111111111";
    for (ArtifactType type : ArtifactType.values()) {
      String id = "https://repo.metadatacenter.org/" + type.pathSegment + "/" + uuid;

      FakeHttp detailsHttp = new FakeHttp(200, "{\"@id\":\"" + id + "\"}");
      McpSchema.CallToolResult d = invoke(detailsHttp, "get_" + type.noun + "_details", Map.of("id", id));
      assertFalse(d.isError(), text(d));
      assertEquals(1, detailsHttp.calls.size());
      assertEquals("GET", detailsHttp.last().method());
      assertEquals("/" + type.pathSegment + "/" + uuid + "/details", detailsHttp.last().path());
      assertEquals(ArtifactFormat.JSON, detailsHttp.last().accept());

      FakeHttp reportHttp = new FakeHttp(200, "{\"valid\":true}");
      McpSchema.CallToolResult r = invoke(reportHttp, "get_" + type.noun + "_report", Map.of("id", id));
      assertFalse(r.isError(), text(r));
      assertEquals(1, reportHttp.calls.size());
      assertEquals("GET", reportHttp.last().method());
      assertEquals("/" + type.pathSegment + "/" + uuid + "/report", reportHttp.last().path());
      assertEquals(ArtifactFormat.JSON, reportHttp.last().accept());

      if (type != ArtifactType.INSTANCE) {
        String description = tool(detailsHttp, "get_" + type.noun + "_versions").tool().description();
        assertTrue(description.contains("versions the caller can read"), description);
        assertTrue(description.contains("newest first"), description);
        assertFalse(description.toLowerCase(java.util.Locale.ROOT).contains("all versions"), description);

        FakeHttp versionsHttp = new FakeHttp(200, "[{\"version\":\"0.0.1\"}]");
        McpSchema.CallToolResult v = invoke(versionsHttp, "get_" + type.noun + "_versions", Map.of("id", id));
        assertFalse(v.isError(), text(v));
        assertEquals(1, versionsHttp.calls.size());
        assertEquals("GET", versionsHttp.last().method());
        assertEquals("/" + type.pathSegment + "/" + uuid + "/versions", versionsHttp.last().path());
        assertEquals(ArtifactFormat.JSON, versionsHttp.last().accept());
      } else {
        assertTrue(ArtifactCrudTools.all(detailsHttp).stream()
            .noneMatch(rt -> rt.tool().name().equals("get_instance_versions")));
      }
    }
  }

  // helpers

  private static final String SPARSE_INSTANCE_YAML =
      "type: instance\nname: Study Instance\nisBasedOn: " + TEMPLATE_IRI + "\n";

  private static McpSchema.CallToolResult invoke(CedarHttp http, String toolName, Map<String, Object> args)
  {
    ArtifactCrudTools.RegisteredTool tool = tool(http, toolName);
    return tool.handler().apply(null, ToolCalls.request(toolName, args));
  }

  private static ArtifactCrudTools.RegisteredTool tool(CedarHttp http, String toolName)
  {
    return ArtifactCrudTools.all(http).stream()
        .filter(rt -> rt.tool().name().equals(toolName))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("no such tool: " + toolName));
  }

  /** The value a YAML mapping holds under a key. */
  private static Node entry(MappingNode mapping, String key)
  {
    return mapping.getValue().stream()
        .filter(pair -> pair.getKeyNode() instanceof ScalarNode name && name.getValue().equals(key))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no " + key + " in the YAML sent"))
        .getValueNode();
  }

  private static String text(McpSchema.CallToolResult result)
  {
    assertNotNull(result.content());
    return ((McpSchema.TextContent) result.content().get(0)).text();
  }
}
