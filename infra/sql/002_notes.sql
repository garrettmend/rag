-- Abort the script immediately if any SQL statement fails to prevent partial execution
\set ON_ERROR_STOP on

-- Notes the agent saves for a tenant through its create_note tool
CREATE TABLE IF NOT EXISTS notes (
  id         uuid PRIMARY KEY,
  tenant_id  uuid NOT NULL,
  title      text NOT NULL,
  body       text NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now()
);

-- Supports listing a tenant's notes newest first
CREATE INDEX IF NOT EXISTS notes_tenant_created_idx
  ON notes (tenant_id, created_at DESC);

-- The web app creates and lists notes; the worker never touches them
GRANT SELECT, INSERT ON notes TO rag_app;

-- Same tenant isolation as documents and chunks
ALTER TABLE notes ENABLE ROW LEVEL SECURITY;
ALTER TABLE notes FORCE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS rag_app_notes_tenant_isolation ON notes;
CREATE POLICY rag_app_notes_tenant_isolation ON notes
  FOR ALL TO rag_app
  USING (
    tenant_id = NULLIF(current_setting('app.current_tenant_id', true), '')::uuid
  )
  WITH CHECK (
    tenant_id = NULLIF(current_setting('app.current_tenant_id', true), '')::uuid
  );
