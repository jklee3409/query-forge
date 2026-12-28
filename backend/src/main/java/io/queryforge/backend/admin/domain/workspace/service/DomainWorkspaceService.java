package io.queryforge.backend.admin.domain.workspace.service;

import io.queryforge.backend.admin.domain.identity.dto.DomainIdentityDtos;
import io.queryforge.backend.admin.domain.identity.service.DomainIdentityService;
import io.queryforge.backend.admin.domain.policy.repository.DomainMethodPolicyRepository;
import io.queryforge.backend.admin.domain.source.dto.DomainSourceDtos;
import io.queryforge.backend.admin.domain.source.service.DomainSourceService;
import io.queryforge.backend.admin.domain.workspace.dto.DomainDetail;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class DomainWorkspaceService {

    // 문서 언어별 생성 방식과 그 방식이 만드는 질문의 언어. 영어 문서는 A-E, 한국어 문서는 F와 G를 쓴다.
    private static final Map<String, Map<String, String>> QUERY_LANGUAGE_BY_METHOD = Map.of(
            "en", Map.of("A", "ko", "B", "ko", "C", "ko", "D", "ko", "E", "en"),
            "ko", Map.of("F", "en", "G", "ko")
    );

    private final DomainIdentityService identityService;
    private final DomainSourceService sourceService;
    private final DomainMethodPolicyRepository policyRepository;

    public List<DomainIdentityDtos.DomainSummary> listDomains() {
        return identityService.listDomains();
    }

    public DomainDetail getDomain(String domainRef) {
        DomainIdentityDtos.DomainSummary domain = identityService.resolveDomain(domainRef);
        return new DomainDetail(
                domain,
                sourceService.findSources(domain.domainId()),
                policyRepository.findMethodPolicies(domain.domainId())
        );
    }

    @Transactional
    public DomainDetail createDomain(DomainIdentityDtos.DomainCreateRequest request) {
        DomainIdentityDtos.DomainSummary domain =
                identityService.resolveDomain(identityService.createDomain(request).toString());
        if (domain.sourceLanguage() != null) {
            policyRepository.registerMethods(
                    domain.domainId(),
                    QUERY_LANGUAGE_BY_METHOD.getOrDefault(domain.sourceLanguage(), Map.of())
            );
        }
        return getDomain(domain.domainId().toString());
    }

    @Transactional
    public DomainDetail updateDomain(String domainRef, DomainIdentityDtos.DomainUpdateRequest request) {
        return getDomain(identityService.updateDomain(domainRef, request).toString());
    }

    @Transactional
    public DomainDetail attachSource(String domainRef, DomainSourceDtos.DomainSourceAttachRequest request) {
        return getDomain(sourceService.attachSource(domainRef, request).toString());
    }

    @Transactional
    public DomainDetail detachSource(String domainRef, String sourceId) {
        return getDomain(sourceService.detachSource(domainRef, sourceId).toString());
    }
}
