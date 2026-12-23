package ma.emsi.ebank.service;

import lombok.RequiredArgsConstructor;
import ma.emsi.ebank.entity.AuditLog;
import ma.emsi.ebank.repository.AuditLogRepository;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
public class AuditService {

    private final AuditLogRepository auditLogRepository;

    /**
     * Enregistre un log d'audit.
     * Utilise MANDATORY pour s'assurer qu'il s'exécute dans la même transaction 
     * que l'opération métier (si la transaction métier échoue, le log d'audit 
     * est aussi annulé par défaut, sauf si on gère spécifiquement les échecs).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void log(String action, String target, String outcome, String details) {
        String actor = "SYSTEM";
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated()) {
            actor = auth.getName();
        }

        AuditLog auditLog = AuditLog.builder()
                .actor(actor)
                .action(action)
                .target(target)
                .timestamp(LocalDateTime.now())
                .outcome(outcome)
                .details(details)
                .build();

        auditLogRepository.save(auditLog);
    }
}
