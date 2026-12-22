package com.banking.accountsservice.creditcard;

import com.banking.accountsservice.contract.ContractJson;
import com.banking.accountsservice.contract.CreditCardsApi;
import com.banking.accountsservice.contract.model.CreditCard;
import com.banking.accountsservice.contract.model.CreditCardApplication;
import com.banking.accountsservice.contract.model.CreditCardDecision;
import com.banking.accountsservice.security.UserAuthenticationDetails;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class CreditCardController implements CreditCardsApi {
    private final CreditCardService cards;
    private final ContractJson contractJson;

    public CreditCardController(CreditCardService cards, ContractJson contractJson) {
        this.cards = cards;
        this.contractJson = contractJson;
    }

    @Override
    public ResponseEntity<CreditCardDecision> applyForCreditCard(CreditCardApplication application) {
        var decision = cards.apply(customer(), application.getRequestedLimit(), application.getMonthlyIncome(),
                application.getMonthlyExpenses());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(contractJson.convert(decision, CreditCardDecision.class));
    }

    @Override
    public ResponseEntity<CreditCard> getCreditCard(Long accountId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(contractJson.convert(cards.find(accountId, customer()), CreditCard.class));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ProblemDetail> handleStatusException(ResponseStatusException failure) {
        ProblemDetail problem = failure.getBody();
        String detail = switch (String.valueOf(failure.getReason())) {
            case "CREDIT_CARD_EXISTS" -> "You already have a credit card with us.";
            case "INVALID_APPLICATION" -> "Check the credit limit, income and expenses, then try again.";
            default -> null;
        };
        if (detail != null) {
            problem.setProperty("code", failure.getReason());
            problem.setDetail(detail);
        }
        return ResponseEntity.status(failure.getStatusCode()).body(problem);
    }

    private static long customer() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getDetails() instanceof UserAuthenticationDetails details)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        return details.getUserId();
    }
}
