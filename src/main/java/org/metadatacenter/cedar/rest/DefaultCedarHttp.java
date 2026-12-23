package org.metadatacenter.cedar.rest;

import org.jspecify.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Production {@link CedarHttp} over {@code java.net.http.HttpClient}. Adds the
 * {@code Authorization: apiKey <key>} header and the content negotiation that selects an
 * artifact's serialization, carries the {@code If-Match} a write needs and the {@code ETag} a
 * read returns, and turns transport failures into a {@link RuntimeException} the calling tool
 * surfaces as an error result.
 *
 * <p>Every request is bounded. It goes only to the scheme, host and port of the configured base
 * URL, and a redirect is answered to the caller rather than followed, so the key never travels to
 * another origin. The whole exchange, body included, must finish within a deadline, and a response
 * body larger than a fixed limit is abandoned rather than read into memory. The key is removed from
 * every failure message and every error body before either reaches the caller.
 */
public final class DefaultCedarHttp implements CedarHttp
{
  /** How long a connection may take to open. */
  static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
  /** How long a whole exchange may take, from sending the request to the last byte of the body. */
  static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);
  /**
   * The largest response body read. The largest production artifact is under 1 MB of JSON, so
   * this leaves a wide margin while keeping a runaway response from exhausting the heap.
   */
  static final long MAX_RESPONSE_BYTES = 32L * 1024 * 1024;

  private final CedarConfig config;
  private final HttpClient client;
  private final Duration requestTimeout;
  private final long maxResponseBytes;

  public DefaultCedarHttp(CedarConfig config)
  {
    this(config, REQUEST_TIMEOUT, MAX_RESPONSE_BYTES);
  }

  DefaultCedarHttp(CedarConfig config, Duration requestTimeout, long maxResponseBytes)
  {
    this.config = config;
    this.requestTimeout = requestTimeout;
    this.maxResponseBytes = maxResponseBytes;
    this.client = HttpClient.newBuilder()
        .connectTimeout(CONNECT_TIMEOUT)
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();
  }

  @Override public CedarResponse request(String method, String pathAndQuery, @Nullable String body,
      @Nullable ArtifactFormat bodyFormat, ArtifactFormat accept, @Nullable String ifMatch)
  {
    if (!config.hasApiKey())
      throw new IllegalStateException(
          "CEDAR_API_KEY is not set. Add it to the MCP server environment, then restart the MCP "
              + "server so it reads the new value. The ping tool works without an API key.");
    if (!config.apiKeyFitsAHeader())
      throw new IllegalStateException(
          "CEDAR_API_KEY contains a character an HTTP header cannot carry, such as a line break. "
              + "Correct it in the MCP server environment, then restart the MCP server.");

    URI target = target(pathAndQuery);
    HttpRequest.BodyPublisher bodyPublisher = body == null
        ? HttpRequest.BodyPublishers.noBody()
        : HttpRequest.BodyPublishers.ofString(body);

    HttpRequest.Builder builder = HttpRequest.newBuilder()
        .uri(target)
        .timeout(requestTimeout)
        .header("Authorization", config.authorizationHeader())
        .header("Accept", accept.mediaType())
        .method(method, bodyPublisher);
    if (body != null) {
      if (bodyFormat == null)
        throw new IllegalArgumentException("a request body needs the format it is written in");
      builder.header("Content-Type", bodyFormat.mediaType());
    }
    if (ifMatch != null && !ifMatch.isBlank()) {
      try {
        builder.header("If-Match", ifMatch);
      } catch (IllegalArgumentException e) {
        throw new IllegalStateException("CEDAR answered with an entity tag no request can carry back");
      }
    }

    CompletableFuture<HttpResponse<String>> pending =
        client.sendAsync(builder.build(), info -> boundedBody(info, maxResponseBytes));
    try {
      HttpResponse<String> response = pending.get(requestTimeout.toMillis(), TimeUnit.MILLISECONDS);
      String responseBody = response.body();
      boolean success = response.statusCode() >= 200 && response.statusCode() < 300;
      return new CedarResponse(response.statusCode(), success ? responseBody : config.redact(responseBody),
          response.headers().firstValue("ETag").orElse(null));
    } catch (TimeoutException e) {
      pending.cancel(true);
      throw failure(method, pathAndQuery, "no complete answer within " + requestTimeout.toSeconds() + " seconds");
    } catch (InterruptedException e) {
      pending.cancel(true);
      Thread.currentThread().interrupt();
      throw failure(method, pathAndQuery, "interrupted");
    } catch (ExecutionException e) {
      throw failure(method, pathAndQuery, describe(e.getCause() == null ? e : e.getCause()));
    }
  }

  /**
   * The URI a request goes to: the base URL followed by the path. Refuses a path that would leave
   * the configured origin, climb out of the base path or carry a fragment, so no argument a tool
   * forwards can send the request, and the key with it, anywhere else.
   */
  URI target(String pathAndQuery)
  {
    URI base = config.baseUri();
    if (base == null)
      throw new IllegalStateException(
          "CEDAR_BASE_URL must be an absolute http or https URL with a host and without user "
              + "information, a query or a fragment, such as https://resource.metadatacenter.org.");
    if (!pathAndQuery.startsWith("/") || pathAndQuery.startsWith("//"))
      throw new IllegalArgumentException("a request path must begin with a single '/'");
    URI target;
    try {
      target = new URI(config.baseUrl() + pathAndQuery);
    } catch (java.net.URISyntaxException e) {
      throw new IllegalArgumentException("the request path is not a valid URI path: " + e.getReason());
    }
    if (!base.getScheme().equalsIgnoreCase(target.getScheme())
        || !Objects.equals(base.getRawAuthority(), target.getRawAuthority())
        || target.getRawFragment() != null)
      throw new IllegalArgumentException("the request path leaves the configured CEDAR server");
    for (String segment : target.getRawPath().split("/", -1))
      if (segment.equals(".") || segment.equals(".."))
        throw new IllegalArgumentException("the request path holds a '" + segment + "' segment");
    return target;
  }

  private RuntimeException failure(String method, String pathAndQuery, String reason)
  {
    return new RuntimeException(config.redact(
        "HTTP " + method + " " + pathAndQuery + " to CEDAR failed: " + reason));
  }

  /** A transport failure in words: its message, or its kind where it carries none. */
  private static String describe(Throwable failure)
  {
    for (Throwable t = failure; t != null; t = t.getCause())
      if (t.getMessage() != null && !t.getMessage().isBlank())
        return t.getMessage();
    return failure.getClass().getSimpleName();
  }

  /** Signals a response body longer than the limit. */
  static final class ResponseTooLargeException extends RuntimeException
  {
    ResponseTooLargeException(long limit)
    {
      super("the response body exceeds the " + limit + "-byte limit and was not read");
    }
  }

  private static HttpResponse.BodySubscriber<String> boundedBody(HttpResponse.ResponseInfo info, long limit)
  {
    long declared = info.headers().firstValueAsLong("Content-Length").orElse(-1L);
    return new BoundedStringSubscriber(limit, declared, charsetOf(info.headers()));
  }

  /** The charset a {@code Content-Type} names, UTF-8 when it names none or one this JVM lacks. */
  static Charset charsetOf(HttpHeaders headers)
  {
    String contentType = headers.firstValue("Content-Type").orElse("");
    for (String parameter : contentType.split(";")) {
      String trimmed = parameter.trim();
      if (trimmed.regionMatches(true, 0, "charset=", 0, 8)) {
        try {
          return Charset.forName(trimmed.substring(8).replace("\"", "").trim());
        } catch (RuntimeException e) {
          return StandardCharsets.UTF_8;
        }
      }
    }
    return StandardCharsets.UTF_8;
  }

  /**
   * Reads a body into a string, abandoning it once it passes the limit. A body whose declared length
   * already exceeds the limit is refused before a byte of it is read.
   */
  static final class BoundedStringSubscriber implements HttpResponse.BodySubscriber<String>
  {
    private final long limit;
    private final long declaredLength;
    private final Charset charset;
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final CompletableFuture<String> result = new CompletableFuture<>();
    private Flow.@Nullable Subscription subscription;
    private long received;

    BoundedStringSubscriber(long limit, long declaredLength, Charset charset)
    {
      this.limit = limit;
      this.declaredLength = declaredLength;
      this.charset = charset;
    }

    @Override public void onSubscribe(Flow.Subscription subscription)
    {
      this.subscription = subscription;
      if (declaredLength > limit) {
        subscription.cancel();
        result.completeExceptionally(new ResponseTooLargeException(limit));
        return;
      }
      subscription.request(Long.MAX_VALUE);
    }

    @Override public void onNext(List<ByteBuffer> buffers)
    {
      if (result.isDone())
        return;
      for (ByteBuffer buffer : buffers) {
        received += buffer.remaining();
        if (received > limit) {
          if (subscription != null)
            subscription.cancel();
          bytes.reset();
          result.completeExceptionally(new ResponseTooLargeException(limit));
          return;
        }
        byte[] chunk = new byte[buffer.remaining()];
        buffer.get(chunk);
        bytes.write(chunk, 0, chunk.length);
      }
    }

    @Override public void onError(Throwable throwable)
    {
      result.completeExceptionally(throwable);
    }

    @Override public void onComplete()
    {
      result.complete(new String(bytes.toByteArray(), charset));
    }

    @Override public CompletionStage<String> getBody()
    {
      return result;
    }
  }
}
