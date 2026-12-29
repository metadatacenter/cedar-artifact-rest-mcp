package org.metadatacenter.cedar.rest;

import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.rest.CedarRestToolsTest.Call;
import org.metadatacenter.cedar.rest.CedarRestToolsTest.FakeHttp;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SearchResourcesToolTest
{
  static final String PAGE = """
      {"@context":{},"nodeListQueryType":"search-term","currentOffset":0,"totalCount":3,
       "paging":{"next":"https://example.org/search?offset=1&limit=1"},
       "resources":[{"@id":"https://example.org/value-constraints/1","resourceType":"value-constraint",
                     "datatype":"xsd:string","valueCount":2,"matchedValues":["Yes","No"]}]}
      """;

  @Test void returns_the_whole_page_from_one_json_get()
  {
    FakeHttp http = new FakeHttp(200, PAGE);
    var result = search(http, Map.ofEntries(
        Map.entry("q", "[pv]=Yes AND [pv]=No"), Map.entry("resource_types", "field,value-constraint"),
        Map.entry("datatype", "iri, xsd:string"), Map.entry("value_count", 2),
        Map.entry("category_id", "https://example.org/c?x=1&y=2#f"), Map.entry("sharing", "shared-with-me"),
        Map.entry("version", "latest-by-status"), Map.entry("publication_status", "bibo:published"),
        Map.entry("sort", "foldersFirst,-lastUpdatedOnTS,name"), Map.entry("limit", 1), Map.entry("offset", 0)));
    assertFalse(result.isError(), text(result));
    assertEquals(PAGE, text(result));
    assertEquals(List.of(new Call("GET", "/search?q=%5Bpv%5D%3DYes%20AND%20%5Bpv%5D%3DNo"
        + "&resource_types=field%2Cvalue-constraint&datatype=iri%2C%20xsd%3Astring&value_count=2"
        + "&category_id=https%3A%2F%2Fexample.org%2Fc%3Fx%3D1%26y%3D2%23f&sharing=shared-with-me"
        + "&version=latest-by-status&publication_status=bibo%3Apublished"
        + "&sort=foldersFirst%2C-lastUpdatedOnTS%2Cname&limit=1&offset=0",
        null, null, ArtifactFormat.JSON, null)), http.calls);
  }

  @Test void omits_absent_parameters_and_accepts_filters_without_text()
  {
    FakeHttp http = new FakeHttp(200, "{}");
    assertPath(http, Map.of(), "/search");
    assertPath(http, Map.of("resource_types", "folder,template,element,instance"),
        "/search?resource_types=folder%2Ctemplate%2Celement%2Cinstance");
    assertPath(http, Map.of("q", "*", "sharing", "shared-with-everybody", "version", "latest",
        "publication_status", "bibo:draft", "sort", "-createdOnTS"),
        "/search?q=%2A&sharing=shared-with-everybody&version=latest&publication_status=bibo%3Adraft&sort=-createdOnTS");
    assertPath(http, Map.of("sharing", "", "version", "all", "publication_status", "all"),
        "/search?sharing=&version=all&publication_status=all");
    assertPath(http, Map.of("min_values", 2L, "max_values", 2, "limit", 500, "offset", 10000),
        "/search?min_values=2&max_values=2&limit=500&offset=10000");
    assertPath(http, Map.of("min_values", 1), "/search?min_values=1");
    assertPath(http, Map.of("max_values", Integer.MAX_VALUE), "/search?max_values=2147483647");
    assertPath(http, Map.of("value_count", 1.0), "/search?value_count=1");
    assertPath(http, Map.of("q", " [pv]smoker "), "/search?q=%20%5Bpv%5Dsmoker%20");
    assertPath(http, Map.of("datatype", "ex_ab-2:a.b-3"), "/search?datatype=ex_ab-2%3Aa.b-3");
    String twenty = IntStream.range(0, 20).mapToObj(i -> "ex:t" + i).collect(Collectors.joining(","));
    assertFalse(search(http, Map.of("datatype", twenty + ",ex:t0")).isError());
    assertTrue(search(http, Map.of("datatype", twenty + ",iri")).isError());
  }

  @Test void refuses_invalid_arguments_before_sending_any_request()
  {
    FakeHttp http = new FakeHttp(200, "{}");
    List<Map<String, Object>> invalid = List.of(
        Map.of("q", "  "), Map.of("q", true), Map.of("resource_types", "template,unknown"),
        Map.of("resource_types", ""), Map.of("resource_types", List.of("field")),
        Map.of("datatype", "iri,"), Map.of("datatype", "IRI"), Map.of("datatype", "xsd:"),
        Map.of("datatype", "string"), Map.of("datatype", "xsd:a b"), Map.of("datatype", "iri,,iri"),
        Map.of("value_count", 1, "min_values", 1), Map.of("value_count", 2, "max_values", 3),
        Map.of("min_values", 3, "max_values", 2), Map.of("min_values", 0), Map.of("max_values", -1),
        Map.of("value_count", 0), Map.of("value_count", 1.5), Map.of("value_count", "2"),
        Map.of("category_id", "categories/1"), Map.of("category_id", "https:/category"),
        Map.of("category_id", "ftp://example.org"), Map.of("category_id", "http://bad host"),
        Map.of("sharing", "all"), Map.of("version", "1.0.0"), Map.of("publication_status", "published"),
        Map.of("sort", "name,--createdOnTS"), Map.of("sort", "date"), Map.of("limit", 0),
        Map.of("limit", 501), Map.of("offset", -1), Map.of("offset", 4294967296L),
        Map.of("continuation", "start"), Map.of("q", "word", "id", "templates/1"));
    for (var args : invalid)
      assertTrue(search(http, args).isError(), args.toString());
    assertTrue(http.calls.isEmpty());
  }

  @Test void reports_http_and_transport_errors_as_content()
  {
    var rejected = search(new FakeHttp(400, "{\"error\":\"bad expression\"}"), Map.of("q", "Rad AND ("));
    assertTrue(rejected.isError());
    assertEquals("CEDAR returned HTTP 400: {\"error\":\"bad expression\"}", text(rejected));
    CedarHttp unavailable = (method, path, body, format, accept, tag) -> {
      throw new IllegalStateException("unavailable");
    };
    var failed = search(unavailable, Map.of("q", "age"));
    assertTrue(failed.isError());
    assertEquals("unavailable", text(failed));
  }

  private static void assertPath(FakeHttp http, Map<String, Object> args, String path)
  {
    var result = search(http, args);
    assertFalse(result.isError(), text(result));
    assertEquals(path, http.last().path());
  }

  private static McpSchema.CallToolResult search(CedarHttp http, Map<String, Object> args)
  {
    return SearchResourcesTool.create(http).handler().apply(null, ToolCalls.request("search_resources", args));
  }

  private static String text(McpSchema.CallToolResult result)
  {
    return ((McpSchema.TextContent) result.content().getFirst()).text();
  }
}
