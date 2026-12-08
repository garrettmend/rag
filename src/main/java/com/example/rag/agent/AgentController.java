package com.example.rag.agent;

import com.example.rag.tenant.TenantContext;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * REST controller for the tool-calling agent demo.
 * {@code POST /agent} lets the model choose between document search and note creation;
 * {@code GET /agent/notes} lists the notes it has saved for the current tenant.
 */
@RestController
@RequestMapping("/agent")
public class AgentController {

    private final AgentService agentService;
    private final NoteRepository noteRepository;

    /**
     * Creates the controller.
     *
     * @param agentService   runs the agent loop
     * @param noteRepository lists saved notes
     */
    public AgentController(AgentService agentService, NoteRepository noteRepository) {
        this.agentService = agentService;
        this.noteRepository = noteRepository;
    }

    /**
     * JSON body for an agent request.
     *
     * @param message the user's message
     */
    public record AgentRequest(String message) {}

    /**
     * Runs the agent on one message.
     *
     * @param request the message
     * @return the final answer and the tool calls the model made
     */
    @PostMapping
    public AgentService.AgentReply chat(@RequestBody AgentRequest request) {
        return agentService.chat(TenantContext.get(), request.message());
    }

    /**
     * Lists the current tenant's 50 most recent notes.
     *
     * @return the notes, newest first
     */
    @GetMapping("/notes")
    public List<NoteRepository.Note> notes() {
        return noteRepository.list(TenantContext.get(), 50);
    }
}
