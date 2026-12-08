package com.areslib.superstructure

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Verifies distinct disabledStateId is treated as implicitly reachable under FORCE_SAFE_AND_REJECT_REQUESTS. */
class SuperstructureDisabledReachabilityTest {
    @Test
    fun `distinct disabledStateId is not rejected as unreachable when disabledPolicy enters it implicitly`() {
        val doc = SuperstructureDocument(
            superstructureId = "audit-superstructure",
            displayName = "Audit Superstructure",
            initialStateId = "IDLE",
            faultStateId = "FAULT",
            disabledStateId = "SAFE_DISABLED",
            disabledPolicy = SuperstructureDisabledPolicy.FORCE_SAFE_AND_REJECT_REQUESTS,
            states = listOf(
                SuperstructureStatePreset(stateId = "IDLE", displayName = "Idle"),
                SuperstructureStatePreset(stateId = "FAULT", displayName = "Fault"),
                SuperstructureStatePreset(stateId = "SAFE_DISABLED", displayName = "Safe Disabled"),
            ),
        )
        val errors = validateSuperstructureDocument(doc)
            .filter { it.severity == SuperstructureIssueSeverity.ERROR }
        assertTrue(
            errors.none { it.message.contains("SAFE_DISABLED") && it.message.contains("unreachable") },
            "Expected distinct disabledStateId to be implicitly reachable, got errors: $errors",
        )
    }
}
