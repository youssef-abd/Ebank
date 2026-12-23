package ma.emsi.ebank.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import ma.emsi.ebank.dto.DashboardResponse;
import ma.emsi.ebank.dto.OperationResponse;
import ma.emsi.ebank.dto.VirementRequest;
import ma.emsi.ebank.entity.*;
import ma.emsi.ebank.repository.ClientRepository;
import ma.emsi.ebank.repository.CompteBancaireRepository;
import ma.emsi.ebank.repository.IdempotentRequestRepository;
import ma.emsi.ebank.repository.OperationRepository;
import org.modelmapper.ModelMapper;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import ma.emsi.ebank.exception.AccountAccessDeniedException;
import ma.emsi.ebank.exception.IdempotencyConflictException;
import ma.emsi.ebank.exception.ResourceNotFoundException;
import ma.emsi.ebank.exception.TransferRejectedException;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class OperationService {
    
    private final CompteBancaireRepository compteRepository;
    private final OperationRepository operationRepository;
    private final ClientRepository clientRepository;
    private final IdempotentRequestRepository idempotencyRepository;
    private final AuditService auditService;
    private final ModelMapper modelMapper;
    
    static final String VIREMENT_OK = "Virement effectué avec succès";
    private static final int IDEMPOTENCY_KEY_MAX_LENGTH = 100;

    /**
     * Effectue un virement avec support d'idempotence (header Idempotency-Key).
     * Si la connexion du client saute après l'envoi mais avant la réponse, il renvoie
     * la même clé : le virement n'est exécuté qu'une fois et la réponse est rejouée.
     *
     * La clé est réservée AVANT de toucher aux soldes, dans la même transaction.
     * Une requête concurrente avec la même clé bloque sur la clé primaire jusqu'au commit,
     * puis échoue sur un doublon (DataIntegrityViolationException, rattrapée par le
     * contrôleur qui rejoue la réponse) au lieu de débiter une seconde fois.
     * Si le virement échoue, le rollback efface aussi la réservation : la clé reste utilisable.
     */
    @Transactional(rollbackFor = Exception.class)
    public String effectuerVirementIdempotent(VirementRequest request, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            effectuerVirement(request);
            return VIREMENT_OK;
        }
        if (idempotencyKey.length() > IDEMPOTENCY_KEY_MAX_LENGTH) {
            throw new TransferRejectedException("Clé d'idempotence trop longue");
        }

        String storageKey = storageKey(idempotencyKey);
        String fingerprint = fingerprint(request);

        var existing = idempotencyRepository.findById(storageKey);
        if (existing.isPresent()) {
            IdempotentRequest saved = existing.get();
            if (saved.getExpiresAt().isAfter(LocalDateTime.now())) {
                log.info("Clé d'idempotence déjà traitée : réponse rejouée");
                return replay(saved, fingerprint);
            }
            // Clé expirée (plus de 24 h) : on la libère avant de la réutiliser
            idempotencyRepository.delete(saved);
            idempotencyRepository.flush();
        }

        idempotencyRepository.saveAndFlush(IdempotentRequest.builder()
                .idempotencyKey(storageKey)
                .requestHash(fingerprint)
                .responseBody(VIREMENT_OK)
                .statusCode(200)
                .expiresAt(LocalDateTime.now().plusDays(1))
                .build());

        effectuerVirement(request);
        return VIREMENT_OK;
    }

    /**
     * Relit la réponse mémorisée pour une clé, après un conflit de clé primaire causé
     * par une requête concurrente portant la même clé. Vide si la clé n'existe pas
     * (le conflit avait alors une autre cause).
     */
    @Transactional(readOnly = true)
    public Optional<String> rejouerReponse(VirementRequest request, String idempotencyKey) {
        return idempotencyRepository.findById(storageKey(idempotencyKey))
                .map(saved -> replay(saved, fingerprint(request)));
    }

    @Transactional(rollbackFor = Exception.class)
    public void effectuerVirement(VirementRequest request) {
        try {
            if (request.getRibSource().equals(request.getRibDestinataire())) {
                throw new TransferRejectedException("Le compte source et le compte destinataire doivent être différents");
            }

            // Verrouillage pessimiste (SELECT ... FOR UPDATE) des deux comptes, toujours dans
            // le même ordre (RIB croissant) quel que soit le sens du virement.
            // Sans cet ordre fixe, A->B et B->A simultanés peuvent chacun tenir un verrou
            // et attendre l'autre : interblocage (deadlock).
            boolean sourceFirst = request.getRibSource().compareTo(request.getRibDestinataire()) < 0;
            CompteBancaire premier = lockAccount(sourceFirst ? request.getRibSource() : request.getRibDestinataire(), sourceFirst);
            CompteBancaire second = lockAccount(sourceFirst ? request.getRibDestinataire() : request.getRibSource(), !sourceFirst);
            CompteBancaire compteSource = sourceFirst ? premier : second;
            CompteBancaire compteDestinataire = sourceFirst ? second : premier;

            // Seul le titulaire du compte source peut en débiter l'argent
            verifierTitulaire(compteSource);

            // RG_11: Vérifier que le compte n'est pas bloqué ou clôturé
            if (compteSource.getStatut() != StatutCompte.OUVERT) {
                throw new TransferRejectedException("Le compte est " + compteSource.getStatut().name().toLowerCase());
            }

            // RG_12: Vérifier que le solde est suffisant (lu sous verrou, donc à jour)
            if (compteSource.getSolde().compareTo(request.getMontant()) < 0) {
                throw new TransferRejectedException("Solde insuffisant");
            }

            // Vérifier que le compte destinataire est ouvert
            if (compteDestinataire.getStatut() != StatutCompte.OUVERT) {
                throw new TransferRejectedException("Le compte destinataire n'est pas actif");
            }

            LocalDateTime dateOperation = LocalDateTime.now();
            
            // Mise à jour des soldes sous protection des verrous DB
            compteSource.setSolde(compteSource.getSolde().subtract(request.getMontant()));
            compteSource.setDateDerniereOperation(dateOperation);
            
            compteDestinataire.setSolde(compteDestinataire.getSolde().add(request.getMontant()));
            compteDestinataire.setDateDerniereOperation(dateOperation);
            
            // RG_15: Préparation de la traçabilité
            Operation operationDebit = new Operation();
            operationDebit.setIntitule("Virement vers " + request.getRibDestinataire());
            operationDebit.setType(TypeOperation.DEBIT);
            operationDebit.setMontant(request.getMontant());
            operationDebit.setDateOperation(dateOperation);
            operationDebit.setMotif(request.getMotif());
            operationDebit.setRibDestinataire(request.getRibDestinataire());
            operationDebit.setCompte(compteSource);
            
            Operation operationCredit = new Operation();
            operationCredit.setIntitule("Virement en votre faveur de " + request.getRibSource());
            operationCredit.setType(TypeOperation.CREDIT);
            operationCredit.setMontant(request.getMontant());
            operationCredit.setDateOperation(dateOperation);
            operationCredit.setMotif(request.getMotif());
            operationCredit.setRibDestinataire(request.getRibSource());
            operationCredit.setCompte(compteDestinataire);
            
            // Application atomique des changements en base de données
            compteRepository.save(compteSource);
            compteRepository.save(compteDestinataire);
            operationRepository.save(operationDebit);
            operationRepository.save(operationCredit);
            
            // Audit: Tracement du virement réussi
            auditService.log("TRANSFER", request.getRibSource(), "SUCCESS", 
                    "Amount: " + request.getMontant() + " MAD to " + request.getRibDestinataire());
            
            log.info("Virement effectué: {} -> {}, Montant: {}", 
                    request.getRibSource(), request.getRibDestinataire(), request.getMontant());
        } catch (Exception e) {
            // Le log d'audit n'est pas persisté ici car la transaction globale (effectuerVirement) 
            // fait un rollback en cas d'exception.
            throw e;
        }
    }
    
    private CompteBancaire lockAccount(String rib, boolean isSource) {
        return compteRepository.findByRibWithLock(rib)
                .orElseThrow(() -> new ResourceNotFoundException(
                        isSource ? "Compte source non trouvé" : "Compte destinataire non trouvé"));
    }

    private void verifierTitulaire(CompteBancaire compte) {
        if (!compte.getClient().getUser().getUsername().equals(currentUsername())) {
            throw new AccountAccessDeniedException("Vous n'avez pas accès à ce compte");
        }
    }

    private String currentUsername() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new AccountAccessDeniedException("Utilisateur non authentifié");
        }
        return authentication.getName();
    }

    private String storageKey(String idempotencyKey) {
        return currentUsername() + ":" + idempotencyKey;
    }

    private String replay(IdempotentRequest saved, String fingerprint) {
        if (!fingerprint.equals(saved.getRequestHash())) {
            throw new IdempotencyConflictException("Cette clé d'idempotence a déjà servi pour un autre virement");
        }
        return saved.getResponseBody();
    }

    /** Empreinte SHA-256 du virement (comptes, montant, motif) pour reconnaître un vrai renvoi. */
    private static String fingerprint(VirementRequest request) {
        String canonical = String.join("|",
                request.getRibSource(),
                request.getRibDestinataire(),
                request.getMontant().stripTrailingZeros().toPlainString(),
                Objects.toString(request.getMotif(), ""));
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponible", e);
        }
    }

    public DashboardResponse getDashboard(String rib, int page, int size) {
        CompteBancaire compte = compteRepository.findByRib(rib)
                .orElseThrow(() -> new ResourceNotFoundException("Compte non trouvé"));

        // Vérifier que l'utilisateur connecté est le propriétaire du compte
        verifierTitulaire(compte);

        Pageable pageable = PageRequest.of(page, size);
        Page<Operation> operationsPage = operationRepository.findByCompteIdOrderByDateOperationDesc(
                compte.getId(), pageable);
        
        List<OperationResponse> operations = operationsPage.getContent().stream()
                .map(op -> modelMapper.map(op, OperationResponse.class))
                .collect(Collectors.toList());
        
        DashboardResponse response = new DashboardResponse();
        response.setRib(compte.getRib());
        response.setSolde(compte.getSolde());
        response.setDateDerniereOperation(compte.getDateDerniereOperation());
        response.setDernieresOperations(operations);
        response.setTotalOperations((int) operationsPage.getTotalElements());
        response.setCurrentPage(page);
        response.setTotalPages(operationsPage.getTotalPages());
        
        return response;
    }
    
    public DashboardResponse getDashboardForCurrentUser(int page, int size) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        String username = authentication.getName();
        
        Client client = clientRepository.findByUserId(
                ((User) authentication.getPrincipal()).getId())
                .orElseThrow(() -> new RuntimeException("Client non trouvé"));
        
        // Récupérer le compte le plus récemment mouvementé
        List<CompteBancaire> comptes = compteRepository.findByClientIdOrderByDateDerniereOperationDesc(client.getId());
        
        if (comptes.isEmpty()) {
            throw new RuntimeException("Aucun compte trouvé");
        }
        
        CompteBancaire compte = comptes.get(0);
        
        return getDashboard(compte.getRib(), page, size);
    }
    
    @Transactional(readOnly = true)
    public List<OperationResponse> getTop10Operations(String rib) {
        CompteBancaire compte = compteRepository.findByRib(rib)
                .orElseThrow(() -> new ResourceNotFoundException("Compte non trouvé"));

        // Seul le titulaire peut consulter l'historique de son compte
        verifierTitulaire(compte);

        return operationRepository.findTop10ByCompteIdOrderByDateOperationDesc(compte.getId())
                .stream()
                .map(op -> modelMapper.map(op, OperationResponse.class))
                .collect(Collectors.toList());
    }
}
