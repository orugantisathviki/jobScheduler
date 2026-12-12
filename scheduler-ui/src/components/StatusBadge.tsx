import type { JobStatus } from '../types/job';
import type { WorkerState } from '../types/monitoring';

const JOB_STATUS_CLASSES: Record<JobStatus, string> = {
  CREATED: 'bg-slate-100 text-slate-700 border-slate-200',
  WAITING: 'bg-amber-50 text-amber-800 border-amber-200',
  READY: 'bg-sky-50 text-sky-800 border-sky-200',
  RUNNING: 'bg-indigo-50 text-indigo-800 border-indigo-200',
  COMPLETED: 'bg-emerald-50 text-emerald-800 border-emerald-200',
  FAILED: 'bg-rose-50 text-rose-800 border-rose-200',
  CANCELLED: 'bg-zinc-100 text-zinc-700 border-zinc-300',
};

const WORKER_STATE_CLASSES: Record<WorkerState, string> = {
  IDLE: 'bg-emerald-50 text-emerald-800 border-emerald-200',
  BUSY: 'bg-indigo-50 text-indigo-800 border-indigo-200',
};

export function JobStatusBadge({ status }: { status: JobStatus }) {
  return (
    <span
      className={`inline-flex items-center rounded-md border px-2 py-0.5 text-xs font-medium ${JOB_STATUS_CLASSES[status]}`}
    >
      {status}
    </span>
  );
}

export function WorkerStateBadge({ state }: { state: WorkerState }) {
  return (
    <span
      className={`inline-flex items-center rounded-md border px-2 py-0.5 text-xs font-medium ${WORKER_STATE_CLASSES[state]}`}
    >
      {state}
    </span>
  );
}
