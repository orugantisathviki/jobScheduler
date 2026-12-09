package com.scheduler.api.persistence.entity;

import com.scheduler.core.dependency.DependencyFailurePolicy;
import com.scheduler.core.policy.SchedulingPolicyType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.time.Instant;

/**
 * JPA entity mapped to {@code scheduler_config}.
 */
@Entity
@Table(name = "scheduler_config")
public class SchedulerConfigEntity {

    public static final String DEFAULT_ID = "default";

    @Id
    @Column(name = "id", nullable = false, length = 64)
    private String id;

    @Enumerated(EnumType.STRING)
    @Column(name = "scheduling_policy", nullable = false, length = 20)
    private SchedulingPolicyType schedulingPolicy;

    @Column(name = "priority_weight", nullable = false)
    private double priorityWeight;

    @Column(name = "aging_rate_per_second", nullable = false)
    private double agingRatePerSecond;

    @Column(name = "deadline_urgency_weight", nullable = false)
    private double deadlineUrgencyWeight;

    @Column(name = "deadline_window_ms", nullable = false)
    private long deadlineWindowMs;

    @Column(name = "worker_count", nullable = false)
    private int workerCount;

    @Enumerated(EnumType.STRING)
    @Column(name = "failure_policy", nullable = false, length = 30)
    private DependencyFailurePolicy failurePolicy;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public SchedulingPolicyType getSchedulingPolicy() {
        return schedulingPolicy;
    }

    public void setSchedulingPolicy(SchedulingPolicyType schedulingPolicy) {
        this.schedulingPolicy = schedulingPolicy;
    }

    public double getPriorityWeight() {
        return priorityWeight;
    }

    public void setPriorityWeight(double priorityWeight) {
        this.priorityWeight = priorityWeight;
    }

    public double getAgingRatePerSecond() {
        return agingRatePerSecond;
    }

    public void setAgingRatePerSecond(double agingRatePerSecond) {
        this.agingRatePerSecond = agingRatePerSecond;
    }

    public double getDeadlineUrgencyWeight() {
        return deadlineUrgencyWeight;
    }

    public void setDeadlineUrgencyWeight(double deadlineUrgencyWeight) {
        this.deadlineUrgencyWeight = deadlineUrgencyWeight;
    }

    public long getDeadlineWindowMs() {
        return deadlineWindowMs;
    }

    public void setDeadlineWindowMs(long deadlineWindowMs) {
        this.deadlineWindowMs = deadlineWindowMs;
    }

    public int getWorkerCount() {
        return workerCount;
    }

    public void setWorkerCount(int workerCount) {
        this.workerCount = workerCount;
    }

    public DependencyFailurePolicy getFailurePolicy() {
        return failurePolicy;
    }

    public void setFailurePolicy(DependencyFailurePolicy failurePolicy) {
        this.failurePolicy = failurePolicy;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }

    public long getVersion() {
        return version;
    }

    public void setVersion(long version) {
        this.version = version;
    }
}
