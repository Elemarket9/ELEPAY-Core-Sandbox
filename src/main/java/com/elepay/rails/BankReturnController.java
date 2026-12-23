package com.elepay.rails;

import com.elepay.common.ApiException;
import com.elepay.identity.Actor;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
class BankReturnController {
    private final BankReturnService service;
    BankReturnController(BankReturnService service){this.service=service;}
    @io.swagger.v3.oas.annotations.Operation(operationId="receiveSignedBankReturn")
    @PostMapping("/v1/rails/{rail}/callbacks/bank-return")
    Map<String,String> receive(@PathVariable String rail,@RequestBody String message){
        try{return Map.of("status",service.acceptSignedReturn(rail,message)?"accepted":"duplicate");}
        catch(PaymentRail.InvalidCallbackException e){throw new ApiException(HttpStatus.UNAUTHORIZED,"invalid_bank_return","Invalid signed return evidence");}
    }
    record RecallRequest(String reason,String narrative){}
    @io.swagger.v3.oas.annotations.Operation(operationId="requestBankRecall")
    @PostMapping("/v1/ops/rails/{reference}/bank-recall")
    Map<String,String> request(@PathVariable String reference,@RequestBody RecallRequest r){
        Actor actor=Actor.current();actor.requireFinance();
        return Map.of("caseId",service.requestRecall(reference,r.reason(),r.narrative(),actor.subject()),"status","REQUESTED");
    }
    @io.swagger.v3.oas.annotations.Operation(operationId="approveBankRecall")
    @PostMapping("/v1/ops/rails/{reference}/bank-recall/{caseId}/approve")
    Map<String,String> approve(@PathVariable String reference,@PathVariable String caseId){
        Actor actor=Actor.current();actor.requireFinance();
        return Map.of("caseId",caseId,"status",service.dispatchRecall(reference,caseId,actor.subject()));
    }
    @io.swagger.v3.oas.annotations.Operation(operationId="requestTechnicalReversalReview")
    @PostMapping("/v1/ops/rails/{reference}/technical-reversal-review")
    Map<String,String> technicalReview(@PathVariable String reference){
        Actor.current().requireFinance();service.requestTechnicalReversalReview(reference);
        return Map.of("status","REVIEW_REQUIRED");
    }
}
