export type JobStatus =
  | 'CREATED'
  | 'WAITING'
  | 'READY'
  | 'RUNNING'
  | 'COMPLETED'
  | 'FAILED'
  | 'CANCELLED';

export type RetryDecision =
  | 'NOT_APPLICABLE'
  | 'SCHEDULED_RETRY'
  | 'EXHAUSTED_RETRIES'
  | 'NON_RETRYABLE_ERROR';

export type SchedulingPolicyType = 'FCFS' | 'SJF' | 'PRIORITY' | 'HYBRID';

export interface JobResponse {
  id: string;
  ownerId: string | null;
  name: string;
  jobType: string;
  payload: string;
  status: JobStatus;
  priority: number;
  estimatedDurationMs: number;
  submittedAt: string;
  scheduledAt: string;
  deadline: string | null;
  startedAt: string | null;
  completedAt: string | null;
  retryCount: number;
  maxRetries: number;
  timeoutMs: number;
  dependencyIds: string[];
  lastError: string | null;
}

export interface CreateJobRequest {
  name: string;
  jobType: string;
  payload?: string;
  priority?: number;
  estimatedDurationMs?: number;
  scheduledAt?: string;
  deadline?: string;
  dependencyIds?: string[];
  maxRetries?: number;
  timeoutMs?: number;
}

export interface JobActionRequest {
  reason?: string;
}

export interface JobExecutionAttemptResponse {
  attemptNumber: number;
  retry: boolean;
  workerId: string;
  startedAt: string;
  finishedAt: string;
  durationMs: number;
  outcomeStatus: JobStatus;
  timedOut: boolean;
  failureReason: string | null;
  retryDecision: RetryDecision;
  nextRetryAt: string | null;
}

export interface JobSummaryResponse {
  totalJobs: number;
  created: number;
  waiting: number;
  ready: number;
  running: number;
  completed: number;
  failed: number;
  cancelled: number;
}

export interface PagedResponse<T> {
  content: T[];
  page: number;
  size: number;
  totalElements: number;
  totalPages: number;
  first: boolean;
  last: boolean;
}
