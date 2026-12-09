package com.scheduler.core.model;

import com.scheduler.core.exception.InvalidJobConfigurationException;

import java.util.UUID;

/**
 * Strongly typed identifier for a {@link Job}, preventing accidental parameter mix-ups
 * between job IDs, execution attempt IDs, or worker IDs.
 */
public record JobId(UUID value) {

    public JobId {
        if (value == null) {
            throw new InvalidJobConfigurationException("JobId value must not be null");
        }
    }

    public static JobId generate() {
        return new JobId(UUID.randomUUID());
    }

    public static JobId of(String rawUuid) {
        if (rawUuid == null || rawUuid.isBlank()) {
            throw new InvalidJobConfigurationException("JobId string must not be null or blank");
        }
        try {
            return new JobId(UUID.fromString(rawUuid.trim()));
        } catch (IllegalArgumentException ex) {
            throw new InvalidJobConfigurationException("Invalid JobId UUID format: " + rawUuid);
        }
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
