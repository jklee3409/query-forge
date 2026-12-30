package io.queryforge.backend.agent.domainbuild.service;

import io.queryforge.backend.admin.corpus.source.dto.CorpusSourceDtos.SourceAutoRegisterRequest;
import io.queryforge.backend.admin.corpus.source.service.CorpusSourceService;
import io.queryforge.backend.admin.domain.identity.dto.DomainIdentityDtos.DomainCreateRequest;
import io.queryforge.backend.admin.domain.identity.dto.DomainIdentityDtos.DomainSummary;
import io.queryforge.backend.admin.domain.workspace.service.DomainWorkspaceService;
import io.queryforge.backend.agent.analysis.exception.AnalysisException;
import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.SiteRegistration;
import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.SiteView;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;

import static io.queryforge.backend.agent.analysis.exception.AnalysisException.Code.CONFLICT;
import static io.queryforge.backend.agent.analysis.exception.AnalysisException.Code.INVALID_ARGUMENT;

/** Creates a domain and its document site together. It never changes a domain or a site that exists. */
@Service
@RequiredArgsConstructor
public class DocumentSiteRegistrationService {

    private final DomainWorkspaceService workspaceService;
    private final CorpusSourceService sourceService;

    @Transactional
    public SiteView register(SiteRegistration site, String createdBy) {
        try {
            String domainKey = site.domainKey() == null ? "" : site.domainKey().trim().toLowerCase(Locale.ROOT);
            boolean used = workspaceService.listDomains().stream().anyMatch(domain -> domain.domainKey().equals(domainKey))
                    || sourceService.listSources().stream().anyMatch(source -> source.sourceId().equals(domainKey));
            if (used) {
                throw new AnalysisException(CONFLICT, "이미 쓰는 이름입니다. 다른 domainKey를 쓰세요: " + domainKey);
            }
            DomainSummary domain = workspaceService.createDomain(new DomainCreateRequest(
                    domainKey, site.displayName(), null, "ko", "en", null, createdBy)).domain();
            sourceService.autoRegisterSource(new SourceAutoRegisterRequest(
                    site.url(), domain.domainKey(), domain.displayName(), true, null, null, domain.domainId(),
                    site.allowPrefixes(), null, site.maxPages(), site.collectionPermitted()));
            return new SiteView(domain.domainId(), domain.domainKey(), domain.displayName(), site.url());
        } catch (IllegalArgumentException exception) {
            throw new AnalysisException(INVALID_ARGUMENT, exception.getMessage());
        }
    }
}
