package ma.emsi.ebank.exception;

/** Clé d'idempotence déjà utilisée pour un autre virement (HTTP 409). */
public class IdempotencyConflictException extends RuntimeException {
    public IdempotencyConflictException(String message) {
        super(message);
    }
}
