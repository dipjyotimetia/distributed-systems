package com.banking.payments.sftp;

import com.banking.payments.sftp.FileExchangeLedger.Direction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZoneOffset;

/**
 * Delivers files to the remote side exactly once per (name, checksum) and tracks their acknowledgement
 * files. The ledger row and the upload share one transaction: if the upload fails nothing is recorded, and
 * if the commit fails after a successful upload the retry finds the identical file already present.
 */
public final class SftpOutboundSender {
    private static final Logger LOG = LoggerFactory.getLogger(SftpOutboundSender.class);

    public enum Result { SENT, DUPLICATE }

    private final SftpFileExchange exchange;
    private final FileExchangeLedger ledger;
    private final TransactionTemplate transaction;
    private final Clock clock;

    public SftpOutboundSender(SftpFileExchange exchange, FileExchangeLedger ledger, TransactionTemplate transaction,
                              Clock clock) {
        this.exchange = exchange;
        this.ledger = ledger;
        this.transaction = transaction;
        this.clock = clock;
    }

    /**
     * Sends a file whose receiver writes an acknowledgement; the ledger row stays {@code SENT} until
     * {@link #collectAcknowledgements} sees it.
     *
     * @throws SftpFileExchange.FileConflictException when the name was already used for different content
     */
    public Result send(String dir, String name, byte[] content) throws IOException {
        return send(dir, name, content, "SENT");
    }

    /** Sends a file that is never acknowledged; the ledger row is {@code DELIVERED} and is not polled for an ack. */
    public Result sendWithoutAck(String dir, String name, byte[] content) throws IOException {
        return send(dir, name, content, "DELIVERED");
    }

    private Result send(String dir, String name, byte[] content, String recordedStatus) throws IOException {
        String sha = SftpFileExchange.sha256(content);
        // The name identifies the file across directories, so the ledger key is the bare name.
        try {
            return transaction.execute(status -> {
                if (!ledger.claim(Direction.OUT, name, sha, recordedStatus, dir)) {
                    var existing = ledger.find(Direction.OUT, name).orElseThrow();
                    if (!existing.sha256().equals(sha)) {
                        throw new IllegalStateException(new SftpFileExchange.FileConflictException(
                                "File name already used with different content"));
                    }
                    return Result.DUPLICATE;
                }
                try (var session = exchange.open()) {
                    session.upload(dir, name, content);
                } catch (IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
                return Result.SENT;
            });
        } catch (java.io.UncheckedIOException failure) {
            throw failure.getCause();
        } catch (IllegalStateException failure) {
            if (failure.getCause() instanceof SftpFileExchange.FileConflictException conflict) throw conflict;
            throw failure;
        }
    }

    /** Records acknowledgement files for sent files and archives them; returns how many were collected. */
    public int collectAcknowledgements(int limit) throws IOException {
        var pending = ledger.awaitingAck(limit);
        if (pending.isEmpty()) return 0;
        var settings = exchange.settings();
        int collected = 0;
        try (var session = exchange.open()) {
            for (String name : pending) {
                String ack = name + ".ack";
                if (!SftpFileExchange.validName(ack) || !session.exists(settings.ackDir(), ack)) continue;
                String body = new String(session.read(settings.ackDir(), ack, 4096), StandardCharsets.UTF_8);
                boolean accepted = body.lines().anyMatch(line -> line.equals("STATUS=ACCEPTED") || line.equals("STATUS=DUPLICATE"));
                boolean rejected = body.lines().anyMatch(line -> line.equals("STATUS=REJECTED"));
                if (accepted == rejected) {
                    LOG.warn("SFTP acknowledgement for {} is unreadable and will be retried", name);
                    continue;
                }
                transaction.executeWithoutResult(status ->
                        ledger.update(Direction.OUT, name, accepted ? "ACKED" : "ACK_REJECTED", null));
                session.move(settings.ackDir(), ack, settings.archiveDir() + "/" + clock.instant().atZone(ZoneOffset.UTC).toLocalDate());
                collected++;
            }
        }
        return collected;
    }
}
