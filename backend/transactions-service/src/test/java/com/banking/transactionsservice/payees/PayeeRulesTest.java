package com.banking.transactionsservice.payees;

import com.banking.transactionsservice.service.CodedProblemException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PayeeRulesTest {
    @Test
    void numbersIgnoreSpacesAndHyphens() {
        assertEquals("062000", PayeeRules.bsb("062-000"));
        assertEquals("123456789", PayeeRules.accountNumber("123 456 789"));
        assertEquals("1234566", PayeeRules.crn("1234 566"));
    }

    @ParameterizedTest
    @CsvSource({
            "Sam.Lee@Example.com, sam.lee@example.com",
            "0412 345 678, +61412345678",
            "+61 412 345 678, +61412345678",
            "51 824 753 556, 51824753556"})
    void payIdHasOneStoredFormPerAddress(String typed, String stored) {
        assertEquals(stored, PayeeRules.payId(typed));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "sam", "0298765432", "51824753557", "00000000000"})
    void payIdRefusesAnythingElse(String typed) {
        assertThrows(CodedProblemException.class, () -> PayeeRules.payId(typed));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1234567", "6", "abc", "123456789012345678901"})
    void crnMustEndInItsCheckDigit(String typed) {
        var refused = assertThrows(CodedProblemException.class, () -> PayeeRules.crn(typed));
        assertEquals("PAYEE_INVALID", refused.code());
        assertEquals("crn", refused.getBody().getProperties().get("field"));
    }
}
