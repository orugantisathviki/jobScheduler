import type { JobResponse, SchedulingPolicyType } from './job';

export type WorkerState = 'IDLE' | 'BUSY';

export interface WorkerSnapshotResponse {
  workerId: string;
  state: WorkerState;
  currentJobId: string | null;
  busySince: string | null;
  completedCount: number;
  failedCount: number;
  cancelledCount: number;
}

export interface WorkersOverviewResponse {
  totalWorkers: number;
  availableWorkers: number;
  activeWorkers: number;
  utilization: number;
  workers: WorkerSnapshotResponse[];
}

export interface MonitoringQueueResponse {
  activePolicy: SchedulingPolicyType;
  readyQueueSize: number;
  waitingQueueSize: number;
  capturedAt: string;
  readyJobs: JobResponse[];
}

export interface MonitoringSummaryResponse {
  capturedAt: string;
  activePolicy: SchedulingPolicyType;
  engineRunning: boolean;
  cumulative: {
    submittedJobs: number;
    completedJobs: number;
    failedJobs: number;
    cancelledJobs: number;
    retriedJobs: number;
    timedOutJobs: number;
  };
  current: {
    readyQueueSize: number;
    waitingQueueSize: number;
    activeWorkers: number;
    availableWorkers: number;
    totalWorkers: number;
    workerUtilization: number;
  };
}

export interface MonitoringMetricsResponse {
  capturedAt: string;
  activePolicy: SchedulingPolicyType;
  cumulative: {
    submittedJobs: number;
    completedJobs: number;
    failedJobs: number;
    cancelledJobs: number;
    retriedJobs: number;
    timedOutJobs: number;
    executionAttemptsRecorded: number;
    averageExecutionDurationMs: number;
    maxExecutionDurationMs: number;
    queueWaitSamplesRecorded: number;
    averageQueueWaitDurationMs: number;
    maxQueueWaitDurationMs: number;
  };
  current: {
    readyQueueSize: number;
    waitingQueueSize: number;
    activeWorkers: number;
    availableWorkers: number;
    totalWorkers: number;
    workerUtilization: number;
  };
}

export interface SwitchPolicyRequest {
  policy: SchedulingPolicyType;
  priorityWeight?: number;
  agingRatePerSecond?: number;
  deadlineUrgencyWeight?: number;
  deadlineWindowMs?: number;
}

export interface ActuatorHealthResponse {
  status: string;
  components?: Record<string, { status: string }>;
}
