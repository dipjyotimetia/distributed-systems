package com.banking.transactionsservice.payees;

import com.banking.transactionsservice.service.CodedProblemException;
import org.springframework.http.HttpStatus;

import java.util.Locale;
import java.util.regex.Pattern;

/** Formats of the Australian payment addresses a customer can type. */
final class PayeeRules {
    /** The characters a transaction's counterparty name accepts, so a saved payee can always be paid. */
    private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{N} &.,'/\\-]{0,79}");
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}");
    private static final Pattern MOBILE = Pattern.compile("(?:\\+?61|0)(4[0-9]{8})");
    private static final int[] ABN_WEIGHTS = {10, 1, 3, 5, 7, 9, 11, 13, 15, 17, 19};

    private PayeeRules() {}

    static String name(String value) {
        String name = value == null ? "" : value.trim();
        if (!NAME.matcher(name).matches()) {
            throw invalid("name", "Enter the payee's name using letters, numbers and basic punctuation");
        }
        return name;
    }

    static String bsb(String value) {
        String bsb = compact(value);
        if (!bsb.matches("[0-9]{6}")) {
            throw invalid("bsb", "A BSB has 6 digits");
        }
        return bsb;
    }

    static String accountNumber(String value) {
        String number = compact(value);
        if (!number.matches("[0-9]{5,9}")) {
            throw invalid("accountNumber", "An account number has 5 to 9 digits");
        }
        return number;
    }

    /** An email (lower case), an Australian mobile (as +614XXXXXXXX) or an 11-digit ABN. */
    static String payId(String value) {
        String text = value == null ? "" : value.trim();
        if (text.length() <= 254 && EMAIL.matcher(text).matches()) {
            return text.toLowerCase(Locale.ROOT);
        }
        String digits = compact(text);
        var mobile = MOBILE.matcher(digits);
        if (mobile.matches()) {
            return "+61" + mobile.group(1);
        }
        if (digits.matches("[0-9]{11}") && validAbn(digits)) {
            return digits;
        }
        throw invalid("payId", "Enter an email address, an Australian mobile number or an ABN");
    }

    static String billerCode(String value) {
        String code = compact(value);
        if (!code.matches("[0-9]{3,10}")) {
            throw invalid("billerCode", "A biller code has 3 to 10 digits");
        }
        return code;
    }

    /** Two to twenty digits ending in a Mod 10 check digit, which every configured biller uses. */
    static String crn(String value) {
        String crn = compact(value);
        if (!crn.matches("[0-9]{2,20}") || !validMod10(crn)) {
            throw invalid("crn", "Check the customer reference number on your bill");
        }
        return crn;
    }

    /** The Australian Business Register check: subtract 1 from the first digit, weight, and divide by 89. */
    static boolean validAbn(String digits) {
        int sum = 0;
        for (int i = 0; i < 11; i++) {
            int digit = digits.charAt(i) - '0' - (i == 0 ? 1 : 0);
            sum += digit * ABN_WEIGHTS[i];
        }
        return digits.charAt(0) != '0' && sum % 89 == 0;
    }

    static boolean validMod10(String digits) {
        int sum = 0;
        boolean twice = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int digit = digits.charAt(i) - '0';
            if (twice) {
                digit *= 2;
                if (digit > 9) digit -= 9;
            }
            sum += digit;
            twice = !twice;
        }
        return sum % 10 == 0;
    }

    private static String compact(String value) {
        return value == null ? "" : value.replaceAll("[\\s-]", "");
    }

    static CodedProblemException invalid(String field, String detail) {
        var problem = new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "PAYEE_INVALID", detail);
        problem.getBody().setProperty("field", field);
        return problem;
    }
}
