package com.banking.payments.sftp;

import com.banking.payments.iso20022.Camt053;
import com.banking.payments.iso20022.Iso20022Exception;
import com.banking.payments.settlement.BusinessDay;
import com.banking.payments.settlement.Reconciliation;
import com.banking.payments.sftp.SftpInboundProcessor.InboundHandler.Disposition;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class Camt053StatementHandlerTest {
    private final Reconciliation reconciliation = mock(Reconciliation.class);
    private final BusinessDay calendar = new BusinessDay(ZoneOffset.UTC, LocalTime.of(17, 0));

    private static byte[] sample() throws IOException {
        try (var in = Camt053StatementHandlerTest.class.getResourceAsStream("/iso20022/camt.053.001.08-sample.xml")) {
            return in.readAllBytes();
        }
    }

    private Camt053StatementHandler handlerAt(String instant) {
        return new Camt053StatementHandler(reconciliation, calendar,
                Clock.fixed(Instant.parse(instant), ZoneOffset.UTC), "062000-000001");
    }

    @Test
    void rejectsAStatementForAnotherAccountOrCurrency() throws Exception {
        var handler = handlerAt("2026-11-21T00:00:00Z");
        String xml = new String(sample(), StandardCharsets.UTF_8);

        var otherAccount = xml.replace("<Id>062000-000001</Id>", "<Id>062000-999999</Id>").getBytes(StandardCharsets.UTF_8);
        var rejected = assertThrows(SftpInboundProcessor.InboundHandler.Rejected.class, () -> handler.handle("s.xml", otherAccount));
        assertEquals("Statement is for a different account", rejected.getMessage());

        var otherCurrency = xml.replace("<Ccy>AUD</Ccy>", "<Ccy>USD</Ccy>").getBytes(StandardCharsets.UTF_8);
        assertThrows(Iso20022Exception.class, () -> handler.handle("s.xml", otherCurrency));
        verify(reconciliation, never()).runCamt053(any(), any());

        // Hyphens do not matter when comparing the account.
        var plain = xml.replace("<Id>062000-000001</Id>", "<Id>062000000001</Id>").getBytes(StandardCharsets.UTF_8);
        assertEquals(Disposition.PROCESSED, handler.handle("s.xml", plain));
        verify(reconciliation).runCamt053(any(), any());
    }

    @Test
    void reconcilesAClosedBusinessDateFromTheRawStatement() throws Exception {
        byte[] xml = sample();

        // 2026-11-20 closes at 17:00 UTC on that day in this calendar.
        assertEquals(Disposition.PROCESSED, handlerAt("2026-11-20T17:00:00Z").handle("camt053-20261120-000007.xml", xml));

        verify(reconciliation).runCamt053(any(Camt053.Statement.class), eq(xml));
    }

    @Test
    void defersAStatementForADateThatHasNotClosed() throws Exception {
        assertEquals(Disposition.DEFER, handlerAt("2026-11-20T16:59:59Z").handle("s.xml", sample()));
        verify(reconciliation, never()).runCamt053(any(), any());
    }

    @Test
    void rejectsNonXmlNamesAndInvalidStatements() throws Exception {
        var handler = handlerAt("2026-11-21T00:00:00Z");
        assertThrows(SftpInboundProcessor.InboundHandler.Rejected.class, () -> handler.handle("settlement-1.dat", sample()));
        assertThrows(Iso20022Exception.class, () -> handler.handle("s.xml", "<Document/>".getBytes(StandardCharsets.UTF_8)));
        verify(reconciliation, never()).runCamt053(any(), any());
    }

    @Test
    void aDifferentStatementForAReconciledDateIsAPermanentRejection() throws Exception {
        doThrow(new Reconciliation.EvidenceChanged()).when(reconciliation).runCamt053(any(), any());
        var handler = handlerAt("2026-11-21T00:00:00Z");

        var rejected = assertThrows(SftpInboundProcessor.InboundHandler.Rejected.class, () -> handler.handle("s.xml", sample()));
        assertEquals("A different statement was already reconciled for 2026-11-20", rejected.getMessage());
    }
}
