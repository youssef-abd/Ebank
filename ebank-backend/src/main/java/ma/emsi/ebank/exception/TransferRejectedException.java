package ma.emsi.ebank.exception;

/** Virement refusé par une règle métier : solde, statut du compte... (HTTP 400). */
public class TransferRejectedException extends RuntimeException {
    public TransferRejectedException(String message) {
        super(message);
    }
}
