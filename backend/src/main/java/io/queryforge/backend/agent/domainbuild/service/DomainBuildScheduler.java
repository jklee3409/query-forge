package io.queryforge.backend.agent.domainbuild.service;

import io.queryforge.backend.agent.domainbuild.repository.DomainBuildRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

import java.util.UUID;

/** Moves the builds on. Their state is in the database, so they continue after a restart. */
@Slf4j
@Component
@RequiredArgsConstructor
public class DomainBuildScheduler {

    private final DomainBuildRepository repository;
    private final DomainBuildRunner runner;

    @Scheduled(fixedDelayString = "${query-forge.build.poll-interval}", initialDelayString = "${query-forge.build.poll-interval}")
    public void advanceBuilds() {
        try {
            for (UUID buildId : repository.findActiveBuildIds()) {
                runner.advance(buildId);
            }
        } catch (DataAccessException | TransactionException exception) {
            // The next turn tries again.
            log.warn("Builds could not be checked: {}", exception.toString());
        }
    }
}
