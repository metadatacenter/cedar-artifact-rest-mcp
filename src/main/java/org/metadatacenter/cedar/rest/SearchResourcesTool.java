package org.metadatacenter.cedar.rest;

import io.modelcontextprotocol.spec.McpSchema;
import org.jspecify.annotations.Nullable;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/** One permission-scoped JSON page from the resource server's GET /search. */
final class SearchResourcesTool
{
  private static final List<String> TYPES =
      List.of("folder", "field", "element", "template", "instance", "value-constraint");
  private static final List<String> SORT = List.of("name", "lastUpdatedOnTS", "createdOnTS", "foldersFirst");
  private static final List<String> SHARING = List.of("shared-with-me", "shared-with-everybody", "");
  private static final List<String> VERSION = List.of("latest", "latest-by-status", "all");
  private static final List<String> STATUS = List.of("bibo:draft", "bibo:published", "all");
  private static final Pattern DATATYPE = Pattern.compile("iri|[A-Za-z][A-Za-z0-9_-]*:[A-Za-z][A-Za-z0-9_.-]*");

  private static final Bounds COUNT = new Bounds(1, Integer.MAX_VALUE);
  private static final Bounds LIMIT = new Bounds(1, 500);
  private static final Bounds OFFSET = new Bounds(0, Integer.MAX_VALUE);

  private SearchResourcesTool() {}

  static ArtifactCrudTools.RegisteredTool create(CedarHttp http)
  {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("q", Map.of("type", "string", "description",
        "Raw query, without URL encoding. Plain words search names, descriptions and versions. "
            + "[pv]smoker searches indexed answers (including synonyms), [pv]=\"Former Smoker\" matches "
            + "a whole answer. Use [pv]=HP:0000003 or [pv]=https://example.org/terms#C1 for an exact "
            + "code/CURIE or IRI. Supports quotes, *, ?, AND, OR, NOT and parentheses. Omit for filters alone."));
    properties.put("resource_types", Map.of("type", "string", "description",
        "Comma-separated resource types from " + TYPES + ". Omit for all types."));
    properties.put("datatype", Map.of("type", "string", "description",
        "Only value constraints of these datatypes. Up to 20 distinct comma-separated names, e.g. iri,xsd:string."));
    properties.put("value_count", COUNT.schema("Exact indexed answer count. Omit min_values and max_values."));
    properties.put("min_values", COUNT.schema("Inclusive minimum indexed answer count."));
    properties.put("max_values", COUNT.schema("Inclusive maximum indexed answer count."));
    properties.put("category_id", Map.of("type", "string", "description", "Full HTTP or HTTPS category identifier."));
    properties.put("sharing", Map.of("type", "string", "enum", SHARING, "description",
        "Sharing view. Omit or leave empty for all accessible resources."));
    properties.put("version", Map.of("type", "string", "enum", VERSION, "description",
        "Revision selector for versioned resources (default all)."));
    properties.put("publication_status", Map.of("type", "string", "enum", STATUS, "description",
        "Publication status for versioned resources (default all)."));
    properties.put("sort", Map.of("type", "string", "description",
        "Comma-separated fields from " + SORT + ". Prefix with - for descending, e.g. foldersFirst,-createdOnTS. "
            + "Omit to preserve text search ranking."));
    properties.put("limit", LIMIT.schema("Page size (default 100)."));
    properties.put("offset", OFFSET.schema("Number of resources to skip (default 0)."));

    McpSchema.Tool tool = McpSchema.Tool.builder("search_resources", ToolSchemas.object(properties, List.of()))
        .title("Search CEDAR resources")
        .description("Read-only GET /search. Find resources you can access. Use [pv] for possible answers "
            + "on value constraints and fields, or [pv]= for exact matches. For a two-answer set use "
            + "q='[pv]=Yes AND [pv]=No' with value_count=2. Returns the server's JSON page unchanged, "
            + "including resources, totalCount, currentOffset, paging and any valueCount and matchedValues.")
        .annotations(McpSchema.ToolAnnotations.builder().readOnlyHint(true).build())
        .build();

    return new ArtifactCrudTools.RegisteredTool(tool, (exchange, request) -> {
      Map<String, Object> args = request.arguments() == null ? Map.of() : request.arguments();
      try {
        String path = searchPath(properties.keySet(), args);
        CedarHttp.CedarResponse response = http.request("GET", path, null, null, ArtifactFormat.JSON);
        return response.isSuccess() ? ArtifactCrudTools.success(response.body()) : ArtifactCrudTools.serverError(response);
      } catch (RuntimeException e) {
        return ArtifactCrudTools.error(e.getMessage());
      }
    });
  }

  private static String searchPath(Set<String> names, Map<String, Object> args)
  {
    if (!names.containsAll(args.keySet()))
      throw new IllegalArgumentException("Unknown search_resources argument");
    if (args.containsKey("value_count") && (args.containsKey("min_values") || args.containsKey("max_values")))
      throw new IllegalArgumentException("value_count cannot be combined with min_values or max_values");

    StringJoiner query = new StringJoiner("&", "/search?", "").setEmptyValue("/search");
    for (String name : names) {
      if (!args.containsKey(name))
        continue;
      Object raw = args.get(name);
      String value = switch (name) {
        case "limit" -> LIMIT.parse(name, raw);
        case "offset" -> OFFSET.parse(name, raw);
        case "value_count", "min_values", "max_values" -> COUNT.parse(name, raw);
        default -> stringParameter(name, raw);
      };
      query.add(name + "=" + encode(value));
    }
    if (args.get("min_values") instanceof Number min && args.get("max_values") instanceof Number max
        && min.intValue() > max.intValue())
      throw new IllegalArgumentException("min_values must not exceed max_values");
    return query.toString();
  }

  /** The REST endpoint binds these parameters as Java Integers. Never truncate a JSON number. */
  private record Bounds(int min, int max)
  {
    Map<String, Object> schema(String description)
    {
      return Map.of("type", "integer", "minimum", min, "maximum", max, "description", description);
    }

    String parse(String name, @Nullable Object raw)
    {
      if (raw instanceof Number number) {
        try {
          int value = new BigDecimal(number.toString()).intValueExact();
          if (value >= min && value <= max)
            return Integer.toString(value);
        } catch (ArithmeticException | NumberFormatException ignored) {
          // Fractional, non-finite or outside the server's Integer range.
        }
      }
      throw new IllegalArgumentException(name + " must be an integer from " + min + " to " + max);
    }
  }

  private static String stringParameter(String name, @Nullable Object raw)
  {
    if (!(raw instanceof String value))
      throw new IllegalArgumentException(name + " must be a string");
    switch (name) {
      case "q" -> {
        if (value.trim().isEmpty())
          throw new IllegalArgumentException("q must not be blank");
      }
      case "resource_types", "sort" -> {
        boolean sort = name.equals("sort");
        List<String> choices = sort ? SORT : TYPES;
        if (!sort && value.trim().isEmpty())
          throw new IllegalArgumentException("resource_types must not be blank");
        for (String item : value.trim().split(",")) {
          if (!item.isEmpty())
            requireChoice(name, sort && item.startsWith("-") ? item.substring(1) : item, choices);
        }
      }
      case "datatype" -> {
        var distinct = new HashSet<String>();
        for (String item : value.split(",", -1)) {
          if (!DATATYPE.matcher(item.trim()).matches())
            throw new IllegalArgumentException("Each datatype must be iri or a prefixed name such as xsd:string");
          distinct.add(item.trim());
        }
        if (distinct.size() > 20)
          throw new IllegalArgumentException("At most 20 distinct datatypes are allowed");
      }
      case "category_id" -> {
        try {
          URI uri = new URI(value);
          if (uri.getHost() != null
              && ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())))
            return value;
        } catch (URISyntaxException ignored) {
          // Give the same diagnostic for malformed and relative identifiers.
        }
        throw new IllegalArgumentException("category_id must be a full HTTP or HTTPS address");
      }
      case "sharing" -> requireChoice(name, value, SHARING);
      case "version" -> requireChoice(name, value, VERSION);
      case "publication_status" -> requireChoice(name, value, STATUS);
    }
    return value;
  }

  private static void requireChoice(String name, String value, List<String> choices)
  {
    if (!choices.contains(value))
      throw new IllegalArgumentException("Invalid " + name + ". Choose from " + choices);
  }

  /** Encode one raw value, leaving only RFC 3986 unreserved characters literal. */
  private static String encode(String value)
  {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20").replace("*", "%2A").replace("%7E", "~");
  }
}
