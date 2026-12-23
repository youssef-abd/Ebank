package ma.emsi.ebank.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Entity
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AuditLog {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // L'acteur : username ou rôle
    @Column(nullable = false, updatable = false)
    private String actor;

    // L'action effectuée (TRANSFER, ACCOUNT_CREATION, etc.)
    @Column(nullable = false, updatable = false)
    private String action;

    // La cible (RIB du compte ou ID client)
    @Column(updatable = false)
    private String target;

    @Column(nullable = false, updatable = false)
    private LocalDateTime timestamp;

    // SUCCESS ou FAILURE
    @Column(nullable = false, updatable = false)
    private String outcome;
    
    // Détails optionnels (message d'erreur par exemple)
    @Column(length = 500, updatable = false)
    private String details;
}
