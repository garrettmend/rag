package com.example.rag.agent;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Stores and lists the notes the agent creates, over the tenant-restricted rag_app connection.
 * Like {@link com.example.rag.storage.VectorStoreRepository}, each method sets the row-level-security tenant variable first.
 */
@Repository
public class NoteRepository {

    private final JdbcTemplate jdbcTemplate;

    /**
     * Creates the repository on the app (RLS-scoped) connection.
     *
     * @param jdbcTemplate the app JdbcTemplate
     */
    public NoteRepository(@Qualifier("appJdbcTemplate") JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * A saved note.
     *
     * @param id        the note ID
     * @param title     the short title
     * @param body      the note text
     * @param createdAt when it was saved
     */
    public record Note(UUID id, String title, String body, OffsetDateTime createdAt) {}

    /**
     * Saves a note for a tenant.
     *
     * @param tenantId the owning tenant
     * @param title    the short title
     * @param body     the note text
     * @return the new note's ID
     */
    @Transactional
    public UUID create(UUID tenantId, String title, String body) {
        applyTenant(tenantId);
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO notes (id, tenant_id, title, body) VALUES (?, ?, ?, ?)",
                id, tenantId, title, body
        );
        return id;
    }

    /**
     * Lists a tenant's most recent notes.
     *
     * @param tenantId the tenant
     * @param limit    the maximum number of notes
     * @return the notes, newest first
     */
    @Transactional
    public List<Note> list(UUID tenantId, int limit) {
        applyTenant(tenantId);
        return jdbcTemplate.query(
                "SELECT id, title, body, created_at FROM notes ORDER BY created_at DESC LIMIT ?",
                (rs, rowNum) -> new Note(
                        UUID.fromString(rs.getString("id")),
                        rs.getString("title"),
                        rs.getString("body"),
                        rs.getObject("created_at", OffsetDateTime.class)
                ),
                limit
        );
    }

    /**
     * Sets the RLS tenant variable for the current transaction only.
     *
     * @param tenantId the tenant to scope queries to
     */
    private void applyTenant(UUID tenantId) {
        jdbcTemplate.queryForObject(
                "SELECT set_config('app.current_tenant_id', ?, true)",
                String.class, tenantId.toString()
        );
    }
}
