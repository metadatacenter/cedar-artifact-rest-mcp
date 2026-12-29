package org.metadatacenter.cedar.rest;

import org.jspecify.annotations.Nullable;

import java.net.URI;

/**
 * Runtime configuration for the CEDAR resource-server connection, read from the environment:
 *
 * <ul>
 *   <li>{@code CEDAR_API_KEY} — the CEDAR API key (required for any live call). May be given
 *       bare or already prefixed with {@code apiKey }.</li>
 *   <li>{@code CEDAR_BASE_URL} — resource-server base URL; defaults to production.</li>
 * </ul>
 *
 * <p>The key is never logged or echoed; only {@link #authorizationHeader()} consumes it, and
 * {@link #redact} removes it from any text bound for the caller.
 */
public final class CedarConfig
{
  private static final String PRODUCTION_HOST = "resource.metadatacenter.org";
  private static final String DEFAULT_BASE_URL = "https://" + PRODUCTION_HOST;
  private static final String KEY_PREFIX = "apiKey ";
  static final String REDACTED = "[REDACTED]";

  private final String baseUrl;
  private final boolean defaultBase;
  private final String apiKey;

  CedarConfig(@Nullable String base, @Nullable String key)
  {
    if (base == null || base.isBlank()) {
      defaultBase = true;
      baseUrl = DEFAULT_BASE_URL;
    } else {
      defaultBase = false;
      base = base.trim();
      while (base.endsWith("/"))
        base = base.substring(0, base.length() - 1);
      baseUrl = base;
    }
    this.apiKey = key == null ? "" : key.trim();
  }

  public static CedarConfig fromEnv()
  {
    return new CedarConfig(System.getenv("CEDAR_BASE_URL"), System.getenv("CEDAR_API_KEY"));
  }

  public String baseUrl() { return baseUrl; }

  /**
   * The base URL as a URI, or null when it is not an absolute {@code http} or {@code https} URL
   * with a host and without user information, a query or a fragment. A request is only ever sent
   * to the scheme and authority this names.
   */
  @Nullable URI baseUri()
  {
    URI uri;
    try {
      uri = new URI(baseUrl);
    } catch (java.net.URISyntaxException e) {
      return null;
    }
    String scheme = uri.getScheme();
    boolean web = "https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme);
    String authority = uri.getRawAuthority();
    if (!web || authority == null || authority.isEmpty() || authority.contains("@")
        || uri.getRawQuery() != null || uri.getRawFragment() != null)
      return null;
    return uri;
  }

  /** The first path segment the transport would refuse, including in a configured base path. */
  static @Nullable String dotSegment(URI uri)
  {
    for (String segment : uri.getRawPath().split("/", -1))
      if (segment.equals(".") || segment.equals(".."))
        return segment;
    return null;
  }

  /**
   * Only display a parsed server origin. A raw URI authority can contain arbitrary text, and
   * even a parsed IPv6 address may carry a local interface identifier after a percent sign.
   */
  String targetDescription()
  {
    URI uri = baseUri();
    if (uri == null || uri.getHost() == null || uri.getHost().contains("%")
        || uri.getRawAuthority().endsWith(":") || uri.getPort() == 0 || uri.getPort() > 65535
        || dotSegment(uri) != null)
      return "invalid CEDAR_BASE_URL (explicit)";

    String host = uri.getHost();
    boolean https = "https".equalsIgnoreCase(uri.getScheme());
    int port = uri.getPort() == -1 ? (https ? 443 : 80) : uri.getPort();
    String origin = (https ? "https://" : "http://") + host + ":" + port;
    String source = defaultBase ? "default production, CEDAR_BASE_URL unset or blank" : "explicit CEDAR_BASE_URL";
    if (!defaultBase && (PRODUCTION_HOST.equalsIgnoreCase(host) || (PRODUCTION_HOST + ".").equalsIgnoreCase(host)))
      source += ", production host";
    String path = uri.getRawPath().isEmpty() ? "" : ", non-root base path hidden";
    return redact(origin + " (" + source + path + ")");
  }

  public boolean hasApiKey() { return !apiKey.isBlank(); }

  /**
   * Whether the key can travel in an HTTP header. A header value carries visible ASCII, spaces and
   * tabs only; a key holding anything else, such as a line break pasted into the environment,
   * would be refused by the HTTP client with the whole value in its message.
   */
  boolean apiKeyFitsAHeader()
  {
    for (int i = 0; i < apiKey.length(); i++) {
      char c = apiKey.charAt(i);
      if (c != '\t' && (c < 0x20 || c > 0x7e))
        return false;
    }
    return true;
  }

  /**
   * The {@code Authorization} header value CEDAR expects: {@code apiKey <key>}. Tolerates a key
   * that already carries the {@code apiKey } prefix.
   */
  public String authorizationHeader()
  {
    return apiKey.startsWith(KEY_PREFIX) ? apiKey : KEY_PREFIX + apiKey;
  }

  /**
   * The text with every occurrence of the API key replaced by {@value #REDACTED}. Applied to any
   * message or error body that could carry the key back to the caller, such as a proxy page that
   * echoes the request headers.
   */
  public String redact(@Nullable String text)
  {
    if (text == null)
      return "";
    String secret = apiKey.startsWith(KEY_PREFIX) ? apiKey.substring(KEY_PREFIX.length()).trim() : apiKey;
    if (secret.isEmpty() || !text.contains(secret))
      return text;
    return text.replace(secret, REDACTED);
  }

  /** Only the safe target and whether a key is set. */
  @Override public String toString()
  {
    return "CedarConfig[target=" + targetDescription() + ", apiKey=" + (hasApiKey() ? REDACTED : "unset") + "]";
  }
}
