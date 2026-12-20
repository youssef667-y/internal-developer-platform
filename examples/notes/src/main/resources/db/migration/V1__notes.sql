CREATE TABLE notes (
    id BIGSERIAL PRIMARY KEY,
    text TEXT NOT NULL CHECK (length(text) BETWEEN 1 AND 1000),
    -- The task that wrote the note, to show that another task reads it later.
    written_by TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
