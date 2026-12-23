package ma.emsi.ebank.service;

import ma.emsi.ebank.dto.VirementRequest;
import ma.emsi.ebank.entity.*;
import ma.emsi.ebank.exception.AccountAccessDeniedException;
import ma.emsi.ebank.exception.IdempotencyConflictException;
import ma.emsi.ebank.exception.TransferRejectedException;
import ma.emsi.ebank.repository.ClientRepository;
import ma.emsi.ebank.repository.CompteBancaireRepository;
import ma.emsi.ebank.repository.OperationRepository;
import ma.emsi.ebank.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests d'intégration du virement sur une vraie base (H2 en mémoire, mode MySQL) :
 * transactions, verrous pessimistes et contraintes réelles, sans mock.
 */
@SpringBootTest
class VirementIntegrationTest {

    @Autowired private OperationService operationService;
    @Autowired private UserRepository userRepository;
    @Autowired private ClientRepository clientRepository;
    @Autowired private CompteBancaireRepository compteRepository;
    @Autowired private OperationRepository operationRepository;

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void virement_debiteLaSourceEtCrediteLeDestinataire() {
        CompteBancaire alice = newAccount("1000");
        CompteBancaire bob = newAccount("0");

        loginAs(alice);
        operationService.effectuerVirement(virement(alice, bob, "250.00"));

        assertBalance(alice, "750");
        assertBalance(bob, "250");
        assertEquals(TypeOperation.DEBIT, lastOperation(alice).getType());
        assertEquals(TypeOperation.CREDIT, lastOperation(bob).getType());
    }

    @Test
    void virement_depuisLeCompteDunAutreClient_estRefuse() {
        CompteBancaire victime = newAccount("1000");
        CompteBancaire attaquant = newAccount("0");

        loginAs(attaquant);
        assertThrows(AccountAccessDeniedException.class,
                () -> operationService.effectuerVirement(virement(victime, attaquant, "500")));

        assertBalance(victime, "1000");
        assertBalance(attaquant, "0");
    }

    @Test
    void virement_soldeInsuffisant_estRefuseSansRienModifier() {
        CompteBancaire alice = newAccount("100");
        CompteBancaire bob = newAccount("0");

        loginAs(alice);
        assertThrows(TransferRejectedException.class,
                () -> operationService.effectuerVirement(virement(alice, bob, "100.01")));

        assertBalance(alice, "100");
        assertBalance(bob, "0");
    }

    @Test
    void virement_versLeMemeCompte_estRefuse() {
        CompteBancaire alice = newAccount("100");

        loginAs(alice);
        assertThrows(TransferRejectedException.class,
                () -> operationService.effectuerVirement(virement(alice, alice, "10")));
        assertBalance(alice, "100");
    }

    @Test
    void idempotence_memeCleRenvoyee_debiteUneSeuleFois() {
        CompteBancaire alice = newAccount("1000");
        CompteBancaire bob = newAccount("0");
        String key = UUID.randomUUID().toString();

        loginAs(alice);
        String first = operationService.effectuerVirementIdempotent(virement(alice, bob, "100"), key);
        String retry = operationService.effectuerVirementIdempotent(virement(alice, bob, "100.00"), key);

        assertEquals(first, retry);
        assertBalance(alice, "900");
        assertBalance(bob, "100");
    }

    @Test
    void idempotence_memeClePourUnAutreMontant_estUnConflit() {
        CompteBancaire alice = newAccount("1000");
        CompteBancaire bob = newAccount("0");
        String key = UUID.randomUUID().toString();

        loginAs(alice);
        operationService.effectuerVirementIdempotent(virement(alice, bob, "100"), key);
        assertThrows(IdempotencyConflictException.class,
                () -> operationService.effectuerVirementIdempotent(virement(alice, bob, "999"), key));

        assertBalance(alice, "900");
    }

    @Test
    void idempotence_laCleEstPropreAChaqueClient() {
        CompteBancaire alice = newAccount("1000");
        CompteBancaire carol = newAccount("1000");
        CompteBancaire bob = newAccount("0");
        String sameKey = UUID.randomUUID().toString();

        loginAs(alice);
        operationService.effectuerVirementIdempotent(virement(alice, bob, "100"), sameKey);
        loginAs(carol);
        operationService.effectuerVirementIdempotent(virement(carol, bob, "100"), sameKey);

        assertBalance(alice, "900");
        assertBalance(carol, "900");
        assertBalance(bob, "200");
    }

    @Test
    void idempotence_echecDuVirement_laisseLaCleReutilisable() {
        CompteBancaire alice = newAccount("50");
        CompteBancaire bob = newAccount("0");
        String key = UUID.randomUUID().toString();

        loginAs(alice);
        assertThrows(TransferRejectedException.class,
                () -> operationService.effectuerVirementIdempotent(virement(alice, bob, "100"), key));
        // Le rollback a aussi annulé la réservation de la clé : sinon ce second virement,
        // différent du premier, serait refusé comme conflit d'idempotence
        operationService.effectuerVirementIdempotent(virement(alice, bob, "30"), key);

        assertBalance(alice, "20");
        assertBalance(bob, "30");
    }

    /**
     * 20 virements de 200 lancés en même temps sur un compte de 3000 :
     * exactement 15 passent, 5 sont refusés pour solde insuffisant, le solde finit à 0.
     * Sans verrou, plusieurs threads liraient le même solde et le compte passerait en négatif.
     */
    @Test
    void concurrence_aucunDecouvertSousCharge() throws Exception {
        CompteBancaire alice = newAccount("3000");
        CompteBancaire bob = newAccount("0");

        AtomicInteger succes = new AtomicInteger();
        AtomicInteger refus = new AtomicInteger();
        List<Throwable> inattendues = runConcurrently(20, i -> {
            try {
                operationService.effectuerVirement(virement(alice, bob, "200"));
                succes.incrementAndGet();
            } catch (TransferRejectedException e) {
                refus.incrementAndGet();
            }
        }, i -> alice);

        assertTrue(inattendues.isEmpty(), () -> "Erreurs inattendues : " + inattendues);
        assertEquals(15, succes.get());
        assertEquals(5, refus.get());
        assertBalance(alice, "0");
        assertBalance(bob, "3000");
    }

    /**
     * Virements croisés A->B et B->A en parallèle : grâce à l'ordre fixe des verrous,
     * aucun interblocage, tous passent et l'argent total est conservé.
     */
    @Test
    void concurrence_virementsCroises_sansInterblocage() throws Exception {
        CompteBancaire a = newAccount("1000");
        CompteBancaire b = newAccount("1000");

        List<Throwable> inattendues = runConcurrently(20,
                i -> operationService.effectuerVirement(i % 2 == 0 ? virement(a, b, "10") : virement(b, a, "10")),
                i -> i % 2 == 0 ? a : b);

        assertTrue(inattendues.isEmpty(), () -> "Erreurs inattendues : " + inattendues);
        assertBalance(a, "1000");
        assertBalance(b, "1000");
    }

    // ---------------------------------------------------------------- helpers

    private interface Task {
        void run(int index) throws Exception;
    }

    private interface Owner {
        CompteBancaire of(int index);
    }

    /** Lance n tâches au même instant, chacune connectée comme le titulaire indiqué. */
    private List<Throwable> runConcurrently(int n, Task task, Owner owner) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch depart = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int index = i;
            futures.add(pool.submit(() -> {
                loginAs(owner.of(index));
                depart.await();
                task.run(index);
                return null;
            }));
        }
        depart.countDown();
        List<Throwable> errors = new ArrayList<>();
        for (Future<?> f : futures) {
            try {
                f.get(60, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                errors.add(e.getCause());
            }
        }
        pool.shutdownNow();
        return errors;
    }

    private CompteBancaire newAccount(String solde) {
        String id = UUID.randomUUID().toString().replace("-", "").toUpperCase();

        User user = new User();
        user.setUsername("client-" + id);
        user.setPassword("non-utilise-dans-ces-tests");
        user.setRole(Role.CLIENT);
        user.setEnabled(true);
        user = userRepository.save(user);

        Client client = new Client();
        client.setNom("Test");
        client.setPrenom("Client");
        client.setNumeroIdentite("ID" + id.substring(0, 10));
        client.setDateAnniversaire(LocalDate.of(1990, 1, 1));
        client.setEmail(id.substring(0, 12) + "@example.com");
        client.setAdressePostale("1 rue du Test");
        client.setUser(user);
        client = clientRepository.save(client);

        CompteBancaire compte = new CompteBancaire();
        compte.setRib(id.substring(0, 24));
        compte.setSolde(new BigDecimal(solde));
        compte.setStatut(StatutCompte.OUVERT);
        compte.setClient(client);
        return compteRepository.save(compte);
    }

    private void loginAs(CompteBancaire compte) {
        String username = clientRepository.findById(compte.getClient().getId()).orElseThrow().getUser().getUsername();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                username, null, List.of(new SimpleGrantedAuthority("ROLE_CLIENT"))));
    }

    private static VirementRequest virement(CompteBancaire source, CompteBancaire destinataire, String montant) {
        return new VirementRequest(source.getRib(), destinataire.getRib(), new BigDecimal(montant), "test");
    }

    private void assertBalance(CompteBancaire compte, String attendu) {
        BigDecimal solde = compteRepository.findByRib(compte.getRib()).orElseThrow().getSolde();
        assertEquals(0, new BigDecimal(attendu).compareTo(solde),
                () -> "Solde attendu " + attendu + ", obtenu " + solde);
    }

    private Operation lastOperation(CompteBancaire compte) {
        return operationRepository.findTop10ByCompteIdOrderByDateOperationDesc(compte.getId()).get(0);
    }
}
