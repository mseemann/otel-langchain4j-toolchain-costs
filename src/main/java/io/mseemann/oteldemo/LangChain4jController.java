package io.mseemann.oteldemo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.anthropic.AnthropicChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;

/**
 * /lc4j/order-status in Jaeger:
 *
 * [HTTP GET /lc4j/order-status]
 *   |- [chat claude-haiku-...]             step 1: model asks for lookup_order
 *   |- [execute_tool lookup_order]         returns a tracking ID
 *   |- [chat claude-haiku-...]             step 2: model asks for get_tracking_status
 *   |- [execute_tool get_tracking_status]  returns the shipping status
 *   |- [chat claude-haiku-...]             step 3: final answer
 *
 * Five spans, three of them billable model calls.
 */
@RestController
@RequestMapping("/lc4j")
public class LangChain4jController {

    private static final Logger log = LoggerFactory.getLogger(LangChain4jController.class);
    private static final int MAX_TOOL_STEPS = 4;

    private final AnthropicChatModel chatModel;
    private final Tracer tracer;

    // Local instance, not a Spring bean - keeps this class independent of
    // Jackson auto-configuration.
    private final ObjectMapper argumentsMapper = new ObjectMapper();

    public LangChain4jController(AnthropicChatModel chatModel, OpenTelemetry openTelemetry) {
        this.chatModel = chatModel;
        this.tracer = openTelemetry.getTracer("otel-langchain4j-demo");
    }

    // get_tracking_status needs the tracking ID that lookup_order returns, so
    // the model can't plan both calls up front. Generic loop instead of a
    // fixed sequence: keep calling the model, execute whatever tool(s) it
    // asks for, feed the results back, until it answers. MAX_TOOL_STEPS is
    // just a safety net against a model stuck re-requesting tools.
    @GetMapping("/order-status")
    public String orderStatus(@RequestParam(defaultValue = "ORD-4711") String orderNumber) {
        log.info("lc4j order-status called for order={}", orderNumber);

        ToolSpecification lookupOrderTool = ToolSpecification.builder()
                .name("lookup_order")
                .description("Looks up an order and returns its tracking ID")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("order_number", "The order number, e.g. ORD-4711")
                        .required(List.of("order_number"))
                        .build())
                .build();

        ToolSpecification trackingStatusTool = ToolSpecification.builder()
                .name("get_tracking_status")
                .description("Looks up the current shipping status for a tracking ID")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("tracking_id", "The tracking ID, e.g. TRK-4711")
                        .required(List.of("tracking_id"))
                        .build())
                .build();

        List<ToolSpecification> tools = List.of(lookupOrderTool, trackingStatusTool);

        List<ChatMessage> messages = new ArrayList<>();
        messages.add(UserMessage.from(
                "Where is order " + orderNumber + "? First look up the tracking ID, " +
                "then check its current shipping status. Use the available tools."));

        for (int step = 0; step < MAX_TOOL_STEPS; step++) {
            ChatRequest request = ChatRequest.builder()
                    .messages(messages)
                    .toolSpecifications(tools)
                    .build();

            ChatResponse response = chatModel.chat(request);
            messages.add(response.aiMessage());

            if (response.finishReason() != FinishReason.TOOL_EXECUTION) {
                return response.aiMessage().text();
            }

            for (ToolExecutionRequest toolCall : response.aiMessage().toolExecutionRequests()) {
                String result = executeTool(toolCall);
                messages.add(ToolExecutionResultMessage.from(toolCall, result));
            }
        }

        return "Could not determine the shipping status (too many tool calls).";
    }

    private String executeTool(ToolExecutionRequest toolCall) {
        return switch (toolCall.name()) {
            case "lookup_order" -> executeLookupOrder(toolCall);
            case "get_tracking_status" -> executeTrackingStatus(toolCall);
            default -> "{\"error\":\"unknown tool " + toolCall.name() + "\"}";
        };
    }

    private String executeLookupOrder(ToolExecutionRequest toolCall) {
        String orderNumber = parseArguments(toolCall.arguments()).get("order_number").asText();
        String trackingId = "TRK-" + orderNumber.replaceAll("[^0-9]", "");

        Span span = tracer.spanBuilder("execute_tool lookup_order")
                .setAttribute(AttributeKey.stringKey("gen_ai.operation.name"), "execute_tool")
                .setAttribute(AttributeKey.stringKey("gen_ai.tool.name"),      "lookup_order")
                .setAttribute(AttributeKey.stringKey("gen_ai.tool.call.id"),   toolCall.id())
                .setAttribute(AttributeKey.stringKey("tool.input.order_number"), orderNumber)
                .startSpan();

        try (var ignored = span.makeCurrent()) {
            String result = String.format("{\"tracking_id\":\"%s\"}", trackingId);
            span.setAttribute(AttributeKey.stringKey("tool.output"), result);
            return result;
        } finally {
            span.end();
        }
    }

    private String executeTrackingStatus(ToolExecutionRequest toolCall) {
        String trackingId = parseArguments(toolCall.arguments()).get("tracking_id").asText();

        Span span = tracer.spanBuilder("execute_tool get_tracking_status")
                .setAttribute(AttributeKey.stringKey("gen_ai.operation.name"), "execute_tool")
                .setAttribute(AttributeKey.stringKey("gen_ai.tool.name"),      "get_tracking_status")
                .setAttribute(AttributeKey.stringKey("gen_ai.tool.call.id"),   toolCall.id())
                .setAttribute(AttributeKey.stringKey("tool.input.tracking_id"), trackingId)
                .startSpan();

        try (var ignored = span.makeCurrent()) {
            String result = String.format(
                    "{\"tracking_id\":\"%s\",\"status\":\"in_transit\"," +
                    "\"location\":\"Hamburg distribution center\",\"estimated_delivery\":\"2026-06-21\"}",
                    trackingId);
            span.setAttribute(AttributeKey.stringKey("tool.output"), result);
            return result;
        } finally {
            span.end();
        }
    }

    private JsonNode parseArguments(String json) {
        try {
            return argumentsMapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException("Could not parse tool arguments: " + json, e);
        }
    }
}
