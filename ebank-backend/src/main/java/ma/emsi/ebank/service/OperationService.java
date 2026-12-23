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

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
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
    
    /**
     * Effectue un virement entre deux comptes bancaires avec support d'idempotence.
     * Si une idempotencyKey est fournie, on vérifie si elle a déjà été traitée.
     * Cela évite de débiter deux fois le client si sa connexion saute après l'envoi
     * de la requête mais avant la réception de la réponse.
     */
    @Transactional(rollbackFor = Exception.class)
    public String effectuerVirementIdempotent(VirementRequest request, String idempotencyKey) {
        // Design: Idempotence Strategy
        // 1. Si pas de clé, on traite normalement (non-idempotent)
        // 2. Si clé présente, on vérifie en DB
        // 3. Si trouvée, on retourne la réponse mémorisée
        // 4. Si nouvelle, on exécute et on mémorise le succès
        
        if (idempotencyKey != null) {
            var existing = idempotencyRepository.findById(idempotencyKey);
            if (existing.isPresent()) {
                log.info("Clé d'idempotence détectée: {}. Retour de la réponse mémorisée.", idempotencyKey);
                return existing.get().getResponseBody();
            }
        }

        // Exécution du virement (logique existante encapsulée)
        effectuerVirement(request);

        String successMessage = "Virement effectué avec succès";

        // Mémorisation de la clé pour 24 heures
        if (idempotencyKey != null) {
            IdempotentRequest ir = IdempotentRequest.builder()
                    .idempotencyKey(idempotencyKey)
                    .responseBody(successMessage)
                    .statusCode(200)
                    .expiresAt(LocalDateTime.now().plusDays(1))
                    .build();
            idempotencyRepository.save(ir);
        }

        return successMessage;
    }

    @Transactional(rollbackFor = Exception.class)
    public void effectuerVirement(VirementRequest request) {
        try {
            // Utilisation du verrouillage pessimiste (PESSIMISTIC_WRITE)
            // Cela garantit que si deux virements concurrents touchent le même compte,
            // ils seront traités l'un après l'autre, évitant les "lost updates" ou
            // les dépassements de solde non détectés.
            
            // Récupérer le compte source avec verrou
            CompteBancaire compteSource = compteRepository.findByRibWithLock(request.getRibSource())
                    .orElseThrow(() -> new RuntimeException("Compte source non trouvé"));
            
            // RG_11: Vérifier que le compte n'est pas bloqué ou clôturé
            if (compteSource.getStatut() != StatutCompte.OUVERT) {
                throw new RuntimeException("Le compte est " + compteSource.getStatut().name().toLowerCase());
            }
            
            // RG_12: Vérifier que le solde est suffisant
            if (compteSource.getSolde().compareTo(request.getMontant()) < 0) {
                throw new RuntimeException("Solde insuffisant");
            }
            
            // Récupérer le compte destinataire avec verrou
            CompteBancaire compteDestinataire = compteRepository.findByRibWithLock(request.getRibDestinataire())
                    .orElseThrow(() -> new RuntimeException("Compte destinataire non trouvé"));
            
            // Vérifier que le compte destinataire est ouvert
            if (compteDestinataire.getStatut() != StatutCompte.OUVERT) {
                throw new RuntimeException("Le compte destinataire n'est pas actif");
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
    
    public DashboardResponse getDashboard(String rib, int page, int size) {
        CompteBancaire compte = compteRepository.findByRib(rib)
                .orElseThrow(() -> new RuntimeException("Compte non trouvé"));
        
        // Vérifier que l'utilisateur connecté est le propriétaire du compte
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        String username = authentication.getName();
        
        if (!compte.getClient().getUser().getUsername().equals(username)) {
            throw new RuntimeException("Vous n'avez pas accès à ce compte");
        }
        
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
    
    public List<OperationResponse> getTop10Operations(String rib) {
        CompteBancaire compte = compteRepository.findByRib(rib)
                .orElseThrow(() -> new RuntimeException("Compte non trouvé"));
        
        return operationRepository.findTop10ByCompteIdOrderByDateOperationDesc(compte.getId())
                .stream()
                .map(op -> modelMapper.map(op, OperationResponse.class))
                .collect(Collectors.toList());
    }
}
