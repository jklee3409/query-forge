package io.queryforge.backend.admin.corpus.source.service;

import io.queryforge.backend.admin.corpus.source.dto.CorpusSourceDtos;
import io.queryforge.backend.admin.corpus.source.repository.CorpusSourceRepository;
import io.queryforge.backend.admin.domain.identity.service.DomainIdentityService;
import io.queryforge.backend.admin.domain.source.dto.DomainSourceDtos;
import io.queryforge.backend.admin.domain.source.service.DomainSourceService;
import io.queryforge.backend.admin.pipeline.source.dto.SourceRegistration;
import io.queryforge.backend.admin.pipeline.source.service.SourceCatalogService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CorpusSourceService {

    private static final int MAX_PAGES = 300;
    private static final double MIN_REQUEST_DELAY_SECONDS = 0.5;
    private static final double DEFAULT_REQUEST_DELAY_SECONDS = 1.0;
    // 수집기는 경로에 이 글자가 들어 있으면 받지 않는다. 물음표와 # 뒤는 수집기가 떼어 낸다.
    private static final List<String> DEFAULT_DENY_PATTERNS = List.of("/_print/", "/search.html", "/404.html");
    private static final Set<String> GENERIC_PATH_SEGMENTS = Set.of(
            "reference", "docs", "doc", "documentation", "en", "ko", "latest", "stable", "current");

    private final CorpusSourceRepository repository;
    private final SourceCatalogService sourceCatalogService;
    private final DomainSourceService domainSourceService;
    private final DomainIdentityService domainIdentityService;
    private final SourceAddressPolicy addressPolicy;

    @Transactional
    public List<CorpusSourceDtos.SourceSummary> listSources() {
        return listSources(null);
    }

    @Transactional
    public List<CorpusSourceDtos.SourceSummary> listSources(UUID domainId) {
        sourceCatalogService.syncSourcesFromConfig();
        return repository.findSources(domainId);
    }

    @Transactional
    public CorpusSourceDtos.SourceSummary updateSourceEnabled(String sourceId, boolean enabled) {
        repository.updateSourceEnabled(sourceId, enabled);
        return repository.findSources().stream()
                .filter(source -> source.sourceId().equals(sourceId))
                .findFirst()
                .orElseThrow();
    }

    @Transactional
    public CorpusSourceDtos.SourceSummary upsertSource(CorpusSourceDtos.SourceUpsertRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("source upsert request is required");
        }
        String sourceId = requireTrimmed(request.sourceId(), "sourceId");
        String productName = requireTrimmed(request.productName(), "productName");
        requireCollectionPermitted(request.collectionPermitted());
        List<String> startUrls = normalizeDistinctNonBlank(request.startUrls()).stream()
                .map(url -> addressPolicy.requirePublicAddress(url, "startUrls").toString())
                .toList();

        return register(SourceRegistration.builder()
                .sourceId(sourceId)
                .productName(productName)
                .startUrls(startUrls)
                .allowPrefixes(allowPrefixes(request.allowPrefixes()))
                .denyUrlPatterns(denyPatterns(request.denyUrlPatterns()))
                .enabled(request.enabled() == null || request.enabled())
                .requestDelaySeconds(requestDelay(request.requestDelaySeconds()))
                .maxDepth(maxDepth(request.maxDepth()))
                .maxPages(maxPages(request.maxPages())), request.domainId());
    }

    @Transactional
    public CorpusSourceDtos.SourceSummary autoRegisterSource(CorpusSourceDtos.SourceAutoRegisterRequest request) {
        if (request == null || request.url() == null || request.url().isBlank()) {
            throw new IllegalArgumentException("url is required");
        }
        requireCollectionPermitted(request.collectionPermitted());
        URI uri = addressPolicy.requirePublicAddress(request.url(), "url");
        String sourceId = request.sourceId() == null || request.sourceId().isBlank()
                ? inferSourceId(uri)
                : request.sourceId().trim();
        String productName = request.productName() == null || request.productName().isBlank()
                ? inferProductName(uri)
                : request.productName().trim();
        List<String> allowPrefixes = request.allowPrefixes() == null || request.allowPrefixes().isEmpty()
                ? List.of(inferAllowPrefix(uri))
                : allowPrefixes(request.allowPrefixes());
        LinkedHashSet<String> denyPatterns = new LinkedHashSet<>(DEFAULT_DENY_PATTERNS);
        denyPatterns.addAll(denyPatterns(request.denyUrlPatterns()));

        return register(SourceRegistration.builder()
                .sourceId(sourceId)
                .productName(productName)
                .startUrls(List.of(uri.toString()))
                .allowPrefixes(allowPrefixes)
                .denyUrlPatterns(List.copyOf(denyPatterns))
                .enabled(request.enabled() == null || request.enabled())
                .requestDelaySeconds(requestDelay(request.requestDelaySeconds()))
                .maxDepth(maxDepth(request.maxDepth()))
                .maxPages(maxPages(request.maxPages())), request.domainId());
    }

    private CorpusSourceDtos.SourceSummary register(SourceRegistration.SourceRegistrationBuilder builder, UUID domainId) {
        SourceRegistration registration = builder.language(documentLanguage(domainId)).build();
        for (String startUrl : registration.startUrls()) {
            if (registration.allowPrefixes().stream()
                    .noneMatch(prefix -> startUrl.startsWith(prefix) || (startUrl + "/").equals(prefix))) {
                throw new IllegalArgumentException("시작 주소가 허용 범위(allowPrefixes) 밖에 있습니다: " + startUrl);
            }
        }
        for (String prefix : registration.allowPrefixes()) {
            String site = URI.create(prefix).resolve("/").toString();
            if (registration.startUrls().stream().noneMatch(startUrl -> (startUrl + "/").startsWith(site))) {
                throw new IllegalArgumentException("허용 범위(allowPrefixes)는 시작 주소와 같은 사이트여야 합니다: " + prefix);
            }
        }
        sourceCatalogService.registerSource(registration);
        attachSourceToDomainIfRequested(domainId, registration.sourceId());
        return repository.findSourceById(registration.sourceId());
    }

    private String documentLanguage(UUID domainId) {
        if (domainId == null) {
            return null;
        }
        String language = domainIdentityService.resolveDomain(domainId.toString()).sourceLanguage();
        if (language == null || language.isBlank()) {
            return null;
        }
        if (!DomainIdentityService.SUPPORTED_LANGUAGES.contains(language)) {
            throw new IllegalArgumentException("영어(en)와 한국어(ko) 문서만 등록할 수 있습니다: " + language);
        }
        return language;
    }

    private void requireCollectionPermitted(Boolean permitted) {
        if (!Boolean.TRUE.equals(permitted)) {
            throw new IllegalArgumentException("문서의 사용 조건이 수집을 허용하는지 확인한 뒤 collectionPermitted를 true로 보내 주세요.");
        }
    }

    private List<String> allowPrefixes(List<String> values) {
        return normalizeDistinctNonBlank(values).stream()
                .map(value -> addressPolicy.requirePublicAddress(value, "allowPrefixes").toString())
                .map(prefix -> prefix.endsWith("/") ? prefix : prefix + "/")
                .toList();
    }

    private List<String> denyPatterns(List<String> values) {
        List<String> patterns = normalizeDistinctNonBlank(values);
        for (String pattern : patterns) {
            if (!pattern.startsWith("/") || pattern.length() < 2 || pattern.matches(".*[*?#\\\\].*")) {
                throw new IllegalArgumentException(
                        "제외 경로는 정규식이 아니라 /ko/처럼 /로 시작하는 경로 일부로 적어 주세요: " + pattern);
            }
        }
        return patterns;
    }

    private double requestDelay(Double seconds) {
        if (seconds == null) {
            return DEFAULT_REQUEST_DELAY_SECONDS;
        }
        if (!(seconds >= MIN_REQUEST_DELAY_SECONDS)) {
            throw new IllegalArgumentException("요청 간격은 " + MIN_REQUEST_DELAY_SECONDS + "초 이상이어야 합니다.");
        }
        return Math.min(15.0, seconds);
    }

    private int maxDepth(Integer value) {
        return value == null ? 4 : Math.max(1, Math.min(20, value));
    }

    private int maxPages(Integer value) {
        if (value == null) {
            return MAX_PAGES;
        }
        if (value < 1 || value > MAX_PAGES) {
            throw new IllegalArgumentException("maxPages는 1~" + MAX_PAGES + "이어야 합니다.");
        }
        return value;
    }

    private void attachSourceToDomainIfRequested(UUID domainId, String sourceId) {
        if (domainId == null) {
            return;
        }
        domainSourceService.attachSource(
                domainId.toString(),
                new DomainSourceDtos.DomainSourceAttachRequest(sourceId, "primary", true)
        );
    }

    private String inferSourceId(URI uri) {
        String hostPart = uri.getHost().toLowerCase(Locale.ROOT).replace(".", "-");
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        String[] segments = path.split("/");
        List<String> picks = new ArrayList<>();
        for (String segment : segments) {
            if (segment == null || segment.isBlank()) {
                continue;
            }
            if (segment.endsWith(".html")) {
                continue;
            }
            picks.add(segment.replaceAll("[^a-z0-9-]", "-"));
            if (picks.size() == 2) {
                break;
            }
        }
        String tail = picks.isEmpty() ? "docs" : String.join("-", picks);
        return (hostPart + "-" + tail).replaceAll("-{2,}", "-");
    }

    private String inferProductName(URI uri) {
        String path = uri.getPath() == null ? "" : uri.getPath();
        String[] segments = path.split("/");
        for (String segment : segments) {
            if (segment == null || segment.isBlank()) {
                continue;
            }
            if (GENERIC_PATH_SEGMENTS.contains(segment.toLowerCase(Locale.ROOT)) || segment.endsWith(".html")) {
                continue;
            }
            return segment;
        }
        return uri.getHost();
    }

    private String inferAllowPrefix(URI uri) {
        String path = uri.getPath() == null ? "/" : uri.getPath();
        int referenceIndex = path.indexOf("/reference/");
        String normalizedPath;
        if (referenceIndex >= 0) {
            normalizedPath = path.substring(0, referenceIndex + "/reference/".length());
        } else {
            int lastSlash = path.lastIndexOf('/');
            if (lastSlash == 0 && path.length() > 1 && !path.contains(".")) {
                // https://example.com/docs 는 사이트 전체가 아니라 /docs/ 아래를 뜻한다.
                normalizedPath = path + "/";
            } else {
                normalizedPath = lastSlash <= 0 ? "/" : path.substring(0, lastSlash + 1);
            }
        }
        String port = uri.getPort() < 0 ? "" : ":" + uri.getPort();
        return uri.getScheme() + "://" + uri.getHost() + port + normalizedPath;
    }

    private String requireTrimmed(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value.trim();
    }

    private List<String> normalizeDistinctNonBlank(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> dedup = new LinkedHashSet<>();
        for (String value : values) {
            if (value == null) {
                continue;
            }
            String trimmed = value.trim();
            if (!trimmed.isBlank()) {
                dedup.add(trimmed);
            }
        }
        return List.copyOf(dedup);
    }
}
