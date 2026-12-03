package com.banking.payments.sftp;

import com.banking.payments.iso20022.Iso20022Exception;
import com.banking.payments.sftp.FileExchangeLedger.Direction;
import com.banking.payments.sftp.SftpFileExchange.RemoteFile;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

/**
 * Polls the inbox for files from the bank and runs each through an {@link InboundHandler} exactly once.
 *
 * <p>Per file: skip it while it is too young or still a {@code .part}; read it; and, inside one database
 * transaction, claim (filename, checksum) in the ledger and run the handler, so the business effect and the
 * duplicate record commit together. Only after that commit does the file get an acknowledgement file and
 * move to the archive (or to the error directory when rejected). If the process dies between commit and
 * archive, the next poll finds the ledger row, treats the file as a duplicate and finishes the clean-up.
 */
public final class SftpInboundProcessor {
    private static final Logger LOG = LoggerFactory.getLogger(SftpInboundProcessor.class);
    private static final int MAX_FILE_BYTES = 16 * 1024 * 1024;
    private static final String REJECTED_DETAIL = "Invalid message";

    /** Domain handler for one complete file. Runs inside the claim transaction. */
    public interface InboundHandler {
        enum Disposition { PROCESSED, DEFER }

        /**
         * @throws Rejected                 permanent problem: the file goes to the error directory
         * @throws Iso20022Exception.NotWellFormed the XML is not complete yet (still being written)
         * @throws Iso20022Exception        a permanently invalid message (treated as rejected)
         */
        Disposition handle(String filename, byte[] content);

        final class Rejected extends RuntimeException {
            public Rejected(String message, Throwable cause) {
                super(message, cause);
            }
        }
    }

    public record Summary(int processed, int duplicates, int rejected, int deferred, int incomplete, int failed) {}

    private enum Outcome { PROCESSED, DUPLICATE, REJECTED_DUPLICATE, CONFLICT, REJECTED, DEFERRED, INCOMPLETE }

    private final SftpFileExchange exchange;
    private final FileExchangeLedger ledger;
    private final TransactionTemplate transaction;
    private final Clock clock;

    public SftpInboundProcessor(SftpFileExchange exchange, FileExchangeLedger ledger, TransactionTemplate transaction,
                                Clock clock) {
        this.exchange = exchange;
        this.ledger = ledger;
        this.transaction = transaction;
        this.clock = clock;
    }

    public Summary poll(InboundHandler handler) throws IOException {
        var settings = exchange.settings();
        int processed = 0, duplicates = 0, rejected = 0, deferred = 0, incomplete = 0, failed = 0;
        try (var session = exchange.open()) {
            for (RemoteFile file : session.list(settings.inboxDir())) {
                Instant now = clock.instant();
                if (Duration.between(file.modified(), now).compareTo(settings.minFileAge()) < 0) {
                    incomplete++;
                    continue;
                }
                try {
                    byte[] content = session.read(settings.inboxDir(), file.name(), MAX_FILE_BYTES);
                    String sha = SftpFileExchange.sha256(content);
                    Outcome outcome = decide(handler, file.name(), content, sha, expired(file, now));
                    switch (outcome) {
                        case PROCESSED -> {
                            finish(session, file.name(), sha, "ACCEPTED", null, true);
                            processed++;
                        }
                        case DUPLICATE -> {
                            // The ledger row holds the original outcome (PROCESSED), so the acknowledgement says what the
                            // first one did. A redelivery after a crash, or a second pod racing the first, therefore
                            // writes the same bytes as the original acknowledgement instead of a conflicting one.
                            finish(session, file.name(), sha, "ACCEPTED", null, true);
                            duplicates++;
                        }
                        case REJECTED_DUPLICATE -> {
                            finish(session, file.name(), sha, "REJECTED", REJECTED_DETAIL, false);
                            rejected++;
                        }
                        case CONFLICT -> {
                            // A second acknowledgement name, so the first delivery's acknowledgement is kept.
                            finish(session, file.name(), sha, "REJECTED", "Name already used with different content", false,
                                    file.name() + "." + sha.substring(0, 8) + ".ack");
                            rejected++;
                        }
                        case REJECTED -> {
                            finish(session, file.name(), sha, "REJECTED", REJECTED_DETAIL, false);
                            rejected++;
                        }
                        case DEFERRED -> deferred++;
                        case INCOMPLETE -> {
                            if (expired(file, now)) {
                                finish(session, file.name(), sha, "REJECTED", "File never became a complete message", false);
                                rejected++;
                            } else {
                                incomplete++;
                            }
                        }
                    }
                } catch (SftpException vanished) {
                    if (vanished.getStatus() != SftpConstants.SSH_FX_NO_SUCH_FILE) {
                        failed++;
                        LOG.warn("SFTP inbound file {} will be retried: {}", file.name(), vanished.toString());
                    }
                    // else: another poller already handled and moved the file; nothing is left to do.
                } catch (IOException | RuntimeException failure) {
                    // Retried on the next poll; the ledger makes a repeat harmless.
                    failed++;
                    LOG.warn("SFTP inbound file {} will be retried: {}", file.name(), failure.toString());
                }
            }
        }
        return new Summary(processed, duplicates, rejected, deferred, incomplete, failed);
    }

    private boolean expired(RemoteFile file, Instant now) {
        return Duration.between(file.modified(), now).compareTo(exchange.settings().incompleteGrace()) >= 0;
    }

    private Outcome decide(InboundHandler handler, String name, byte[] content, String sha, boolean expired) {
        Outcome outcome = transaction.execute(status -> {
            if (!ledger.claim(Direction.IN, name, sha, "PROCESSED", null)) {
                var existing = ledger.find(Direction.IN, name).orElseThrow();
                if (!existing.sha256().equals(sha)) return Outcome.CONFLICT;
                return "REJECTED".equals(existing.status()) ? Outcome.REJECTED_DUPLICATE : Outcome.DUPLICATE;
            }
            try {
                if (handler.handle(name, content) == InboundHandler.Disposition.DEFER) {
                    status.setRollbackOnly();
                    return Outcome.DEFERRED;
                }
                return Outcome.PROCESSED;
            } catch (Iso20022Exception.NotWellFormed truncated) {
                status.setRollbackOnly();
                return Outcome.INCOMPLETE;
            } catch (InboundHandler.Rejected | Iso20022Exception | IllegalArgumentException invalid) {
                status.setRollbackOnly();
                return Outcome.REJECTED;
            }
        });
        if (outcome == Outcome.REJECTED) {
            // Recorded after the rollback above, so the rejection survives and the file is not retried.
            transaction.executeWithoutResult(status ->
                    ledger.claim(Direction.IN, name, sha, "REJECTED", REJECTED_DETAIL));
        }
        return outcome;
    }

    private void finish(SftpFileExchange.Session session, String name, String sha, String status, String detail,
                        boolean archive) throws IOException {
        finish(session, name, sha, status, detail, archive, name + ".ack");
    }

    private void finish(SftpFileExchange.Session session, String name, String sha, String status, String detail,
                        boolean archive, String ack) throws IOException {
        var settings = exchange.settings();
        if (SftpFileExchange.validName(ack) && !session.exists(settings.ackDir(), ack)) {
            // Fixed content (no timestamps) so a re-sent acknowledgement is byte-identical.
            String body = "STATUS=" + status + "\nFILE=" + name + "\nSHA256=" + sha
                    + (detail == null ? "" : "\nDETAIL=" + detail) + "\n";
            session.upload(settings.ackDir(), ack, body.getBytes(StandardCharsets.UTF_8));
        }
        if (archive) {
            session.move(settings.inboxDir(), name, settings.archiveDir() + "/" + clock.instant().atZone(ZoneOffset.UTC).toLocalDate());
        } else {
            session.move(settings.inboxDir(), name, settings.errorDir());
        }
    }
}
