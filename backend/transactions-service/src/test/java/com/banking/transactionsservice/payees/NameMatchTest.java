package com.banking.transactionsservice.payees;

import com.banking.transactionsservice.payees.NameMatch.Result;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NameMatchTest {
    @ParameterizedTest
    @CsvSource(textBlock = """
            sam lee,             Sam Lee,            MATCH
            Mr Sam Lee,          Sam Lee,            MATCH
            Lee Sam,             Sam Lee,            MATCH
            Zoe O'Brien-Smith,   Zoë OBrien Smith,   MATCH
            S Lee,               Sam Lee,            CLOSE_MATCH
            Sam Lee,             Samuel Lee,         CLOSE_MATCH
            Sam Lee,             Sam Robert Lee,     CLOSE_MATCH
            Samantha Nguyn,      Samantha Nguyen,    CLOSE_MATCH
            Sam Lee,             Pam Lee,            CLOSE_MATCH
            Priya Lee,           Sam Lee,            NO_MATCH
            Lee,                 Sam Lee,            NO_MATCH
            Mr,                  Sam Lee,            UNAVAILABLE
            """)
    void compares(String typed, String actual, Result expected) {
        NameMatch match = NameMatch.compare(typed, actual);
        assertEquals(expected, match.result());
        assertEquals(expected == Result.CLOSE_MATCH ? actual : null, match.accountName());
    }
}
