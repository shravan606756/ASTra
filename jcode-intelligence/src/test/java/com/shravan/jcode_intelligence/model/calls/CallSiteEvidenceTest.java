package com.shravan.jcode_intelligence.model.calls;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static com.shravan.jcode_intelligence.model.calls.CallSiteEvidence.AnswerClassification.DIRECT_ANSWER;
import static com.shravan.jcode_intelligence.model.calls.CallSiteEvidence.AnswerClassification.SUPPORTING_EVIDENCE;
import static com.shravan.jcode_intelligence.model.calls.CallSiteEvidence.CallSiteCategory.INTERFACE_DISPATCH;
import static org.junit.jupiter.api.Assertions.assertEquals;

class CallSiteEvidenceTest {

    @ParameterizedTest
    @CsvSource({
            "app.CardProcessor, app.CardProcessor, true, false, true",
            "CardProcessor, app.CardProcessor, true, false, true",
            "other.CardProcessor, app.CardProcessor, true, false, false",
            "CardProcessor, , true, false, false",
            "CardProcessor, app.CardProcessor, true, true, false",
            "CardProcessor, app.CardProcessor, false, false, false"
    })
    void interfaceDispatchRequiresIndependentReceiverEvidence(String requestedOwner, String receiver,
                                                             boolean resolved, boolean viaSupertype,
                                                             boolean expectedDirect) {
        String display = requestedOwner + ".charge(Payment)";
        var target = new CallTarget(display, CallTarget.TargetKind.QUALIFIED_METHOD, requestedOwner,
                "charge", List.of("Payment"), display);
        String note = viaSupertype ? "Polymorphic/interface dispatch candidate via supertype app.Processor" : "";
        var record = new CallSiteRecord(CallSiteRecord.ENTRY_CALL_SITE, CallKind.INTERFACE_CALL,
                "repo", "call-index", "rev", "Checkout.java", 42, 40, 45, "app", "Checkout",
                "submit", "submit()", "checkout-submit", false, false, "processor.charge(payment)",
                "charge", "app.Processor", "Processor", "charge(Payment)", List.of("Payment"),
                List.of("app.Payment"), 1, true, resolved, note, "processor",
                receiver == null ? null : "CardProcessor", receiver, null, null, false, List.of(), List.of());

        var evidence = CallSiteEvidence.fromRecord(INTERFACE_DISPATCH, target, record, "sparse-index");

        assertEquals(expectedDirect ? DIRECT_ANSWER : SUPPORTING_EVIDENCE, evidence.answerClassification());
        assertEquals(expectedDirect, evidence.verified());
        assertEquals(resolved, evidence.resolved());
        assertEquals(expectedDirect ? receiver : "app.Processor", evidence.canonicalTargetOwner());
        assertEquals("charge(Payment)", evidence.actualTargetSignature());
        assertEquals("repo", evidence.repositoryId());
        assertEquals("sparse-index", evidence.sparseGenerationId());
    }
}
