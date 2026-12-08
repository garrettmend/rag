package com.example.rag.agent;

import com.example.rag.embedding.EmbeddingService;
import com.example.rag.query.HybridSearchService;
import com.example.rag.storage.ChunkResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.core.document.Document;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.*;

import java.util.*;

/**
 * A small tool-calling agent on the Bedrock Converse API.
 * The model gets two tools, document search and note creation, and decides which (if either) to call.
 * The service runs the request, execute, respond loop until the model gives a final answer or {@link #MAX_TURNS} is reached.
 */
@Service
public class AgentService {

    private static final Logger log = LoggerFactory.getLogger(AgentService.class);

    private static final int MAX_TURNS = 5;
    private static final int SEARCH_TOP_K = 5;

    private static final String SYSTEM_PROMPT = """
            You are an assistant for a user's uploaded documents. You have two tools:
            - search_documents: use it whenever the user asks about the content of their documents. \
            Answer only from the results and cite them inline by number, like [1]. \
            If the results don't contain the answer, say you don't know.
            - create_note: use it whenever the user asks you to save, remember, note, or write down something.             You have no memory between conversations, so saving a note is the only way to remember anything.
            For greetings or general chat, reply directly without a tool.""";

    private final BedrockRuntimeClient client;
    private final EmbeddingService embeddingService;
    private final HybridSearchService hybridSearchService;
    private final NoteRepository noteRepository;
    private final ToolConfiguration toolConfig;

    @Value("${aws.bedrock.chat-model-id}")
    private String modelId;

    /**
     * Creates the agent with a synchronous Bedrock client and its two tool definitions.
     *
     * @param region              the AWS region hosting the Bedrock model
     * @param embeddingService    embeds search queries
     * @param hybridSearchService runs document search
     * @param noteRepository      stores notes
     */
    public AgentService(@Value("${aws.region}") String region,
                        EmbeddingService embeddingService,
                        HybridSearchService hybridSearchService,
                        NoteRepository noteRepository) {
        this.client = BedrockRuntimeClient.builder().region(Region.of(region)).build();
        this.embeddingService = embeddingService;
        this.hybridSearchService = hybridSearchService;
        this.noteRepository = noteRepository;
        this.toolConfig = ToolConfiguration.builder()
                .tools(
                        tool("search_documents",
                                "Search the user's uploaded documents with hybrid semantic and keyword search. "
                                        + "Returns up to five numbered text passages. Use for any question about "
                                        + "what the documents say.",
                                new LinkedHashMap<>(Map.of(
                                        "query", "What to search for, phrased as a short question or keywords"))),
                        tool("create_note",
                                "Save a note for the user. Use whenever the user asks to save, remember, or note "
                                        + "something, including their preferences. Do not use for questions. "
                                        + "Returns the new note's ID.",
                                new LinkedHashMap<>(Map.of(
                                        "title", "A short title for the note, at most a few words",
                                        "body", "The full text of the note"))))
                .build();
    }

    /**
     * One tool call the model made, for showing which tool it picked.
     *
     * @param tool   the tool name
     * @param input  the arguments the model passed
     * @param result the text returned to the model
     * @param error  whether the tool failed
     */
    public record ToolCall(String tool, Map<String, String> input, String result, boolean error) {}

    /**
     * The agent's final answer and every tool call made on the way.
     *
     * @param answer    the final text reply
     * @param toolCalls the tool calls, in order
     */
    public record AgentReply(String answer, List<ToolCall> toolCalls) {}

    /**
     * Runs the agent loop for one user message.
     *
     * @param tenantId    the tenant whose documents and notes the tools act on
     * @param userMessage the user's message
     * @return the final answer and the tool calls made
     */
    public AgentReply chat(UUID tenantId, String userMessage) {
        List<Message> messages = new ArrayList<>();
        messages.add(Message.builder()
                .role(ConversationRole.USER)
                .content(ContentBlock.fromText(userMessage))
                .build());
        List<ToolCall> toolCalls = new ArrayList<>();

        for (int turn = 0; turn < MAX_TURNS; turn++) {
            ConverseResponse response = client.converse(ConverseRequest.builder()
                    .modelId(modelId)
                    .system(SystemContentBlock.fromText(SYSTEM_PROMPT))
                    .messages(messages)
                    .toolConfig(toolConfig)
                    .build());

            Message assistant = response.output().message();
            // The model's turn goes back into the history unchanged, tool-use blocks included.
            messages.add(assistant);

            if (response.stopReason() != StopReason.TOOL_USE) {
                return new AgentReply(textOf(assistant), toolCalls);
            }

            // The model may ask for several tools in one turn: run them all and
            // return every result in a single user message.
            List<ContentBlock> results = new ArrayList<>();
            for (ContentBlock block : assistant.content()) {
                ToolUseBlock call = block.toolUse();
                if (call == null) {
                    continue;
                }
                ToolCall executed = execute(tenantId, call);
                toolCalls.add(executed);
                results.add(ContentBlock.fromToolResult(ToolResultBlock.builder()
                        .toolUseId(call.toolUseId())
                        .status(executed.error() ? ToolResultStatus.ERROR : ToolResultStatus.SUCCESS)
                        .content(ToolResultContentBlock.fromText(executed.result()))
                        .build()));
            }
            messages.add(Message.builder().role(ConversationRole.USER).content(results).build());
        }

        return new AgentReply("I stopped after " + MAX_TURNS + " rounds of tool calls without a final answer.",
                toolCalls);
    }

    /**
     * Runs one tool call. Failures are returned to the model as error results instead of thrown,
     * so it can recover or explain the problem.
     *
     * @param tenantId the tenant to act for
     * @param call     the model's tool-use block
     * @return the call with its result
     */
    private ToolCall execute(UUID tenantId, ToolUseBlock call) {
        Map<String, String> input = stringArgs(call.input());
        log.info("Agent tool call: {} {}", call.name(), input);
        try {
            String result = switch (call.name()) {
                case "search_documents" -> searchDocuments(tenantId, required(input, "query"));
                case "create_note" -> {
                    UUID id = noteRepository.create(tenantId, required(input, "title"), required(input, "body"));
                    yield "Note saved with id " + id;
                }
                default -> throw new IllegalArgumentException("Unknown tool: " + call.name());
            };
            return new ToolCall(call.name(), input, result, false);
        } catch (RuntimeException e) {
            log.warn("Agent tool {} failed", call.name(), e);
            return new ToolCall(call.name(), input, "Error: " + e.getMessage(), true);
        }
    }

    /**
     * Runs hybrid search and formats the chunks as numbered passages the model can cite.
     *
     * @param tenantId the tenant
     * @param query    the search query
     * @return the numbered passages, or a no-results message
     */
    private String searchDocuments(UUID tenantId, String query) {
        List<ChunkResult> chunks = hybridSearchService.search(
                tenantId, embeddingService.embed(query), query, SEARCH_TOP_K);
        if (chunks.isEmpty()) {
            return "No matching passages found.";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < chunks.size(); i++) {
            sb.append("[%d] %s\n\n".formatted(i + 1, chunks.get(i).content()));
        }
        return sb.toString();
    }

    /**
     * Returns a required, non-blank string argument.
     *
     * @param input the parsed arguments
     * @param name  the argument name
     * @return its value
     * @throws IllegalArgumentException if it is missing or blank
     */
    private static String required(Map<String, String> input, String name) {
        String value = input.get(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing required argument '" + name + "'");
        }
        return value;
    }

    /**
     * Converts the model's tool input into a map of its string-valued arguments.
     *
     * @param input the tool input document
     * @return argument name to value; non-string values are skipped
     */
    private static Map<String, String> stringArgs(Document input) {
        Map<String, String> args = new LinkedHashMap<>();
        if (input != null && input.isMap()) {
            input.asMap().forEach((key, value) -> {
                if (value != null && value.isString()) {
                    args.put(key, value.asString());
                }
            });
        }
        return args;
    }

    /**
     * Joins the text blocks of a message.
     *
     * @param message the assistant message
     * @return its text
     */
    private static String textOf(Message message) {
        StringBuilder sb = new StringBuilder();
        for (ContentBlock block : message.content()) {
            if (block.text() != null) {
                sb.append(block.text());
            }
        }
        return sb.toString().trim();
    }

    /**
     * Builds a tool definition whose parameters are all required strings.
     *
     * @param name        the tool name
     * @param description what the tool does and when to use it
     * @param params      parameter name to description, in display order
     * @return the Converse tool
     */
    private static Tool tool(String name, String description, Map<String, String> params) {
        Map<String, Document> properties = new LinkedHashMap<>();
        params.forEach((param, paramDescription) -> properties.put(param, Document.mapBuilder()
                .putString("type", "string")
                .putString("description", paramDescription)
                .build()));

        Document schema = Document.mapBuilder()
                .putString("type", "object")
                .putDocument("properties", Document.fromMap(properties))
                .putList("required", params.keySet().stream().map(Document::fromString).toList())
                .build();

        return Tool.fromToolSpec(ToolSpecification.builder()
                .name(name)
                .description(description)
                .inputSchema(ToolInputSchema.fromJson(schema))
                .build());
    }
}
