package io.queryforge.backend.rag.persistence.support;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/** SQL fragments shared by the text search over chunks and memories. Search terms are always bound parameters. */
public final class TextSearchSql {

    // Must match the characters that V52 replaces in corpus_chunks.search_vector.
    private static final String PUNCTUATION = "./:@$_-";

    private TextSearchSql() {
    }

    /** A tsquery that matches any of the terms. It matches nothing when every term is a stop word. */
    public static String anyTermQuery(List<String> patterns, MapSqlParameterSource parameters) {
        List<String> queries = new ArrayList<>();
        for (int index = 0; index < patterns.size(); index++) {
            String name = "searchTerm" + index;
            parameters.addValue(name, replacePunctuation(patterns.get(index)));
            queries.add("plainto_tsquery('english', :" + name + ")");
        }
        return "(" + String.join(" || ", queries) + ")";
    }

    public static String searchVector(String textExpression) {
        return "to_tsvector('english', translate(%s, '%s', '%s'))"
                .formatted(textExpression, PUNCTUATION, " ".repeat(PUNCTUATION.length()));
    }

    public static String anyMatch(List<String> conditions) {
        return "(" + String.join(" OR ", conditions) + ")";
    }

    public static String matchCount(List<String> conditions) {
        return conditions.stream()
                .map(condition -> "CASE WHEN " + condition + " THEN 1 ELSE 0 END")
                .collect(Collectors.joining(" + ", "(", ")"));
    }

    private static String replacePunctuation(String pattern) {
        String replaced = pattern;
        for (char punctuation : PUNCTUATION.toCharArray()) {
            replaced = replaced.replace(punctuation, ' ');
        }
        return replaced;
    }
}
