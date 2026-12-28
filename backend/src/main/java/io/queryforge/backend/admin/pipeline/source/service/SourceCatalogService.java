package io.queryforge.backend.admin.pipeline.source.service;

import io.queryforge.backend.admin.pipeline.configuration.AdminPipelineProperties;
import io.queryforge.backend.admin.pipeline.source.dto.SourceRegistration;
import io.queryforge.backend.admin.pipeline.source.repository.PipelineSourceRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@Service
@Slf4j
@RequiredArgsConstructor
public class SourceCatalogService {

    // 파일 이름으로 쓰므로 경로 구분 문자가 들어갈 수 없어야 한다.
    private static final Pattern SOURCE_ID_PATTERN = Pattern.compile("[a-z0-9][a-z0-9-]{1,99}");
    private static final Map<String, String> DEFAULT_DOMAIN_BY_SOURCE_ID = Map.ofEntries(
            Map.entry("spring-boot-reference", "spring"),
            Map.entry("spring-data-commons-reference", "spring"),
            Map.entry("spring-data-jpa-reference", "spring"),
            Map.entry("spring-framework-reference", "spring"),
            Map.entry("spring-security-reference", "spring"),
            Map.entry("docs-python-org-ko-3-14", "python")
    );
    private final AdminPipelineProperties properties;
    private final PipelineSourceRepository repository;
    private volatile Path repoRoot;

    /** 연구용 문서를 먼저 읽는다. 등록한 사이트가 같은 ID를 쓰면 연구용 문서의 설정을 지킨다. */
    public void syncSourcesFromConfig() {
        Set<String> trackedSourceIds = new HashSet<>();
        for (Map<String, Object> entry : readSourceEntries(trackedSourceDir())) {
            trackedSourceIds.add(String.valueOf(entry.get("source_id")));
            upsertSourceEntry(entry);
        }
        for (Map<String, Object> entry : readSourceEntries(registeredSourceDir())) {
            if (trackedSourceIds.contains(String.valueOf(entry.get("source_id")))) {
                log.warn("Skipping registered source that reuses a tracked source_id: {}", entry.get("source_id"));
                continue;
            }
            upsertSourceEntry(entry);
        }
    }

    /** git이 추적하지 않는 폴더에 저장하고 바로 DB에 반영한다. */
    public void registerSource(SourceRegistration registration) {
        String sourceId = registration.sourceId();
        if (sourceId == null || !SOURCE_ID_PATTERN.matcher(sourceId).matches()) {
            throw new IllegalArgumentException("sourceId는 영어 소문자, 숫자, 하이픈으로 2~100자여야 합니다.");
        }
        if (registration.startUrls().isEmpty()) {
            throw new IllegalArgumentException("startUrls is required");
        }
        if (registration.allowPrefixes().isEmpty()) {
            throw new IllegalArgumentException("allowPrefixes is required");
        }
        if (readSourceEntries(trackedSourceDir()).stream()
                .anyMatch(entry -> sourceId.equals(String.valueOf(entry.get("source_id"))))) {
            throw new IllegalArgumentException("연구용 문서가 쓰는 sourceId입니다. 다른 이름으로 등록해 주세요: " + sourceId);
        }
        Path sourceDir = registeredSourceDir();
        try {
            Files.createDirectories(sourceDir);
            Path yamlPath = sourceDir.resolve(sourceId + ".yaml");
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("source_id", sourceId);
            payload.put("product", registration.productName());
            payload.put("start_urls", registration.startUrls());
            payload.put("allow_prefixes", registration.allowPrefixes());
            payload.put("deny_url_patterns", registration.denyUrlPatterns());
            payload.put("request_delay_seconds", registration.requestDelaySeconds());
            payload.put("max_depth", registration.maxDepth());
            payload.put("collection_profile", "general");
            payload.put("max_pages", registration.maxPages());
            if (registration.language() != null) {
                payload.put("language", registration.language());
            }
            payload.put("enabled", registration.enabled());
            payload.put("metadata", Map.of(
                    "provider", "admin",
                    "doc_family", "technical",
                    "collection_format", "html"
            ));
            String yamlBody = new Yaml().dump(payload);
            Files.writeString(yamlPath, yamlBody);
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to persist source config YAML.", exception);
        }
        syncSourcesFromConfig();
    }

    /** 모두 화면에서 등록한 사이트인지 확인한다. 연구용 문서가 하나라도 섞이면 false다. */
    public boolean areRegisteredSites(List<String> sourceIds) {
        Set<String> registered = new HashSet<>();
        for (Map<String, Object> entry : readSourceEntries(registeredSourceDir())) {
            if ("general".equals(entry.get("collection_profile"))) {
                registered.add(String.valueOf(entry.get("source_id")));
            }
        }
        for (Map<String, Object> entry : readSourceEntries(trackedSourceDir())) {
            registered.remove(String.valueOf(entry.get("source_id")));
        }
        return !sourceIds.isEmpty() && registered.containsAll(sourceIds);
    }

    public Path repoRoot() {
        Path current = repoRoot;
        if (current == null) {
            current = ProjectPathResolver.resolveRepoRoot(properties.repoRoot());
            repoRoot = current;
        }
        return current;
    }

    public Path resolveWithinRepo(String configuredPath, String label) {
        return ProjectPathResolver.resolveWithinRepo(repoRoot(), configuredPath, label);
    }

    private Path trackedSourceDir() {
        return resolveWithinRepo(properties.sourceConfigDir(), "source config directory");
    }

    private Path registeredSourceDir() {
        return resolveWithinRepo(properties.registeredSourceDir(), "registered source directory");
    }

    private List<Map<String, Object>> readSourceEntries(Path sourceDir) {
        if (!Files.isDirectory(sourceDir)) {
            return List.of();
        }
        try (var paths = Files.list(sourceDir)) {
            return paths.filter(path -> {
                        String fileName = path.getFileName().toString().toLowerCase();
                        return fileName.endsWith(".yml") || fileName.endsWith(".yaml");
                    })
                    .sorted()
                    .flatMap(path -> readSourceFile(path).stream())
                    .toList();
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to load source config directory: " + sourceDir, exception);
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> readSourceFile(Path path) {
        try (InputStream inputStream = Files.newInputStream(path)) {
            Object payload = new Yaml().load(inputStream);
            Object items = payload instanceof Map<?, ?> map && map.containsKey("sources") ? map.get("sources") : payload;
            List<?> candidates = items instanceof List<?> list ? list : Collections.singletonList(items);
            return candidates.stream()
                    .filter(Map.class::isInstance)
                    .map(item -> (Map<String, Object>) item)
                    .toList();
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to read source config file: " + path, exception);
        } catch (RuntimeException exception) {
            log.warn("Skipping invalid YAML source config file: {} ({})", path, exception.getMessage());
            return List.of();
        }
    }

    private void upsertSourceEntry(Map<String, Object> item) {
        Object sourceIdValue = item.get("source_id");
        Object productValue = item.get("product");
        if (sourceIdValue == null || productValue == null) {
            log.warn("Skipping source config entry due to missing source_id/product: {}", item);
            return;
        }

        String sourceId = String.valueOf(item.get("source_id"));
        String product = String.valueOf(item.get("product"));
        List<String> startUrls = toStringList(item.get("start_urls"));
        List<String> allowPrefixes = toStringList(item.get("allow_prefixes"));
        List<String> denyPatterns = toStringList(item.get("deny_url_patterns"));
        boolean enabled = item.get("enabled") == null || Boolean.parseBoolean(String.valueOf(item.get("enabled")));
        repository.upsertSourceDefinition(
                sourceId,
                "html",
                product,
                sourceId,
                allowPrefixes.isEmpty() ? (startUrls.isEmpty() ? "" : startUrls.getFirst()) : allowPrefixes.getFirst(),
                allowPrefixes,
                denyPatterns,
                null,
                enabled
        );
        String defaultDomainKey = DEFAULT_DOMAIN_BY_SOURCE_ID.get(sourceId);
        if (defaultDomainKey != null) {
            repository.assignConfiguredSourceDomain(sourceId, defaultDomainKey);
        }
    }

    private List<String> toStringList(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<String> normalized = new ArrayList<>();
        for (Object item : list) {
            if (item != null) {
                normalized.add(String.valueOf(item));
            }
        }
        return normalized;
    }
}
