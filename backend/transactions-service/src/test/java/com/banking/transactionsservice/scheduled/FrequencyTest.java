package com.banking.transactionsservice.scheduled;

import com.banking.transactionsservice.scheduled.ScheduledPayment.Frequency;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class FrequencyTest {
    @Test
    void monthEndPaymentsReturnToTheirDay() {
        LocalDate start = LocalDate.of(2027, 1, 31);
        assertEquals(LocalDate.of(2027, 2, 28), Frequency.MONTHLY.after(start, 1));
        assertEquals(LocalDate.of(2027, 3, 31), Frequency.MONTHLY.after(start, 2));
        assertEquals(LocalDate.of(2027, 4, 30), Frequency.QUARTERLY.after(start, 1));
        assertEquals(LocalDate.of(2027, 2, 14), Frequency.FORTNIGHTLY.after(start, 1));
        assertNull(Frequency.ONCE.after(start, 1));
    }
}
