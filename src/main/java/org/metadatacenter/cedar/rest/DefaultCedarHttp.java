package org.metadatacenter.cedar.rest;

import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Production {@link CedarHttp} over {@code java.net.http.HttpClient}. Adds the
 * {@code Authorization: apiKey <key>} header and the content negotiation that selects an
 * artifact's serialization, carries the {@code If-Match} a write needs and the {@code ETag} a
 * read returns, and turns transport failures into a {@link RuntimeException} the calling tool
 * surfaces as an error result.
 */
public final class DefaultCedarHttp implements CedarHttp
{
  private final CedarConfig config;
  private final HttpClient client;

  public DefaultCedarHttp(CedarConfig config)
  {
    this.config = config;
    this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
  }

  @Override public CedarResponse request(String method, String pathAndQuery, @Nullable String body,
      @Nullable ArtifactFormat bodyFormat, ArtifactFormat accept, @Nullable String ifMatch)
  {
    if (!config.hasApiKey())
      throw new IllegalStateException(
          "CEDAR_API_KEY is not set. Add it to the MCP server environment, then restart the MCP "
              + "server so it reads the new value. The ping tool works without an API key.");

    HttpRequest.BodyPublisher bodyPublisher = body == null
        ? HttpRequest.BodyPublishers.noBody()
        : HttpRequest.BodyPublishers.ofString(body);

    HttpRequest.Builder builder = HttpRequest.newBuilder()
        .uri(URI.create(config.baseUrl() + pathAndQuery))
        .timeout(Duration.ofSeconds(60))
        .header("Authorization", config.authorizationHeader())
        .header("Accept", accept.mediaType())
        .method(method, bodyPublisher);
    if (body != null) {
      if (bodyFormat == null)
        throw new IllegalArgumentException("a request body needs the format it is written in");
      builder.header("Content-Type", bodyFormat.mediaType());
    }
    if (ifMatch != null && !ifMatch.isBlank())
      builder.header("If-Match", ifMatch);

    try {
      HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
      return new CedarResponse(response.statusCode(), response.body(),
          response.headers().firstValue("ETag").orElse(null));
    } catch (Exception e) {
      throw new RuntimeException(
          "HTTP " + method + " " + pathAndQuery + " to CEDAR failed: " + e.getMessage(), e);
    }
  }
}
