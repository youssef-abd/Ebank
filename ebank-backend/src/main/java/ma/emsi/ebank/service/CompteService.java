package ma.emsi.ebank.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import ma.emsi.ebank.dto.CompteRequest;
import ma.emsi.ebank.dto.CompteResponse;
import ma.emsi.ebank.entity.Client;
import ma.emsi.ebank.entity.CompteBancaire;
import ma.emsi.ebank.entity.StatutCompte;
import ma.emsi.ebank.repository.ClientRepository;
import ma.emsi.ebank.repository.CompteBancaireRepository;
import org.modelmapper.ModelMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class CompteService {
    
    private final CompteBancaireRepository compteRepository;
    private final ClientRepository clientRepository;
    private final AuditService auditService;
    private final ModelMapper modelMapper;
    
    /**
     * Crée un nouveau compte bancaire pour un client.
     * La transaction garantit que la création du compte et l'allocation initiale de fonds
     * (3000 MAD) sont indissociables. Si une étape échoue, aucun compte n'est créé.
     */
    @Transactional(rollbackFor = Exception.class)
    public CompteResponse createCompte(CompteRequest request) {
        try {
            // RG_8: Vérifier que le numéro d'identité existe
            Client client = clientRepository.findByNumeroIdentite(request.getNumeroIdentite())
                    .orElseThrow(() -> new RuntimeException("Le numéro d'identité n'existe pas"));
            
            // RG_9: Valider le RIB
            if (!isValidRib(request.getRib())) {
                throw new RuntimeException("Le RIB n'est pas valide");
            }
            
            // Vérifier que le RIB n'existe pas déjà
            if (compteRepository.existsByRib(request.getRib())) {
                throw new RuntimeException("Le RIB existe déjà");
            }
            
            // Création du compte et dotation initiale (RG_10)
            CompteBancaire compte = new CompteBancaire();
            compte.setRib(request.getRib());
            compte.setClient(client);
            compte.setSolde(new BigDecimal(3000)); // Allocation initiale de 3000 MAD
            compte.setStatut(StatutCompte.OUVERT);
            compte.setDateCreation(LocalDateTime.now());
            
            compte = compteRepository.save(compte);
            
            // Audit: Enregistrement de la création réussie
            auditService.log("ACCOUNT_CREATION", compte.getRib(), "SUCCESS", "Initial balance: 3000 MAD");
            
            log.info("Compte bancaire créé: RIB={}, Client={}", compte.getRib(), client.getNumeroIdentite());
            
            CompteResponse response = modelMapper.map(compte, CompteResponse.class);
            response.setClientNom(client.getNom());
            response.setClientPrenom(client.getPrenom());
            
            return response;
        } catch (Exception e) {
            // Note: En mode production, on pourrait aussi logger les failure dans une transaction séparée (Propagation.REQUIRES_NEW)
            // mais ici on reste simple : si ça crash, tout est annulé.
            throw e;
        }
    }
    
    public List<CompteResponse> getComptesByClient(Long clientId) {
        return compteRepository.findByClientId(clientId).stream()
                .map(compte -> {
                    CompteResponse response = modelMapper.map(compte, CompteResponse.class);
                    response.setClientNom(compte.getClient().getNom());
                    response.setClientPrenom(compte.getClient().getPrenom());
                    return response;
                })
                .collect(Collectors.toList());
    }
    
    public CompteResponse getCompteByRib(String rib) {
        CompteBancaire compte = compteRepository.findByRib(rib)
                .orElseThrow(() -> new RuntimeException("Compte non trouvé"));
        
        CompteResponse response = modelMapper.map(compte, CompteResponse.class);
        response.setClientNom(compte.getClient().getNom());
        response.setClientPrenom(compte.getClient().getPrenom());
        
        return response;
    }
    
    public List<CompteResponse> getAllComptes() {
        return compteRepository.findAll().stream()
                .map(compte -> {
                    CompteResponse response = modelMapper.map(compte, CompteResponse.class);
                    response.setClientNom(compte.getClient().getNom());
                    response.setClientPrenom(compte.getClient().getPrenom());
                    return response;
                })
                .collect(Collectors.toList());
    }
    
    private boolean isValidRib(String rib) {
        // Validation basique du RIB (24 caractères alphanumériques)
        // Pour une validation complète, implémenter l'algorithme de contrôle du RIB
        if (rib == null || rib.length() != 24) {
            return false;
        }
        
        return rib.matches("[A-Z0-9]{24}");
    }
}
