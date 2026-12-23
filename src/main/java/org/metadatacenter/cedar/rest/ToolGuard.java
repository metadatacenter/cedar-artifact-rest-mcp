package org.metadatacenter.cedar.rest;

import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;

/**
 * The last line of defence around every tool handler. A handler reports the failures it expects
 * as error results itself; this turns any it did not expect, a stack overflow included, into an
 * error result too, so a malformed call can neither take down the server nor return a Java stack
 * trace. It also removes the API key from the text of every error result.
 */
final class ToolGuard
{
  private ToolGuard() {}

  /** Each tool with its handler guarded. */
  static List<ArtifactCrudTools.RegisteredTool> guard(List<ArtifactCrudTools.RegisteredTool> tools,
      UnaryOperator<String> redact)
  {
    List<ArtifactCrudTools.RegisteredTool> guarded = new ArrayList<>(tools.size());
    for (ArtifactCrudTools.RegisteredTool tool : tools)
      guarded.add(new ArtifactCrudTools.RegisteredTool(tool.tool(), guard(tool.tool().name(), tool.handler(), redact)));
    return guarded;
  }

  /** The handler, answering an unexpected failure with an error result and redacting every error. */
  static BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest, McpSchema.CallToolResult> guard(
      String name,
      BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest, McpSchema.CallToolResult> handler,
      UnaryOperator<String> redact)
  {
    return (exchange, request) -> {
      McpSchema.CallToolResult result;
      try {
        result = handler.apply(exchange, request);
      } catch (StackOverflowError e) {
        return ArtifactCrudTools.error(name + " failed: the input is nested too deeply to process");
      } catch (RuntimeException e) {
        String message = e.getMessage() == null || e.getMessage().isBlank()
            ? e.getClass().getSimpleName()
            : e.getMessage();
        return ArtifactCrudTools.error(redact.apply(name + " failed: " + message));
      }
      if (result == null)
        return ArtifactCrudTools.error(name + " failed: it produced no result");
      return Boolean.TRUE.equals(result.isError()) ? redacted(result, redact) : result;
    };
  }

  private static McpSchema.CallToolResult redacted(McpSchema.CallToolResult result, UnaryOperator<String> redact)
  {
    if (result.content() == null)
      return result;
    List<McpSchema.Content> content = new ArrayList<>(result.content().size());
    for (McpSchema.Content item : result.content())
      content.add(item instanceof McpSchema.TextContent text
          ? McpSchema.TextContent.builder(redact.apply(text.text())).build()
          : item);
    return McpSchema.CallToolResult.builder().content(content).isError(true).build();
  }
}
