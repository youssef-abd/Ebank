package ma.emsi.ebank.exception;

/** L'utilisateur connecté n'est pas titulaire du compte (HTTP 403). */
public class AccountAccessDeniedException extends RuntimeException {
    public AccountAccessDeniedException(String message) {
        super(message);
    }
}
