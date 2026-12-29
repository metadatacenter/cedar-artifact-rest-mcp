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

  private final ObjectMapper jackson = new ObjectMapper();

  @Test void shaded_jar_initializes_lists_tools_and_pings() throws Exception
  {
    Process server = jarProcess().start();
    StringBuilder stderr = drainStderr(server);
    BufferedReader stdout = new BufferedReader(
        new InputStreamReader(server.getInputStream(), StandardCharsets.UTF_8));

    try (Writer stdin = new OutputStreamWriter(server.getOutputStream(), StandardCharsets.UTF_8)) {
      initialize(stdin, stdout, stderr);

      send(stdin, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
      JsonNode listed = readResponse(stdout, stderr);
      assertEquals(2, listed.path("id").asInt());
      List<String> names = new ArrayList<>();
      listed.path("result").path("tools").forEach(tool -> {
        names.add(tool.path("name").asText());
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
      assertTrue(names.contains("publish_value_constraint"), "missing publish_value_constraint; got " + names);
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
      assertEquals(39, names.size(), "unexpected registered tools: " + names);

      send(stdin, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":"
          + "{\"name\":\"ping\",\"arguments\":{\"message\":\"it\"}}}");
      JsonNode pinged = readResponse(stdout, stderr);
      assertEquals(3, pinged.path("id").asInt());
      assertFalse(pinged.path("result").path("isError").asBoolean(true), pinged.toString());
      assertTrue(pinged.path("result").path("content").get(0).path("text").asText()
              .startsWith("pong: it (cedar-artifact-rest-mcp "),
          "ping should identify the running server build; got " + pinged);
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
      builder.environment().put("CEDAR_BASE_URL", "http://127.0.0.1:" + stub.getAddress().getPort() + "/api/");
      builder.environment().put("CEDAR_API_KEY", "stdio-test-only");
      Process server = builder.start();
      StringBuilder stderr = drainStderr(server);
      try (Writer stdin = new OutputStreamWriter(server.getOutputStream(), StandardCharsets.UTF_8);
           BufferedReader stdout = new BufferedReader(new InputStreamReader(server.getInputStream(), StandardCharsets.UTF_8))) {
        initialize(stdin, stdout, stderr);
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

  private void initialize(Writer stdin, BufferedReader stdout, StringBuilder stderr) throws Exception
  {
    send(stdin, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":"
        + "{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},"
        + "\"clientInfo\":{\"name\":\"e2e\",\"version\":\"0\"}}}");
    JsonNode initialized = readResponse(stdout, stderr);
    assertEquals(1, initialized.path("id").asInt());
    assertEquals("cedar-artifact-rest-mcp",
        initialized.path("result").path("serverInfo").path("name").asText());
    send(stdin, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
  }

  private String search(Writer stdin, BufferedReader stdout, StringBuilder stderr, int id,
      Map<String, Object> args, boolean expectError) throws Exception
  {
    send(stdin, jackson.writeValueAsString(Map.of("jsonrpc", "2.0", "id", id, "method", "tools/call",
        "params", Map.of("name", "search_resources", "arguments", args))));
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
    builder.environment().remove("CEDAR_API_KEY");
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
