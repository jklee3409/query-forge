-- Punctuation becomes spaces, so application.yml is indexed as the two words application and yml.
-- TextSearchSql replaces the same characters in search terms. The two lists must stay equal.
ALTER TABLE corpus_chunks
    ADD COLUMN search_vector tsvector GENERATED ALWAYS AS (
        setweight(to_tsvector('english', translate(section_path_text, './:@$_-', '       ')), 'A')
        || to_tsvector('english', translate(chunk_text, './:@$_-', '       '))
    ) STORED;

CREATE INDEX idx_corpus_chunks_search_vector
    ON corpus_chunks USING gin (search_vector);
