package com.scheduler.api.dto;

import com.scheduler.core.policy.SchedulingPolicyType;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

/**
 * Request payload to switch the active scheduling algorithm at runtime.
 */
public record SwitchPolicyRequest(
        @NotNull(message = "policy must not be null")
        SchedulingPolicyType policy,

        @Min(value = 0, message = "priorityWeight must be >= 0")
        Double priorityWeight,

        @Min(value = 0, message = "agingRatePerSecond must be >= 0")
        Double agingRatePerSecond,

        @Min(value = 0, message = "deadlineUrgencyWeight must be >= 0")
        Double deadlineUrgencyWeight,

        @Positive(message = "deadlineWindowMs must be > 0")
        Long deadlineWindowMs
) {
}
