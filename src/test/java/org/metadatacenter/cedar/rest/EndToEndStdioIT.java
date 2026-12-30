package org.metadatacenter.cedar.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * End-to-end integration test that launches the shaded jar and speaks JSON-RPC over its real
 * stdin/stdout. This catches startup, shading, stdio framing, and tool-registration failures that
 * in-process tests cannot expose. Search uses a loopback stub and a synthetic
 * credential. No test contacts CEDAR.
 *
 * <p>Failsafe runs this untagged {@code *IT} during the default {@code mvn verify} lifecycle,
 * after the shaded jar has been built.
 */
final class EndToEndStdioIT
{
  private static final Duration PROCESS_TIMEOUT = Duration.ofSeconds(30);
  private static final Duration READ_TIMEOUT = Duration.ofSeconds(10);
  private static final String DEFAULT_TARGET =
      "https://resource.metadatacenter.org:443 (default production, CEDAR_BASE_URL unset or blank)";

  private final ObjectMapper jackson = new ObjectMapper();

  @Test void shaded_jar_initializes_lists_tools_and_pings() throws Exception
  {
    Process server = jarProcess().start();
    StringBuilder stderr = drainStderr(server);
    BufferedReader stdout = new BufferedReader(
        new InputStreamReader(server.getInputStream(), StandardCharsets.UTF_8));

    try (Writer stdin = new OutputStreamWriter(server.getOutputStream(), StandardCharsets.UTF_8)) {
      String version = initialize(stdin, stdout, stderr);

      send(stdin, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
      JsonNode listed = readResponse(stdout, stderr);
      assertEquals(2, listed.path("id").asInt());
      List<String> names = new ArrayList<>();
      listed.path("result").path("tools").forEach(tool -> {
        names.add(tool.path("name").asText());
        if (Set.of("create_instance", "update_instance", "validate_artifact").contains(tool.path("name").asText())) {
          String help = tool.path("description").asText();
          assertTrue(help.contains("datatype: xsd:boolean, value: null"), help);
          assertTrue(help.contains("propertyIri: https://example.org/size"), help);
          assertFalse(help.contains("YAML has no way"), help);
        }
        if ("ping".equals(tool.path("name").asText())) {
          JsonNode schema = tool.path("inputSchema");
          assertEquals("object", schema.path("type").asText());
          assertEquals(1, schema.path("properties").size());
          assertEquals("string", schema.at("/properties/message/type").asText());
          assertEquals(jackson.valueToTree(List.of("message")), schema.path("required"));
          assertFalse(schema.path("additionalProperties").asBoolean(true));
          String help = tool.path("description").asText();
          for (String phrase : List.of("Before writes", "CEDAR_BASE_URL", "production", "no network", "Restart"))
            assertTrue(help.contains(phrase), help);
        }
        JsonNode override = tool.at("/inputSchema/properties/allow_breaking_update");
        if ("update_template".equals(tool.path("name").asText())) {
          assertEquals("boolean", override.path("type").asText());
          assertFalse(override.path("default").asBoolean(true));
          assertFalse(tool.at("/inputSchema/required").toString().contains("allow_breaking_update"));
          String help = tool.path("description").asText();
          for (String phrase : List.of("HTTP 409", "templateReferencedInInstances", "numberOfHiddenInstances"))
            assertTrue(help.contains(phrase), help);
        } else {
          assertTrue(override.isMissingNode(), tool.path("name").asText());
        }
        if ("search_resources".equals(tool.path("name").asText())) {
          assertTrue(tool.at("/annotations/readOnlyHint").asBoolean());
          JsonNode schema = tool.path("inputSchema");
          assertFalse(schema.path("additionalProperties").asBoolean(true));
          assertTrue(schema.path("required").isEmpty());
          assertEquals(Set.of("q", "resource_types", "datatype", "value_count", "min_values", "max_values",
              "category_id", "sharing", "version", "publication_status", "sort", "limit", "offset"),
              schema.path("properties").properties().stream().map(Map.Entry::getKey).collect(Collectors.toSet()));
          assertEquals(500, schema.at("/properties/limit/maximum").asInt());
          assertEquals(1, schema.at("/properties/value_count/minimum").asInt());
          assertEquals("integer", schema.at("/properties/offset/type").asText());
          String queryHelp = schema.at("/properties/q/description").asText();
          assertTrue(queryHelp.contains("[pv]smoker") && queryHelp.contains("[pv]="), queryHelp);
        }
      });
      for (String noun : List.of("template", "element", "field", "instance", "value_constraint"))
        for (String verb : List.of("get", "create", "update", "delete"))
          assertTrue(names.contains(verb + "_" + noun),
              "missing " + verb + "_" + noun + "; got " + names);
      for (String noun : List.of("template", "element", "field", "value_constraint"))
        for (String name : List.of("publish_" + noun, "renumber_" + noun + "_draft", "create_" + noun + "_draft",
            "set_" + noun + "_open"))
          assertTrue(names.contains(name), "missing " + name + "; got " + names);
      assertTrue(names.contains("set_instance_open"), "missing set_instance_open; got " + names);
      assertTrue(names.contains("list_value_constraint_references"), "missing list_value_constraint_references; got " + names);
      assertTrue(names.contains("search_resources"), "missing search_resources; got " + names);
      assertTrue(names.contains("validate_artifact"), "missing validate_artifact; got " + names);
      assertTrue(names.contains("ping"), "missing ping; got " + names);
      for (String noun : List.of("template", "element", "field", "value_constraint", "instance")) {
        assertTrue(names.contains("get_" + noun + "_details"), "missing get_" + noun + "_details; got " + names);
        assertTrue(names.contains("get_" + noun + "_report"), "missing get_" + noun + "_report; got " + names);
        if (!"instance".equals(noun))
          assertTrue(names.contains("get_" + noun + "_versions"), "missing get_" + noun + "_versions; got " + names);
      }
      assertEquals(55, names.size(), "unexpected registered tools: " + names);

      assertEquals("pong: it (cedar-artifact-rest-mcp " + version + ") CEDAR target: "
          + "http://127.0.0.1:1 (explicit CEDAR_BASE_URL)", ping(stdin, stdout, stderr, 3, "it"));
    } finally {
      stop(server);
    }
  }

  @Test void the_running_jar_keeps_its_target_until_the_client_respawns_it() throws Exception
  {
    ProcessBuilder client = jarProcess();
    client.environment().remove("CEDAR_BASE_URL");
    Process server = client.start();
    StringBuilder stderr = drainStderr(server);
    try (Writer stdin = server.outputWriter(StandardCharsets.UTF_8);
         BufferedReader stdout = server.inputReader(StandardCharsets.UTF_8)) {
      String version = initialize(stdin, stdout, stderr);
      String expected = "pong: check (cedar-artifact-rest-mcp " + version + ") CEDAR target: " + DEFAULT_TARGET;
      assertEquals(expected, ping(stdin, stdout, stderr, 2, "check"));
      client.environment().put("CEDAR_BASE_URL", " https://sandbox.example:9443/private/// ");
      assertEquals(expected, ping(stdin, stdout, stderr, 3, "check"));
    } finally {
      stop(server);
    }
    assertStartupTarget(client, "https://sandbox.example:9443 (explicit CEDAR_BASE_URL, non-root base path hidden)");
  }

  @Test void blank_explicit_production_and_invalid_urls_are_distinct_without_a_key() throws Exception
  {
    ProcessBuilder client = jarProcess();
    client.environment().put("CEDAR_BASE_URL", " \t ");
    assertStartupTarget(client, DEFAULT_TARGET);
    client.environment().put("CEDAR_BASE_URL", "https://resource.metadatacenter.org/");
    assertStartupTarget(client, "https://resource.metadatacenter.org:443 (explicit CEDAR_BASE_URL, production host)");
    client.environment().put("CEDAR_BASE_URL", "https://private:user@host.example/tenant?token=private#fragment");
    assertStartupTarget(client, "invalid CEDAR_BASE_URL (explicit)");
  }

  private void assertStartupTarget(ProcessBuilder client, String target) throws Exception
  {
    Process server = client.start();
    StringBuilder stderr = drainStderr(server);
    try (Writer stdin = server.outputWriter(StandardCharsets.UTF_8);
         BufferedReader stdout = server.inputReader(StandardCharsets.UTF_8)) {
      String version = initialize(stdin, stdout, stderr);
      assertEquals("pong: check (cedar-artifact-rest-mcp " + version + ") CEDAR target: " + target,
          ping(stdin, stdout, stderr, 2, "check"));
      assertFalse(snapshot(stderr).contains("private"));
    } finally {
      stop(server);
    }
  }

  @Test void shaded_jar_searches_a_loopback_server_and_returns_the_page_or_error_over_stdio() throws Exception
  {
    List<String> requests = new CopyOnWriteArrayList<>();
    HttpServer stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    stub.createContext("/", exchange -> {
      try (exchange) {
        requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().toASCIIString());
        boolean first = requests.size() == 1;
        String body = first ? SearchResourcesToolTest.PAGE : "Invalid expression " + exchange.getRequestHeaders()
            .getFirst("Authorization");
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(first ? 200 : 400, bytes.length);
        exchange.getResponseBody().write(bytes);
      }
    });
    stub.start();
    try {
      ProcessBuilder builder = jarProcess();
      String origin = "http://127.0.0.1:" + stub.getAddress().getPort();
      builder.environment().put("CEDAR_BASE_URL", origin + "/api/");
      builder.environment().put("CEDAR_API_KEY", "apiKey stdio-test-only");
      Process server = builder.start();
      StringBuilder stderr = drainStderr(server);
      try (Writer stdin = new OutputStreamWriter(server.getOutputStream(), StandardCharsets.UTF_8);
           BufferedReader stdout = new BufferedReader(new InputStreamReader(server.getInputStream(), StandardCharsets.UTF_8))) {
        String version = initialize(stdin, stdout, stderr);
        assertEquals("pong: [REDACTED] apiKey [REDACTED] (cedar-artifact-rest-mcp " + version
                + ") CEDAR target: " + origin + " (explicit CEDAR_BASE_URL, non-root base path hidden)",
            ping(stdin, stdout, stderr, 10, "stdio-test-only apiKey stdio-test-only"));
        assertTrue(requests.isEmpty(), "ping contacted the resource server");
        String conflict = search(stdin, stdout, stderr, 2, Map.of("value_count", 2, "max_values", 3), true);
        assertTrue(conflict.contains("value_count"), conflict);
        assertTrue(requests.isEmpty());

        String page = search(stdin, stdout, stderr, 3, Map.of("q", "[pv]=Yes AND [pv]=No",
            "resource_types", "value-constraint", "value_count", 2, "limit", 1), false);
        assertEquals(SearchResourcesToolTest.PAGE, page);

        String error = search(stdin, stdout, stderr, 4, Map.of("q", "Rad AND ("), true);
        assertEquals("CEDAR returned HTTP 400: Invalid expression apiKey [REDACTED]", error);
        assertEquals(List.of("GET /api/search?q=%5Bpv%5D%3DYes%20AND%20%5Bpv%5D%3DNo"
            + "&resource_types=value-constraint&value_count=2&limit=1", "GET /api/search?q=Rad%20AND%20%28"), requests);
        assertFalse(snapshot(stderr).contains("stdio-test-only"));
      } finally {
        stop(server);
      }
    } finally {
      stub.stop(0);
    }
  }

  /**
   * A template's lifecycle over the real transports: publish the draft, open it to the public, then
   * start its next draft. The stub answers as the resource server does, with a folder record for each
   * write, and records the method, route, media type and precondition of every request.
   */
  @Test void shaded_jar_publishes_opens_and_drafts_a_template_against_a_loopback_server() throws Exception
  {
    String published = "https://repo.metadatacenter.org/templates/11111111-1111-4111-8111-111111111111";
    String draft = "https://repo.metadatacenter.org/templates/22222222-2222-4222-8222-222222222222";
    String folder = "folders/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
    List<String> requests = new CopyOnWriteArrayList<>();
    HttpServer stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    stub.createContext("/", exchange -> {
      try (exchange) {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().toASCIIString();
        String sent = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        requests.add(method + " " + path + (method.equals("GET") ? "" : " "
            + exchange.getRequestHeaders().getFirst("Content-Type") + " "
            + exchange.getRequestHeaders().getFirst("If-Match") + " " + sent));
        boolean details = path.endsWith("/details");
        boolean drafting = path.equals("/command/create-draft-artifact");
        String id = drafting || path.contains("22222222") ? draft : published;
        String answer = method.equals("GET") && !details
            ? "type: template\nname: Demo\nid: " + id + "\n"
            : "{\"@id\":\"" + id + "\",\"isOpen\":" + sent.contains("true") + "}";
        byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("ETag", details ? "\"graph-4\"" : "\"3-yaml-compact-v2\"");
        exchange.sendResponseHeaders(drafting ? 201 : 200, bytes.length);
        exchange.getResponseBody().write(bytes);
      }
    });
    stub.start();
    try {
      ProcessBuilder builder = jarProcess();
      builder.environment().put("CEDAR_BASE_URL", "http://127.0.0.1:" + stub.getAddress().getPort());
      builder.environment().put("CEDAR_API_KEY", "stdio-test-only");
      Process server = builder.start();
      StringBuilder stderr = drainStderr(server);
      try (Writer stdin = server.outputWriter(StandardCharsets.UTF_8);
           BufferedReader stdout = server.inputReader(StandardCharsets.UTF_8)) {
        initialize(stdin, stdout, stderr);
        assertEquals("type: template\nname: Demo\nid: " + published + "\n", call(stdin, stdout, stderr, 2,
            "publish_template", Map.of("id", published, "version", "1.0.0"), false));
        assertEquals("{\"@id\":\"" + published + "\",\"isOpen\":true}", call(stdin, stdout, stderr, 3,
            "set_template_open", Map.of("id", published, "open", true), false));
        assertEquals("type: template\nname: Demo\nid: " + draft + "\n", call(stdin, stdout, stderr, 4,
            "create_template_draft", Map.of("id", published, "version", "1.1.0", "folder_id", folder), false));
        assertEquals("type: template\nname: Demo\nid: " + draft + "\n", call(stdin, stdout, stderr, 5,
            "renumber_template_draft", Map.of("id", draft, "version", "2.0.0"), false));

        String route = "/templates/11111111-1111-4111-8111-111111111111";
        String draftRoute = "/templates/22222222-2222-4222-8222-222222222222";
        assertEquals(List.of(
            "GET " + route + "?compact=true",
            "PATCH " + route + "/publication application/json \"3-yaml-compact-v2\" {\"newVersion\":\"1.0.0\"}",
            "GET " + route + "?compact=true",
            "GET " + route + "/details",
            "PATCH " + route + " application/merge-patch+json \"graph-4\" {\"isOpen\":true}",
            "POST /command/create-draft-artifact application/json null {\"@id\":\"templates/11111111-1111-4111-8111-"
                + "111111111111\",\"newVersion\":\"1.1.0\",\"folderId\":\"" + folder + "\",\"propagateSharing\":false}",
            "GET " + draftRoute + "?compact=true",
            "GET " + draftRoute + "?compact=true",
            "PATCH " + draftRoute + "/version application/json \"3-yaml-compact-v2\" {\"newVersion\":\"2.0.0\"}",
            "GET " + draftRoute + "?compact=true"), requests);
        assertFalse(snapshot(stderr).contains("stdio-test-only"));
      } finally {
        stop(server);
      }
    } finally {
      stub.stop(0);
    }
  }

  /**
   * Hostile calls over the real transport: an identifier that climbs out of its collection,
   * arguments of the wrong shape or missing, a YAML alias bomb, deeply nested JSON and an unknown
   * tool. Each must be answered, as an error result or a protocol error, and the server must still
   * answer ping afterwards. No key is set and the base URL names a closed port, so nothing leaves
   * the machine.
   */
  @Test void hostile_calls_are_answered_and_the_server_keeps_serving() throws Exception
  {
    Process server = jarProcess().start();
    StringBuilder stderr = drainStderr(server);
    BufferedReader stdout = new BufferedReader(
        new InputStreamReader(server.getInputStream(), StandardCharsets.UTF_8));

    StringBuilder bomb = new StringBuilder("type: template\na: &a [x,x,x,x,x,x,x,x,x]\n");
    for (char name = 'b', previous = 'a'; name <= 'i'; previous = name, name++)
      bomb.append(name).append(": &").append(name).append(" [*").append(previous).append(",*").append(previous)
          .append(",*").append(previous).append(",*").append(previous).append(",*").append(previous)
          .append(",*").append(previous).append(",*").append(previous).append(",*").append(previous).append("]\n");
    String deepJson = "{\"a\":".repeat(20_000) + "1" + "}".repeat(20_000);

    List<String> calls = List.of(
        "{\"name\":\"get_template\",\"arguments\":{\"id\":\"..\"}}",
        "{\"name\":\"delete_template\",\"arguments\":{\"id\":\"templates/../../users\"}}",
        "{\"name\":\"get_template\",\"arguments\":{\"id\":{\"nested\":[1,2,3]}}}",
        "{\"name\":\"get_template\",\"arguments\":{}}",
        "{\"name\":\"get_template\"}",
        "{\"name\":\"create_template\",\"arguments\":{\"artifact\":" + jackson.writeValueAsString(bomb.toString()) + "}}",
        "{\"name\":\"validate_artifact\",\"arguments\":{\"artifact\":" + jackson.writeValueAsString(deepJson) + "}}",
        "{\"name\":\"publish_value_constraint\",\"arguments\":{\"id\":\"value-constraints/x\",\"version\":7}}",
        "{\"name\":\"renumber_template_draft\",\"arguments\":{\"id\":\"templates/../users\",\"version\":\"2.0.0\"}}",
        "{\"name\":\"renumber_value_constraint_draft\",\"arguments\":{\"id\":\"value-constraints/x\",\"version\":7}}",
        "{\"name\":\"create_template_draft\",\"arguments\":{\"id\":\"template-fields/../users\",\"version\":\"1.1.0\","
            + "\"folder_id\":\"folders/x\"}}",
        "{\"name\":\"set_template_open\",\"arguments\":{\"id\":\"templates/x\",\"open\":\"true\"}}",
        "{\"name\":\"no_such_tool\",\"arguments\":{}}");

    try (Writer stdin = new OutputStreamWriter(server.getOutputStream(), StandardCharsets.UTF_8)) {
      initialize(stdin, stdout, stderr);

      int id = 10;
      for (String params : calls) {
        send(stdin, "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\",\"params\":" + params + "}");
        JsonNode answer = readResponse(stdout, stderr);
        assertEquals(id, answer.path("id").asInt(), answer.toString());
        boolean refused = answer.has("error") || answer.path("result").path("isError").asBoolean(false);
        assertTrue(refused, "a hostile call was not refused: " + params + " -> " + answer);
        assertFalse(answer.toString().contains("\\tat "), "a stack trace reached the client: " + answer);
        id++;
      }

      send(stdin, "{\"jsonrpc\":\"2.0\",\"id\":99,\"method\":\"tools/call\",\"params\":"
          + "{\"name\":\"ping\",\"arguments\":{\"message\":\"still here\"}}}");
      JsonNode pinged = readResponse(stdout, stderr);
      assertEquals(99, pinged.path("id").asInt());
      assertTrue(pinged.path("result").path("content").get(0).path("text").asText().startsWith("pong: still here"),
          pinged.toString());
      assertTrue(server.isAlive(), "the server exited. Captured stderr:\n" + snapshot(stderr));
    } finally {
      stop(server);
    }
  }

  private String initialize(Writer stdin, BufferedReader stdout, StringBuilder stderr) throws Exception
  {
    send(stdin, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":"
        + "{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},"
        + "\"clientInfo\":{\"name\":\"e2e\",\"version\":\"0\"}}}");
    JsonNode initialized = readResponse(stdout, stderr);
    assertEquals(1, initialized.path("id").asInt());
    assertEquals("cedar-artifact-rest-mcp",
        initialized.path("result").path("serverInfo").path("name").asText());
    send(stdin, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
    String version = initialized.at("/result/serverInfo/version").asText();
    assertFalse(version.isBlank() || version.equals("unknown"));
    return version;
  }

  private String ping(Writer stdin, BufferedReader stdout, StringBuilder stderr, int id, String message)
      throws Exception
  {
    send(stdin, jackson.writeValueAsString(Map.of("jsonrpc", "2.0", "id", id, "method", "tools/call",
        "params", Map.of("name", "ping", "arguments", Map.of("message", message)))));
    JsonNode answer = readResponse(stdout, stderr);
    assertEquals(id, answer.path("id").asInt());
    assertFalse(answer.at("/result/isError").asBoolean(true));
    assertFalse(answer.toString().contains("stdio-test-only"));
    assertFalse(answer.toString().contains("private"));
    return answer.at("/result/content/0/text").asText();
  }

  private String search(Writer stdin, BufferedReader stdout, StringBuilder stderr, int id,
      Map<String, Object> args, boolean expectError) throws Exception
  {
    return call(stdin, stdout, stderr, id, "search_resources", args, expectError);
  }

  private String call(Writer stdin, BufferedReader stdout, StringBuilder stderr, int id, String tool,
      Map<String, Object> args, boolean expectError) throws Exception
  {
    send(stdin, jackson.writeValueAsString(Map.of("jsonrpc", "2.0", "id", id, "method", "tools/call",
        "params", Map.of("name", tool, "arguments", args))));
    JsonNode answer = readResponse(stdout, stderr);
    assertEquals(id, answer.path("id").asInt(), answer.toString());
    assertEquals(expectError, answer.at("/result/isError").asBoolean(!expectError), answer.toString());
    return answer.at("/result/content/0/text").asText();
  }

  private static ProcessBuilder jarProcess() throws IOException
  {
    Path java = Path.of(System.getProperty("java.home"), "bin", "java");
    ProcessBuilder builder = new ProcessBuilder(java.toString(), "-jar", locateShadedJar().toString())
        .redirectErrorStream(false);
    builder.environment().clear();
    builder.environment().put("CEDAR_BASE_URL", "http://127.0.0.1:1");
    return builder;
  }

  private static Path locateShadedJar() throws IOException
  {
    Path target = Path.of("target").toAbsolutePath();
    try (DirectoryStream<Path> jars = Files.newDirectoryStream(
        target, "cedar-artifact-rest-mcp-*-all.jar")) {
      for (Path jar : jars)
        return jar;
    }
    fail("no shaded jar found in " + target + "; failsafe should run after package");
    throw new AssertionError("unreachable");
  }

  private static void send(Writer stdin, String message) throws IOException
  {
    stdin.write(message);
    stdin.write('\n');
    stdin.flush();
  }

  private JsonNode readResponse(BufferedReader stdout, StringBuilder stderr) throws Exception
  {
    CompletableFuture<String> lineFuture = CompletableFuture.supplyAsync(() -> {
      try {
        return stdout.readLine();
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    });

    String line;
    try {
      line = lineFuture.get(READ_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      fail("timed out waiting for server response. Captured stderr:\n" + snapshot(stderr));
      throw new AssertionError("unreachable");
    } catch (ExecutionException e) {
      fail("stdout read failed: " + e.getCause() + ". Captured stderr:\n" + snapshot(stderr));
      throw new AssertionError("unreachable");
    }

    if (line == null) {
      fail("server closed stdout before responding. Captured stderr:\n" + snapshot(stderr));
      throw new AssertionError("unreachable");
    }
    return jackson.readTree(line);
  }

  private static StringBuilder drainStderr(Process server)
  {
    StringBuilder stderr = new StringBuilder();
    Thread pump = new Thread(() -> {
      try (BufferedReader reader = new BufferedReader(
          new InputStreamReader(server.getErrorStream(), StandardCharsets.UTF_8))) {
        String line;
        while ((line = reader.readLine()) != null)
          synchronized (stderr) { stderr.append(line).append('\n'); }
      } catch (IOException ignored) {}
    }, "stderr-pump");
    pump.setDaemon(true);
    pump.start();
    return stderr;
  }

  private static String snapshot(StringBuilder stderr)
  {
    synchronized (stderr) {
      return stderr.toString();
    }
  }

  private static void stop(Process server) throws InterruptedException
  {
    server.destroy();
    if (!server.waitFor(PROCESS_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
      server.destroyForcibly();
      server.waitFor(5, TimeUnit.SECONDS);
    }
  }
}
