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
 *
 * La clé stockée est préfixée par l'utilisateur ("alice:3f2a...") : la même clé envoyée
 * par deux clients différents correspond à deux virements distincts.
 * requestHash est une empreinte SHA-256 du virement : réutiliser une clé pour un autre
 * virement (autre montant, autre destinataire) est refusé au lieu de renvoyer l'ancienne réponse.
 */
@Entity
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class IdempotentRequest {
    @Id
    private String idempotencyKey;

    @Column(length = 64)
    private String requestHash;

    @Column(nullable = false)
    private String responseBody;

    @Column(nullable = false)
    private int statusCode;

    @Column(nullable = false)
    private LocalDateTime expiresAt;
}
