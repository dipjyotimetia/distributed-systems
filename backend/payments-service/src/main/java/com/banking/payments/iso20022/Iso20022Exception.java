package com.banking.payments.iso20022;

/**
 * A message that must not be processed. The message text is safe to return to the sender: it never echoes
 * document content and never contains parser internals.
 */
public class Iso20022Exception extends RuntimeException {
    public Iso20022Exception(String message) {
        super(message);
    }

    public Iso20022Exception(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * The bytes are not a complete XML document. A file transfer that is still being written looks like this,
     * so file pollers retry it until a grace period passes instead of rejecting it at once.
     */
    public static final class NotWellFormed extends Iso20022Exception {
        public NotWellFormed(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
