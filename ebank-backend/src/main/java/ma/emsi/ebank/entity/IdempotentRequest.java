package ma.emsi.ebank.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Entité pour stocker les clés d'idempotence.
 * Permet d'éviter de traiter deux fois la même requête en cas de "retry" réseau.
 */
@Entity
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class IdempotentRequest {
    @Id
    private String idempotencyKey;

    @Column(nullable = false)
    private String responseBody;

    @Column(nullable = false)
    private int statusCode;

    @Column(nullable = false)
    private LocalDateTime expiresAt;
}
