package com.banking.payments;

import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.testing.WorkflowReplayer;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PaymentWorkflowTest {
    /**
     * The history was recorded with a synthetic payment that settled on its third step. A payment waiting for
     * clearing or for an operator keeps its workflow running, so a deploy must be able to continue it. If this
     * fails, put the workflow change behind {@code Workflow.getVersion}; do not record the history again.
     */
    @Test
    void replaysARecordedPayment() throws Exception {
        WorkflowReplayer.replayWorkflowExecutionFromResource("temporal/payment-settled.json",
                PaymentWorkflow.Implementation.class);
    }

    @Test
    void aLongReviewContinuesAsANewRunAndStillFinishes() {
        try (var env = TestWorkflowEnvironment.newInstance()) {
            UUID id = UUID.randomUUID();
            var steps = new AtomicInteger();
            var worker = env.newWorker(PaymentWorkflow.QUEUE);
            worker.registerWorkflowImplementationTypes(PaymentWorkflow.Implementation.class);
            worker.registerActivitiesImplementations((PaymentWorkflow.Steps) payment -> {
                assertEquals(id, payment);
                return steps.incrementAndGet() == 302;
            });
            env.start();
            var workflow = env.getWorkflowClient().newWorkflowStub(PaymentWorkflow.class,
                    WorkflowOptions.newBuilder().setTaskQueue(PaymentWorkflow.QUEUE).setWorkflowId("payment-" + id).build());
            workflow.run(id);
            assertEquals(302, steps.get());
        }
    }
}
