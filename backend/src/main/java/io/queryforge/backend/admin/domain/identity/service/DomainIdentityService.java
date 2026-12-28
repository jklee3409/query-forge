package io.queryforge.backend.admin.domain.identity.service;

import io.queryforge.backend.admin.domain.identity.dto.DomainIdentityDtos;
import io.queryforge.backend.admin.domain.identity.repository.DomainIdentityRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class DomainIdentityService {

    /** 합성 질의 생성 방식이 있는 언어. 문서와 질문 언어 모두 이 안에서 고른다. */
    public static final Set<String> SUPPORTED_LANGUAGES = Set.of("en", "ko");

    private static final Pattern DOMAIN_KEY_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9-]{1,62}$");
    private final DomainIdentityRepository repository;

    public List<DomainIdentityDtos.DomainSummary> listDomains() {
        return repository.findDomains();
    }

    @Transactional
    public UUID createDomain(DomainIdentityDtos.DomainCreateRequest request) {
        validateCreateRequest(request);
        return repository.createDomain(new DomainIdentityDtos.DomainCreateRequest(
                normalizeDomainKey(request.domainKey()),
                request.displayName().trim(),
                request.description(),
                normalizeLanguage(request.primaryLanguage()),
                normalizeLanguage(request.sourceLanguage()),
                request.metadata(),
                request.createdBy()
        ));
    }

    @Transactional
    public UUID updateDomain(String domainRef, DomainIdentityDtos.DomainUpdateRequest request) {
        DomainIdentityDtos.DomainSummary domain = resolveDomain(domainRef);
        validateStatus(request.status());
        repository.updateDomain(domain.domainId(), request);
        return domain.domainId();
    }

    public DomainIdentityDtos.DomainSummary resolveDomain(String domainRef) {
        if (domainRef == null || domainRef.isBlank()) {
            throw new IllegalArgumentException("domain reference is required");
        }
        return repository.findDomain(domainRef.trim())
                .orElseThrow(() -> new IllegalArgumentException("domain not found: " + domainRef));
    }

    private void validateCreateRequest(DomainIdentityDtos.DomainCreateRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("request body is required");
        }
        String domainKey = normalizeDomainKey(request.domainKey());
        if (!DOMAIN_KEY_PATTERN.matcher(domainKey).matches()) {
            throw new IllegalArgumentException("domainKey must be lowercase kebab-case and 2-63 characters");
        }
        if (request.displayName() == null || request.displayName().isBlank()) {
            throw new IllegalArgumentException("displayName is required");
        }
        requireSupportedLanguage("primaryLanguage", request.primaryLanguage());
        requireSupportedLanguage("sourceLanguage", request.sourceLanguage());
    }

    private void requireSupportedLanguage(String field, String language) {
        String normalized = normalizeLanguage(language);
        if (normalized != null && !SUPPORTED_LANGUAGES.contains(normalized)) {
            throw new IllegalArgumentException(field + "는 en 또는 ko여야 합니다: " + language);
        }
    }

    private String normalizeDomainKey(String domainKey) {
        if (domainKey == null) {
            return "";
        }
        return domainKey.trim().toLowerCase(Locale.ROOT);
    }

    private String normalizeLanguage(String language) {
        if (language == null || language.isBlank()) {
            return null;
        }
        return language.trim().toLowerCase(Locale.ROOT);
    }

    private void validateStatus(String status) {
        if (status == null || status.isBlank()) {
            return;
        }
        if (!"active".equals(status) && !"archived".equals(status)) {
            throw new IllegalArgumentException("status must be active or archived");
        }
    }
}
