package ma.emsi.ebank.controller;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import ma.emsi.ebank.dto.VirementRequest;
import ma.emsi.ebank.service.OperationService;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/virement")
@RequiredArgsConstructor
@CrossOrigin(origins = {"http://localhost:3000", "http://localhost:5173"})
public class VirementController {
    
    private final OperationService operationService;
    
    @PostMapping
    @PreAuthorize("hasRole('CLIENT')")
    public ResponseEntity<String> effectuerVirement(
            @Valid @RequestBody VirementRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        
        try {
            return ResponseEntity.ok(operationService.effectuerVirementIdempotent(request, idempotencyKey));
        } catch (DataIntegrityViolationException e) {
            // Une requête concurrente avec la même clé vient d'être validée :
            // on renvoie sa réponse au lieu d'exécuter le virement une seconde fois.
            if (idempotencyKey == null || idempotencyKey.isBlank()) {
                throw e;
            }
            return ResponseEntity.ok(operationService.rejouerReponse(request, idempotencyKey).orElseThrow(() -> e));
        }
    }
}
