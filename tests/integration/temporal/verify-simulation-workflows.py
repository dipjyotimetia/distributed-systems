"""Check on standard input ("temporal workflow list --output json") that the simulated journeys'
workflows ran, and that none ended badly."""
import collections
import json
import sys

# Every workflow type that a simulated journey runs to its end.
COMPLETES = {
    "Review": "kyc",
    "bankingAgentV1": "assistant",
    "agentPaymentV1": "agent-payment",
    "disputeResearchV1": "dispute-review",
    "heldTransferReviewV1": "held-transfer",
    "opsIncidentTriageV1": "incidents",
}


def problems(executions):
    outcomes = collections.defaultdict(collections.Counter)
    for execution in executions:
        status = execution["status"].removeprefix("WORKFLOW_EXECUTION_STATUS_")
        outcomes[execution["type"]["name"]][status] += 1
    for name, counts in sorted(outcomes.items()):
        print(f"{name}: " + ", ".join(f"{count} {status}" for status, count in sorted(counts.items())))
    found = [f"{name} never completed; the {journey} journey should run it"
             for name, journey in COMPLETES.items() if not outcomes[name]["COMPLETED"]]
    for name, counts in sorted(outcomes.items()):
        found += [f"{count} {name} ended {status}" for status, count in sorted(counts.items())
                  if status in ("FAILED", "TIMED_OUT", "TERMINATED")]
    return found


if __name__ == "__main__":
    found = problems(json.load(sys.stdin))
    if found:
        sys.exit("\n".join(found))
