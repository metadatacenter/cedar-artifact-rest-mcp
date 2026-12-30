package org.metadatacenter.cedar.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Adversarial tests for the REST tools and their HTTP transport: identifiers that try to leave the
 * artifact collection or the configured server, an API key that must never reach the caller,
 * redirects that must not carry it to another origin, responses too large or too slow to read, and
 * arguments of every wrong shape. Each tool is driven through {@link CedarRestMcpServer#tools}, the
 * guarded set the server registers.
 */
@Tag("integration")
final class CedarRestSecurityTest
{
  private static final String KEY = "s3cr3t-0123456789abcdef0123456789abcdef";
  private static final String UUID = "d8aaaf17-2044-4e96-b3f8-1ff1c6cc73e6";
  private static final String BASE = "https://resource.example.org";
  private static final CedarConfig NO_KEY = new CedarConfig(BASE, "");
  private static final String TEMPLATE_YAML = "type: template\nname: Demo\n";
  private static final ObjectMapper JSON = new ObjectMapper();

  private final List<HttpServer> servers = new ArrayList<>();

  @AfterEach void stopServers()
  {
    servers.forEach(server -> server.stop(0));
  }

  // ---------------------------------------------------------------- identifiers and URLs

  /** Identifiers an LLM could be steered into sending, each aimed at a different part of the URL. */
  private static final List<String> HOSTILE_IDS = List.of(
      "..", ".", "../..", "../../users", "./" + UUID, "templates/..", "templates/../../users",
      "templates/" + UUID + "/../../users", "template-fields/..",
      "%2e%2e", "%2E%2E", "%2e", "%2e%2e%2fusers", "..%2fusers", "..%2Fusers", "%252e%252e",
      "..\\users", "templates\\..\\users", "..;/users",
      "x?admin=true", "x#fragment", "x&y=z", "?", "#", "&", "x/../y",
      "x\r\nX-Injected: 1", "x%0d%0aX-Injected:%201", "x\u0000y", "x\ty", "x\u2028y",
      "@evil.example", "evil.example@", "user:pass@evil.example",
      "//evil.example/templates/" + UUID, "http://evil.example/templates/" + UUID,
      "https://evil.example:443@resource.example.org/", "https://repo.metadatacenter.org/templates/../users",
      "https://repo.metadatacenter.org/templates/" + UUID + "\n", "https://repo.metadatacenter.org/templates/" + UUID + "/..",
      " .. ", "\u2025", "\uFF0E\uFF0E", "\uD800", "a".repeat(100_000));

  /** The identifier-taking tools and the arguments each needs besides the identifier. */
  private static Map<String, Map<String, Object>> idTools()
  {
    Map<String, Map<String, Object>> tools = new LinkedHashMap<>();
    for (ArtifactType type : ArtifactType.values()) {
      tools.put("get_" + type.noun, Map.of());
      tools.put("update_" + type.noun, Map.of("artifact", "type: " + type.noun + "\nname: Demo\n"));
      tools.put("delete_" + type.noun, Map.of());
      tools.put("get_" + type.noun + "_details", Map.of());
      tools.put("get_" + type.noun + "_report", Map.of());
      if (type != ArtifactType.INSTANCE) {
        tools.put("get_" + type.noun + "_versions", Map.of());
        tools.put("publish_" + type.noun, Map.of("version", "1.0.0"));
        tools.put("renumber_" + type.noun + "_draft", Map.of("version", "2.0.0"));
      }
      tools.put("set_" + type.noun + "_open", Map.of("open", true));
    }
    tools.put("list_value_constraint_references", Map.of());
    return tools;
  }

  /** A path tail the tools legitimately append after the identifier segment. */
  private static final Pattern TAIL = Pattern.compile("(\\?compact=true|\\?detach_bindings=true|/publication|/version|/references|/details|/report|/versions)?");

  @Test void hostile_ids_never_leave_the_collection_or_the_server()
  {
    for (Map.Entry<String, Map<String, Object>> entry : idTools().entrySet())
      for (String id : HOSTILE_IDS) {
        CedarRestToolsTest.FakeHttp http = new CedarRestToolsTest.FakeHttp(200, TEMPLATE_YAML);
        Map<String, Object> args = new HashMap<>(entry.getValue());
        args.put("id", id);
        McpSchema.CallToolResult result = call(http, entry.getKey(), args);
        assertNotNull(result, entry.getKey());

        String collection = collectionOf(entry.getKey());
        for (CedarRestToolsTest.Call sent : http.calls) {
          String path = sent.path();
          String where = entry.getKey() + " with id " + printable(id) + " sent " + path;
          assertTrue(path.startsWith("/" + collection + "/"), where);
          String rest = path.substring(collection.length() + 2);
          int end = 0;
          while (end < rest.length() && "/?#".indexOf(rest.charAt(end)) < 0)
            end++;
          String segment = rest.substring(0, end);
          assertFalse(segment.isEmpty() || segment.equals(".") || segment.equals(".."), where);
          assertTrue(segment.chars().allMatch(c -> c > 0x20 && c < 0x7f && "&@\\".indexOf(c) < 0), where);
          assertTrue(TAIL.matcher(rest.substring(end)).matches(), where);

          URI uri = new DefaultCedarHttp(new CedarConfig(BASE, KEY)).target(path);
          assertEquals("resource.example.org", uri.getHost(), where);
          assertFalse(List.of(uri.getRawPath().split("/", -1)).contains("..") || List.of(uri.getRawPath().split("/", -1)).contains("."), where);
          assertEquals(null, uri.getRawFragment(), where);
        }
      }
  }

  @Test void dot_segment_ids_are_refused_before_any_request()
  {
    for (String tool : idTools().keySet())
      for (String id : List.of("..", ".", "templates/..", "%2e%2e", "..%2Fusers", "..\\x",
          "https://repo.metadatacenter.org/templates/../users", "x\r\ny", "x\u0000")) {
        CedarRestToolsTest.FakeHttp http = new CedarRestToolsTest.FakeHttp(200, TEMPLATE_YAML);
        Map<String, Object> args = new HashMap<>(idTools().get(tool));
        args.put("id", id);
        McpSchema.CallToolResult result = call(http, tool, args);
        assertTrue(result.isError(), tool + " must refuse " + printable(id) + "; got " + text(result));
        assertTrue(http.calls.isEmpty(), tool + " sent a request for " + printable(id) + ": " + http.calls);
      }
  }


  @Test void dot_segment_or_control_folder_ids_are_refused_before_any_request()
  {
    for (ArtifactType type : ArtifactType.values())
      for (String folderId : List.of("..", ".", "folders/..", "%2e%2e", "..%2Fusers", "..\\x",
          "https://repo.metadatacenter.org/folders/../users", "x\r\ny", "x\u0000", "templates/" + UUID)) {
        CedarRestToolsTest.FakeHttp http = new CedarRestToolsTest.FakeHttp(201, TEMPLATE_YAML);
        McpSchema.CallToolResult result = call(http, "create_" + type.noun, Map.of(
            "artifact", TEMPLATE_YAML, "folder_id", folderId));
        assertTrue(result.isError(), "create_" + type.noun + " must refuse folder_id " + printable(folderId));
        assertTrue(http.calls.isEmpty(), "create_" + type.noun + " sent request for " + printable(folderId));
      }
  }

  /**
   * The draft command takes its identifiers in a body, on a route of its own. No identifier may change
   * that route or name an artifact outside the tool's collection.
   */
  @Test void a_draft_command_names_only_an_artifact_of_its_own_kind()
  {
    for (ArtifactType type : ArtifactType.values()) {
      if (type == ArtifactType.INSTANCE)
        continue;
      String tool = "create_" + type.noun + "_draft";
      List<String> ids = new ArrayList<>(HOSTILE_IDS);
      for (ArtifactType other : ArtifactType.values())
        if (other != type)
          for (String prefix : List.of("", "https://repo.metadatacenter.org/", "https://repo.metadatacenter.net/"))
            ids.add(prefix + other.pathSegment + "/" + UUID);
      ids.add("folders/" + UUID);
      ids.add("https://repo.metadatacenter.net/users?x=/" + type.pathSegment + "/" + UUID);
      ids.add("https://repo.metadatacenter.net/users#/" + type.pathSegment + "/" + UUID);
      for (String id : ids) {
        CedarRestToolsTest.FakeHttp http = new CedarRestToolsTest.FakeHttp(201, "{}");
        McpSchema.CallToolResult result = call(http, tool,
            Map.of("id", id, "version", "1.1.0", "folder_id", "folders/" + UUID));
        assertClean(tool, printable(id), result);
        for (CedarRestToolsTest.Call sent : http.calls) {
          assertEquals("/command/create-draft-artifact", sent.path());
          String named = assertDoesNotThrowParse(sent.body()).get("@id").asText();
          assertTrue(named.matches("(https?://[^/?#]+/)?" + type.pathSegment + "/" + UUID),
              tool + " with id " + printable(id) + " named " + named);
        }
      }
    }
  }

  @Test void a_draft_command_refuses_dot_segments_control_characters_and_non_folders()
  {
    for (String bad : List.of("..", ".", "%2e%2e", "..%2Fusers", "..\\x", "x\r\ny", "x\u0000",
        "https://repo.metadatacenter.org/folders/../users", "https://repo.metadatacenter.org/templates/../users"))
      for (String argument : List.of("id", "folder_id")) {
        CedarRestToolsTest.FakeHttp http = new CedarRestToolsTest.FakeHttp(201, "{}");
        Map<String, Object> args = new HashMap<>(Map.of(
            "id", "templates/" + UUID, "version", "1.1.0", "folder_id", "folders/" + UUID));
        args.put(argument, bad);
        McpSchema.CallToolResult result = call(http, "create_template_draft", args);
        assertTrue(result.isError(), argument + "=" + printable(bad) + " was accepted: " + text(result));
        assertTrue(http.calls.isEmpty(), argument + "=" + printable(bad) + " sent " + http.calls);
      }
  }

  @Test void legitimate_ids_still_reach_their_canonical_route()
  {
    CedarRestToolsTest.FakeHttp http = new CedarRestToolsTest.FakeHttp(200, TEMPLATE_YAML);
    for (String id : List.of("templates/" + UUID, UUID, "https://repo.metadatacenter.org/templates/" + UUID))
      assertFalse(call(http, "get_template", Map.of("id", id)).isError(), id);
    assertTrue(http.calls.stream().allMatch(c -> c.path().equals("/templates/" + UUID + "?compact=true")),
        http.calls.toString());

    http.calls.clear();
    String foreign = "https://other.example.org/templates/a?b#c";
    assertFalse(call(http, "get_template", Map.of("id", foreign)).isError());
    assertEquals("/templates/https%3A%2F%2Fother.example.org%2Ftemplates%2Fa%3Fb%23c?compact=true",
        http.calls.get(0).path());
  }

  @Test void the_transport_refuses_paths_that_leave_the_configured_server()
  {
    DefaultCedarHttp http = new DefaultCedarHttp(new CedarConfig(BASE, KEY));
    for (String path : List.of("@evil.example/x", "//evil.example/x", "evil.example", "", "/templates/..",
        "/templates/./x", "/x#fragment", "/../x", ".evil.example/x", ":8080/x", "/x y"))
      assertThrows(IllegalArgumentException.class, () -> http.target(path), path);
    assertEquals(URI.create(BASE + "/templates/abc?compact=true"), http.target("/templates/abc?compact=true"));

    DefaultCedarHttp underPath = new DefaultCedarHttp(new CedarConfig(BASE + "/api", KEY));
    assertThrows(IllegalArgumentException.class, () -> underPath.target("/../admin"));
    assertEquals("/api/templates/x", underPath.target("/templates/x").getRawPath());

    DefaultCedarHttp dockerHost = new DefaultCedarHttp(new CedarConfig("http://resource_server:9011", KEY));
    assertEquals("resource_server:9011", dockerHost.target("/templates/x").getRawAuthority());
  }

  @Test void an_unusable_base_url_is_refused_without_echoing_it()
  {
    for (String base : List.of("ftp://resource.example.org", "https://user:pa55word@resource.example.org",
        "https://resource.example.org?x=1", "https://resource.example.org#f", "not a url", "file:///etc/passwd",
        "resource.example.org", "https://")) {
      CedarHttp http = new DefaultCedarHttp(new CedarConfig(base, KEY));
      McpSchema.CallToolResult result = call(http, "get_template", Map.of("id", "templates/" + UUID));
      assertTrue(result.isError(), base);
      assertTrue(text(result).contains("CEDAR_BASE_URL"), base + ": " + text(result));
      assertFalse(text(result).contains("pa55word") || text(result).contains(KEY), text(result));
    }
  }

  @Test void a_publish_version_cannot_break_out_of_its_json_string()
  {
    for (String version : List.of("1.0.0\",\"admin\":true,\"x\":\"", "1\\\"", "a\nb\tc\u0000d\u2028e", "\uD800", "}{")) {
      CedarRestToolsTest.FakeHttp http = new CedarRestToolsTest.FakeHttp(200, TEMPLATE_YAML);
      McpSchema.CallToolResult result = call(http, "publish_value_constraint",
          Map.of("id", "value-constraints/" + UUID, "version", version));
      assertFalse(result.isError(), text(result));
      String payload = http.write().body();
      JsonNode parsed = assertDoesNotThrowParse(payload);
      assertEquals(1, parsed.size(), payload);
      assertEquals(version, parsed.get("newVersion").asText(), payload);

      http = new CedarRestToolsTest.FakeHttp(200, TEMPLATE_YAML);
      result = call(http, "renumber_value_constraint_draft",
          Map.of("id", "value-constraints/" + UUID, "version", version));
      assertFalse(result.isError(), text(result));
      payload = http.write().body();
      parsed = assertDoesNotThrowParse(payload);
      assertEquals(1, parsed.size(), payload);
      assertEquals(version, parsed.get("newVersion").asText(), payload);

      http = new CedarRestToolsTest.FakeHttp(201, "{}");
      result = call(http, "create_template_draft",
          Map.of("id", "templates/" + UUID, "version", version, "folder_id", "folders/" + UUID));
      assertFalse(result.isError(), text(result));
      payload = http.write().body();
      parsed = assertDoesNotThrowParse(payload);
      assertEquals(4, parsed.size(), payload);
      assertEquals(version, parsed.get("newVersion").asText(), payload);
    }
  }

  // ---------------------------------------------------------------- the API key

  @Test void ping_redacts_the_echo_and_origin_without_using_the_transport()
  {
    var http = new CedarRestToolsTest.FakeHttp(200, "");
    for (String key : List.of(KEY, "apiKey " + KEY)) {
      CedarConfig config = new CedarConfig("https://" + KEY + ".example/hidden", key);
      var ping = CedarRestMcpServer.tools(http, config).stream()
          .filter(tool -> tool.tool().name().equals("ping")).findFirst().orElseThrow();
      var result = ping.handler().apply(null, ToolCalls.request("ping", Map.of("message", KEY + " apiKey " + KEY)));
      assertFalse(result.isError());
      assertFalse(result.toString().contains(KEY));
      assertTrue(text(result).startsWith("pong: [REDACTED] apiKey [REDACTED] (cedar-artifact-rest-mcp "));
      assertTrue(text(result).endsWith("CEDAR target: https://[REDACTED].example:443 "
          + "(explicit CEDAR_BASE_URL, non-root base path hidden)"));
    }
    assertTrue(http.calls.isEmpty());
  }

  @Test void the_configuration_never_prints_the_key()
  {
    CedarConfig bare = new CedarConfig(BASE, KEY);
    CedarConfig prefixed = new CedarConfig(BASE, "apiKey " + KEY);
    for (CedarConfig config : List.of(bare, prefixed)) {
      assertFalse(config.toString().contains(KEY), config.toString());
      assertEquals("x [REDACTED] y [REDACTED]", config.redact("x " + KEY + " y " + KEY));
      assertEquals("Authorization: apiKey [REDACTED]", config.redact("Authorization: apiKey " + KEY));
      assertEquals("", config.redact(null));
    }
    assertEquals("unchanged", new CedarConfig(BASE, "").redact("unchanged"));
  }

  @Test void a_key_no_header_can_carry_is_refused_without_echoing_it()
  {
    for (String key : List.of(KEY + "\u0007tail", KEY + "\r\nX-Injected: 1", KEY + "\nsecond", "caf\u00e9" + KEY)) {
      CedarHttp http = new DefaultCedarHttp(new CedarConfig("http://127.0.0.1:" + closedPort(), key));
      McpSchema.CallToolResult result = call(http, "get_template", Map.of("id", "templates/" + UUID));
      assertTrue(result.isError(), printable(key));
      assertTrue(text(result).contains("CEDAR_API_KEY"), text(result));
      assertFalse(text(result).contains(KEY), "the key leaked: " + text(result));
    }
  }

  @Test void search_encodes_raw_query_values_once_and_keeps_the_key_in_the_header()
  {
    List<String> requests = new CopyOnWriteArrayList<>();
    HttpServer server = serve(exchange -> {
      requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().toASCIIString()
          + " " + exchange.getRequestHeaders().getFirst("Accept") + " " + exchange.getRequestBody().readAllBytes().length);
      respond(exchange, 403, "Denied " + exchange.getRequestHeaders().getFirst("Authorization"));
    });
    CedarHttp http = new DefaultCedarHttp(new CedarConfig(baseOf(server) + "/api", KEY));
    var result = call(http, "search_resources", Map.of(
        "q", "[pv]=https://example.org/é+水?x=%2F&limit=999#😀 OR [pv]=\"A+B & C\"",
        "category_id", "http://example.org/a%20b?x=+#c", "limit", 5));
    assertEquals(List.of("GET /api/search?q=%5Bpv%5D%3Dhttps%3A%2F%2Fexample.org%2F%C3%A9%2B%E6%B0%B4"
        + "%3Fx%3D%252F%26limit%3D999%23%F0%9F%98%80%20OR%20%5Bpv%5D%3D%22A%2BB%20%26%20C%22"
        + "&category_id=http%3A%2F%2Fexample.org%2Fa%2520b%3Fx%3D%2B%23c&limit=5 application/json 0"), requests);
    assertTrue(result.isError());
    assertEquals("CEDAR returned HTTP 403: Denied apiKey [REDACTED]", text(result));
  }

  @Test void only_a_true_boolean_overrides_the_instance_guard_and_nothing_else_reaches_the_query()
  {
    List<String> writes = new CopyOnWriteArrayList<>();
    HttpServer server = serve(exchange -> {
      if (exchange.getRequestMethod().equals("PUT")) {
        writes.add(exchange.getRequestURI().toASCIIString());
        respond(exchange, 409, "templateReferencedInInstances " + exchange.getRequestHeaders().getFirst("Authorization"));
      } else {
        exchange.getResponseHeaders().set("ETag", "\"1\"");
        respond(exchange, 200, "type: template\nname: Demo\n");
      }
    });
    CedarHttp http = new DefaultCedarHttp(new CedarConfig(baseOf(server), KEY));
    for (Object override : List.of("true", "true&verbatim=true", 1, List.of(true), true)) {
      McpSchema.CallToolResult result = call(http, "update_template", Map.of("id", "templates/" + UUID,
          "artifact", "type: template\nname: Demo\n", "allow_breaking_update", override));
      assertTrue(result.isError(), override.toString());
      assertTrue(text(result).contains("HTTP 409: templateReferencedInInstances apiKey [REDACTED]"), text(result));
      assertFalse(text(result).contains(KEY), "the key leaked: " + text(result));
    }
    String route = "/templates/" + UUID;
    assertEquals(List.of(route, route, route, route, route + "?allow_breaking_update=true"), writes);
  }

  @Test void an_error_body_echoing_the_request_headers_is_redacted()
  {
    HttpServer server = serve(exchange -> {
      String echoed = "Bad request. Headers: Authorization=" + exchange.getRequestHeaders().getFirst("Authorization");
      respond(exchange, 400, echoed);
    });
    CedarHttp http = new DefaultCedarHttp(new CedarConfig(baseOf(server), KEY));
    for (String tool : List.of("get_template", "delete_template", "update_template", "create_template")) {
      Map<String, Object> args = tool.startsWith("create")
          ? Map.of("artifact", TEMPLATE_YAML)
          : tool.startsWith("update") ? Map.of("id", "templates/" + UUID, "artifact", TEMPLATE_YAML)
          : Map.of("id", "templates/" + UUID);
      McpSchema.CallToolResult result = call(http, tool, args);
      assertTrue(result.isError(), tool);
      assertTrue(text(result).contains("HTTP 400") && text(result).contains("apiKey [REDACTED]"), text(result));
      assertFalse(text(result).contains(KEY), tool + " leaked the key: " + text(result));
    }
  }

  @Test void a_failed_connection_reports_no_key()
  {
    CedarHttp http = new DefaultCedarHttp(new CedarConfig("http://127.0.0.1:" + closedPort(), KEY));
    McpSchema.CallToolResult result = call(http, "get_template", Map.of("id", "templates/" + UUID));
    assertTrue(result.isError());
    assertTrue(text(result).contains("to CEDAR failed"), text(result));
    assertFalse(text(result).contains(KEY) || text(result).contains("\tat "), text(result));
    assertFalse(text(result).endsWith("null"), text(result));
  }

  // ---------------------------------------------------------------- redirects

  @Test void a_redirect_is_reported_not_followed_and_the_key_stays_with_the_origin()
  {
    List<String> elsewhere = new CopyOnWriteArrayList<>();
    HttpServer other = serve(exchange -> {
      elsewhere.add(exchange.getRequestURI() + " " + exchange.getRequestHeaders().getFirst("Authorization"));
      respond(exchange, 200, TEMPLATE_YAML);
    });
    for (int status : List.of(301, 302, 303, 307, 308)) {
      List<String> authorizations = new CopyOnWriteArrayList<>();
      HttpServer origin = serve(exchange -> {
        authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
        exchange.getResponseHeaders().add("Location", baseOf(other) + "/stolen");
        respond(exchange, status, "moved");
      });
      CedarHttp http = new DefaultCedarHttp(new CedarConfig(baseOf(origin), KEY));
      for (String tool : List.of("get_template", "delete_template", "list_value_constraint_references")) {
        String id = tool.contains("value_constraint") ? "value-constraints/" + UUID : "templates/" + UUID;
        McpSchema.CallToolResult result = call(http, tool, Map.of("id", id));
        assertTrue(result.isError(), tool + " after " + status);
        assertTrue(text(result).contains("HTTP " + status), text(result));
      }
      assertTrue(authorizations.stream().allMatch(("apiKey " + KEY)::equals), authorizations.toString());
    }
    assertTrue(elsewhere.isEmpty(), "a redirect was followed to another origin: " + elsewhere);
  }

  // ---------------------------------------------------------------- response size and time

  @Test void a_response_declaring_more_than_the_limit_is_refused_unread()
  {
    HttpServer server = serve(exchange -> {
      exchange.sendResponseHeaders(200, 10_000);
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(new byte[10_000]);
      } catch (IOException ignored) {
        // the client hung up, which is the point
      }
    });
    CedarHttp http = new DefaultCedarHttp(new CedarConfig(baseOf(server), KEY), Duration.ofSeconds(10), 1024);
    McpSchema.CallToolResult result = call(http, "get_template", Map.of("id", "templates/" + UUID));
    assertTrue(result.isError());
    assertTrue(text(result).contains("1024-byte limit"), text(result));
  }

  @Test void a_streamed_response_past_the_limit_is_abandoned()
  {
    HttpServer server = serve(exchange -> {
      exchange.sendResponseHeaders(200, 0);
      byte[] chunk = new byte[8192];
      try (OutputStream out = exchange.getResponseBody()) {
        for (int i = 0; i < 4096; i++)
          out.write(chunk);
      } catch (IOException ignored) {
        // the client hung up, which is the point
      }
    });
    CedarHttp http = new DefaultCedarHttp(new CedarConfig(baseOf(server), KEY), Duration.ofSeconds(10), 64 * 1024);
    McpSchema.CallToolResult result = assertTimeoutPreemptively(Duration.ofSeconds(10),
        () -> call(http, "get_template", Map.of("id", "templates/" + UUID)));
    assertTrue(result.isError());
    assertTrue(text(result).contains("65536-byte limit"), text(result));
  }

  @Test void a_response_within_the_limit_is_read_whole_in_its_charset()
  {
    String body = "type: template\nname: Caf\u00e9 \u6f22\u5b57 \uD83D\uDE00\n".repeat(500);
    HttpServer server = serve(exchange -> respond(exchange, 200, body));
    CedarHttp http = new DefaultCedarHttp(new CedarConfig(baseOf(server), KEY), Duration.ofSeconds(10),
        body.getBytes(StandardCharsets.UTF_8).length);
    McpSchema.CallToolResult result = call(http, "get_template", Map.of("id", "templates/" + UUID));
    assertFalse(result.isError(), text(result));
    assertEquals(body, text(result));
  }

  @Test void a_response_that_drips_is_abandoned_at_the_deadline()
  {
    HttpServer server = serve(exchange -> {
      exchange.sendResponseHeaders(200, 0);
      try (OutputStream out = exchange.getResponseBody()) {
        for (int i = 0; i < 100; i++) {
          out.write('x');
          out.flush();
          Thread.sleep(200);
        }
      } catch (IOException | InterruptedException ignored) {
        // the client hung up, which is the point
      }
    });
    CedarHttp http = new DefaultCedarHttp(new CedarConfig(baseOf(server), KEY), Duration.ofSeconds(1), 1024 * 1024);
    long started = System.nanoTime();
    McpSchema.CallToolResult result = assertTimeoutPreemptively(Duration.ofSeconds(10),
        () -> call(http, "get_template", Map.of("id", "templates/" + UUID)));
    long seconds = Duration.ofNanos(System.nanoTime() - started).toSeconds();
    assertTrue(result.isError(), text(result));
    assertTrue(text(result).contains("no complete answer within 1 seconds"), text(result));
    assertTrue(seconds < 5, "the deadline did not hold: " + seconds + " s");
  }

  // ---------------------------------------------------------------- argument shapes

  /** Values of every wrong shape, plus inputs built to exhaust a parser. */
  private static List<Object> hostileValues()
  {
    List<Object> values = new ArrayList<>();
    values.add(42);
    values.add(-1.5e308);
    values.add(true);
    values.add(List.of(1, "two", List.of()));
    values.add(Map.of("nested", Map.of("deeper", List.of())));
    values.add("");
    values.add("   \n\t ");
    values.add("\u0000");
    values.add("\uD800\uDFFF\uFFFE");
    values.add("x".repeat(256 * 1024));
    values.add("{".repeat(100_000));
    values.add("{\"a\":".repeat(5_000) + "1" + "}".repeat(5_000));
    values.add("[".repeat(100_000));
    values.add("a:\n" + "  - ".repeat(10_000) + "x");
    values.add(aliasBomb());
    values.add("type: template\nid: &a [*a]\n");
    values.add("!!javax.script.ScriptEngineManager [!!java.net.URLClassLoader [[!!java.net.URL [\"http://127.0.0.1:1/\"]]]]");
    values.add("type: !!java.io.File /etc/passwd\n");
    values.add("{\"@type\": 7, \"schema:isBasedOn\": {\"x\": 1}}");
    values.add("[]");
    values.add("null");
    values.add("- a\n- b\n");
    return values;
  }

  /** The classic exponential-expansion document, with an identifier so a create rewrites it. */
  private static String aliasBomb()
  {
    StringBuilder yaml = new StringBuilder("type: template\nid: https://repo.metadatacenter.org/templates/x\n");
    yaml.append("a: &a [\"lol\",\"lol\",\"lol\",\"lol\",\"lol\",\"lol\",\"lol\",\"lol\",\"lol\"]\n");
    char previous = 'a';
    for (char name = 'b'; name <= 'i'; name++) {
      yaml.append(name).append(": &").append(name).append(" [");
      for (int i = 0; i < 9; i++)
        yaml.append(i == 0 ? "" : ",").append('*').append(previous);
      yaml.append("]\n");
      previous = name;
    }
    return yaml.toString();
  }

  @Test void every_tool_answers_every_argument_shape_with_a_clean_result()
  {
    CedarRestToolsTest.FakeHttp http = new CedarRestToolsTest.FakeHttp(200, TEMPLATE_YAML);
    List<ArtifactCrudTools.RegisteredTool> tools = CedarRestMcpServer.tools(http, NO_KEY);
    assertEquals(55, tools.size());
    assertTimeoutPreemptively(Duration.ofMinutes(2), () -> {
      for (ArtifactCrudTools.RegisteredTool tool : tools) {
        String name = tool.tool().name();
        assertClean(name, "no arguments", tool.handler().apply(null, new McpSchema.CallToolRequest(name, null)));
        assertClean(name, "empty arguments", tool.handler().apply(null, ToolCalls.request(name, Map.of())));

        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) tool.tool().inputSchema().get("properties");
        for (String property : properties.keySet())
          for (Object value : hostileValues()) {
            Map<String, Object> args = validArguments(name);
            args.put(property, value);
            McpSchema.CallToolResult result = tool.handler().apply(null, ToolCalls.request(name, args));
            assertClean(name, property + "=" + describe(value), result);
          }
        Map<String, Object> withNulls = new HashMap<>();
        for (String property : properties.keySet())
          withNulls.put(property, null);
        assertClean(name, "null values", tool.handler().apply(null, ToolCalls.request(name, withNulls)));
      }
    });
  }

  @Test void parser_bombs_are_refused_quickly_as_errors()
  {
    String deepJson = "{\"a\":".repeat(100_000) + "1" + "}".repeat(100_000);
    String deepYaml = "type: template\nnest: " + "[".repeat(100_000) + "]".repeat(100_000) + "\n";
    for (String artifact : List.of(aliasBomb(), deepJson, deepYaml))
      for (String tool : List.of("create_template", "update_template", "validate_artifact")) {
        CedarRestToolsTest.FakeHttp http = new CedarRestToolsTest.FakeHttp(200, TEMPLATE_YAML);
        Map<String, Object> args = new HashMap<>(Map.of("artifact", artifact));
        if (tool.startsWith("update"))
          args.put("id", "templates/" + UUID);
        McpSchema.CallToolResult result = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> call(http, tool, args));
        assertTrue(result.isError(), tool + " accepted " + describe(artifact) + ": " + text(result));
        assertClean(tool, describe(artifact), result);
        assertTrue(http.calls.stream().noneMatch(c -> c.body() != null), tool + " forwarded " + describe(artifact));
      }
  }

  @Test void a_huge_argument_is_answered_promptly()
  {
    String huge = "x".repeat(5 * 1024 * 1024);
    String hugeYaml = "type: template\nname: " + huge + "\n";
    String hugeJson = "{\"@type\":\"https://schema.metadatacenter.org/core/Template\",\"name\":\"" + huge + "\"}";
    assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
      for (String tool : List.of("create_template", "update_template", "validate_artifact"))
        for (String artifact : List.of(hugeYaml, hugeJson)) {
          Map<String, Object> args = new HashMap<>(Map.of("artifact", artifact, "id", "templates/" + UUID));
          if (!tool.startsWith("update"))
            args.remove("id");
          assertClean(tool, describe(artifact), call(new CedarRestToolsTest.FakeHttp(200, TEMPLATE_YAML), tool, args));
        }
      for (String tool : List.of("get_template", "delete_template", "publish_value_constraint",
          "renumber_template_draft", "create_template_draft", "set_template_open"))
        assertClean(tool, "a 5 MB id", call(new CedarRestToolsTest.FakeHttp(200, TEMPLATE_YAML), tool,
            Map.of("id", huge, "version", huge, "folder_id", huge, "open", true)));
    });
  }

  // ---------------------------------------------------------------- the guard

  @Test void the_guard_answers_unexpected_failures_with_clean_errors()
  {
    String name = "probe";
    UnaryOperator<String> redact = new CedarConfig(BASE, KEY)::redact;
    List<RuntimeException> failures = List.of(new NullPointerException(), new ClassCastException("java.lang.Integer"),
        new IllegalStateException("leaked " + KEY), new IllegalArgumentException(""));
    for (RuntimeException failure : failures) {
      McpSchema.CallToolResult result = ToolGuard.guard(name, (exchange, request) -> {
        throw failure;
      }, redact).apply(null, ToolCalls.request(name, Map.of()));
      assertClean(name, failure.toString(), result);
      assertTrue(result.isError());
      assertFalse(text(result).contains(KEY), text(result));
    }

    McpSchema.CallToolResult overflow = ToolGuard.guard(name, (exchange, request) -> recurse(0), redact)
        .apply(null, ToolCalls.request(name, Map.of()));
    assertTrue(overflow.isError());
    assertTrue(text(overflow).contains("nested too deeply"), text(overflow));

    McpSchema.CallToolResult nothing = ToolGuard.guard(name, (exchange, request) -> null, redact)
        .apply(null, ToolCalls.request(name, Map.of()));
    assertTrue(nothing.isError());

    McpSchema.CallToolResult reflected = ToolGuard.guard(name,
        (exchange, request) -> ArtifactCrudTools.error("server said apiKey " + KEY), redact)
        .apply(null, ToolCalls.request(name, Map.of()));
    assertTrue(reflected.isError());
    assertEquals("server said apiKey [REDACTED]", text(reflected));
  }

  @Test void a_transport_that_overflows_the_stack_does_not_take_the_tool_down()
  {
    CedarHttp overflowing = new CedarHttp()
    {
      @Override public CedarResponse request(String method, String pathAndQuery, String body,
          ArtifactFormat bodyFormat, ArtifactFormat accept, String ifMatch)
      {
        return recurse(0);
      }
    };
    for (ArtifactCrudTools.RegisteredTool tool : CedarRestMcpServer.tools(overflowing, NO_KEY)) {
      String name = tool.tool().name();
      McpSchema.CallToolResult result = tool.handler().apply(null, ToolCalls.request(name, validArguments(name)));
      assertClean(name, "an overflowing transport", result);
      if (!name.equals("ping"))
        assertTrue(result.isError(), name + ": " + text(result));
    }
  }

  // ---------------------------------------------------------------- helpers

  private static <T> T recurse(int depth)
  {
    return recurse(depth + 1);
  }

  private static Map<String, Object> validArguments(String tool)
  {
    Map<String, Object> args = new HashMap<>();
    if (tool.equals("search_resources")) {
      args.put("q", "[pv]Yes");
      return args;
    }
    String collection = tool.equals("ping") || tool.equals("validate_artifact") ? "templates" : collectionOf(tool);
    args.put("id", collection + "/" + UUID);
    args.put("artifact", TEMPLATE_YAML);
    args.put("version", "1.0.0");
    args.put("folder_id", "folders/" + UUID);
    args.put("open", true);
    args.put("message", "hello");
    args.put("format", "yaml");
    return args;
  }

  private static String collectionOf(String tool)
  {
    for (ArtifactType type : ArtifactType.values())
      if (tool.endsWith("_" + type.noun) || tool.contains("_" + type.noun + "_"))
        return type.pathSegment;
    throw new IllegalArgumentException(tool);
  }

  private static McpSchema.CallToolResult call(CedarHttp http, String tool, Map<String, Object> args)
  {
    return CedarRestMcpServer.tools(http, NO_KEY).stream()
        .filter(registered -> registered.tool().name().equals(tool))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException(tool))
        .handler().apply(null, ToolCalls.request(tool, args));
  }

  /** A result a client can render: text content, and no Java stack trace in it. */
  private static void assertClean(String tool, String input, McpSchema.CallToolResult result)
  {
    String where = tool + " with " + input;
    assertNotNull(result, where);
    assertNotNull(result.content(), where);
    assertFalse(result.content().isEmpty(), where);
    String text = text(result);
    assertNotNull(text, where);
    if (Boolean.TRUE.equals(result.isError())) {
      assertFalse(text.isBlank(), where);
      assertFalse(text.contains("\tat ") || text.contains("Exception:") || text.contains("Error:"),
          where + " leaked a stack trace or exception name: " + text.substring(0, Math.min(500, text.length())));
    }
  }

  private static JsonNode assertDoesNotThrowParse(String json)
  {
    try {
      return JSON.readTree(json);
    } catch (IOException e) {
      throw new AssertionError("not valid JSON: " + json, e);
    }
  }

  private static String text(McpSchema.CallToolResult result)
  {
    return ((McpSchema.TextContent) result.content().get(0)).text();
  }

  private static String describe(Object value)
  {
    String text = String.valueOf(value);
    return printable(text.length() > 60 ? text.substring(0, 60) + "...(" + text.length() + ")" : text);
  }

  private static String printable(String text)
  {
    StringBuilder out = new StringBuilder();
    text.codePoints().limit(80).forEach(c -> out.append(c < 0x20 || c == 0x7f ? String.format("\\u%04x", c) : Character.toString(c)));
    return out.toString();
  }

  // ---------------------------------------------------------------- local servers

  private interface Handler
  {
    void handle(HttpExchange exchange) throws IOException;
  }

  private HttpServer serve(Handler handler)
  {
    try {
      HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/", exchange -> {
        try {
          handler.handle(exchange);
        } finally {
          exchange.close();
        }
      });
      server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
      server.start();
      servers.add(server);
      return server;
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private static void respond(HttpExchange exchange, int status, String body) throws IOException
  {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/yaml; charset=utf-8");
    exchange.getResponseHeaders().add("ETag", "\"1-yaml-compact-v2\"");
    exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
    if (bytes.length > 0)
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(bytes);
      }
  }

  private static String baseOf(HttpServer server)
  {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private static int closedPort()
  {
    try (ServerSocket socket = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
      return socket.getLocalPort();
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }
}
