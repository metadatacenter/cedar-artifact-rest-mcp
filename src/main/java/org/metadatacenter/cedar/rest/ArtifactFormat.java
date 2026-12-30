package org.metadatacenter.cedar.rest;

import org.jspecify.annotations.Nullable;

/**
 * A serialization a request or response body travels in. YAML and JSON are equal serializations of the
 * artifact model and are the two a caller can ask for; YAML is the one this MCP prefers, because it is an order of
 * magnitude smaller than CEDAR's JSON-LD and is what the rest of the ecosystem authors in.
 *
 * <p>The media type for YAML is the one RFC 9512 registers. CEDAR also answers to
 * {@code application/x-yaml}, the spelling it used before that registration.
 *
 * <p>{@link #JSON_MERGE_PATCH} is the RFC 7396 media type CEDAR requires on a request that changes one
 * property of an artifact's record. It carries a request body only and never an artifact.
 */
public enum ArtifactFormat
{
  YAML("application/yaml"),
  JSON("application/json"),
  JSON_MERGE_PATCH("application/merge-patch+json");

  private final String mediaType;

  ArtifactFormat(String mediaType)
  {
    this.mediaType = mediaType;
  }

  public String mediaType()
  {
    return mediaType;
  }

  /** The format a {@code format} tool argument names; anything but {@code json} means YAML. */
  public static ArtifactFormat fromArgument(@Nullable String argument)
  {
    return "json".equalsIgnoreCase(argument) ? JSON : YAML;
  }
}
