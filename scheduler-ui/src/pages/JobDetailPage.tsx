import { ArrowLeft, Ban, RefreshCw, RotateCcw, Trash2 } from 'lucide-react';
import { useCallback, useEffect, useState } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { ConfirmDialog } from '../components/ConfirmDialog';
import { EmptyState, ErrorBanner, LoadingState } from '../components/StateBanner';
import { JobStatusBadge } from '../components/StatusBadge';
import { jobService } from '../services/jobService';
import { ApiClientError } from '../types/api';
import type { JobExecutionAttemptResponse, JobResponse } from '../types/job';
import { formatDurationMs, formatTimestamp } from '../utils/format';

export function JobDetailPage() {
  const { id } = useParams<{ id: string }>();
  const navigate = useNavigate();

  const [job, setJob] = useState<JobResponse | null>(null);
  const [attempts, setAttempts] = useState<JobExecutionAttemptResponse[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [confirmAction, setConfirmAction] = useState<'cancel' | 'delete' | null>(null);

  const loadDetails = useCallback(async () => {
    if (!id) {
      return;
    }
    setLoading(true);
    setError(null);
    try {
      const [jobData, attemptData] = await Promise.all([
        jobService.getJob(id),
        jobService.getExecutions(id),
      ]);
      setJob(jobData);
      setAttempts(attemptData);
    } catch (err) {
      setError(err instanceof ApiClientError ? err.message : 'Unable to load job details');
      setJob(null);
    } finally {
      setLoading(false);
    }
  }, [id]);

  useEffect(() => {
    void loadDetails();
  }, [loadDetails]);

  const handleRetry = async () => {
    if (!id) {
      return;
    }
    setBusy(true);
    setError(null);
    try {
      await jobService.retryJob(id, { reason: 'Manual retry from job detail view' });
      await loadDetails();
    } catch (err) {
      setError(err instanceof ApiClientError ? err.message : 'Retry failed');
    } finally {
      setBusy(false);
    }
  };

  const handleConfirm = async () => {
    if (!id || !confirmAction) {
      return;
    }
    setBusy(true);
    setError(null);
    try {
      if (confirmAction === 'cancel') {
        await jobService.cancelJob(id, { reason: 'Cancelled from job detail view' });
        setConfirmAction(null);
        await loadDetails();
      } else {
        await jobService.deleteJob(id);
        setConfirmAction(null);
        navigate('/jobs', { replace: true });
      }
    } catch (err) {
      setError(err instanceof ApiClientError ? err.message : 'Action failed');
      setConfirmAction(null);
    } finally {
      setBusy(false);
    }
  };

  if (loading) {
    return <LoadingState message="Loading job details and attempt history…" />;
  }

  if (!job) {
    return (
      <div className="space-y-4">
        <Link
          to="/jobs"
          className="inline-flex items-center gap-1.5 text-xs font-medium text-slate-600 hover:text-slate-900"
        >
          <ArrowLeft className="h-3.5 w-3.5" aria-hidden="true" />
          <span>Back to Jobs</span>
        </Link>
        {error ? <ErrorBanner message={error} /> : <EmptyState title="Job not found" description="" />}
      </div>
    );
  }

  const isTerminal = job.status === 'COMPLETED' || job.status === 'CANCELLED';

  return (
    <div className="space-y-6">
      <div className="flex flex-col gap-3 sm:flex-row sm:items-start sm:justify-between">
        <div>
          <Link
            to="/jobs"
            className="inline-flex items-center gap-1.5 text-xs font-medium text-slate-600 hover:text-slate-900"
          >
            <ArrowLeft className="h-3.5 w-3.5" aria-hidden="true" />
            <span>Back to Jobs</span>
          </Link>
          <div className="mt-2 flex flex-wrap items-center gap-3">
            <h1 className="text-xl font-semibold text-slate-900">{job.name}</h1>
            <JobStatusBadge status={job.status} />
          </div>
          <p className="mt-0.5 font-mono text-xs text-slate-500">{job.id}</p>
        </div>

        <div className="flex flex-wrap items-center gap-2">
          <button
            type="button"
            onClick={() => void loadDetails()}
            className="inline-flex items-center gap-1.5 rounded-lg border border-slate-300 bg-white px-3 py-1.5 text-xs font-medium text-slate-700 hover:bg-slate-50"
          >
            <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
            <span>Refresh</span>
          </button>
          {job.status === 'FAILED' && (
            <button
              type="button"
              disabled={busy}
              onClick={() => void handleRetry()}
              className="inline-flex items-center gap-1.5 rounded-lg bg-slate-900 px-3 py-1.5 text-xs font-medium text-white hover:bg-slate-800 disabled:opacity-50"
            >
              <RotateCcw className="h-3.5 w-3.5" aria-hidden="true" />
              <span>Retry Job</span>
            </button>
          )}
          {!isTerminal && (
            <button
              type="button"
              disabled={busy}
              onClick={() => setConfirmAction('cancel')}
              className="inline-flex items-center gap-1.5 rounded-lg border border-amber-300 bg-amber-50 px-3 py-1.5 text-xs font-medium text-amber-800 hover:bg-amber-100 disabled:opacity-50"
            >
              <Ban className="h-3.5 w-3.5" aria-hidden="true" />
              <span>Cancel</span>
            </button>
          )}
          {job.status !== 'RUNNING' && (
            <button
              type="button"
              disabled={busy}
              onClick={() => setConfirmAction('delete')}
              className="inline-flex items-center gap-1.5 rounded-lg border border-rose-200 bg-rose-50 px-3 py-1.5 text-xs font-medium text-rose-700 hover:bg-rose-100 disabled:opacity-50"
            >
              <Trash2 className="h-3.5 w-3.5" aria-hidden="true" />
              <span>Delete</span>
            </button>
          )}
        </div>
      </div>

      {error && <ErrorBanner message={error} />}

      {job.lastError && (
        <div
          role="alert"
          className="rounded-xl border border-rose-200 bg-rose-50 p-4 text-sm text-rose-900"
        >
          <p className="font-semibold">Latest Failure Reason</p>
          <p className="mt-1 whitespace-pre-wrap break-words font-mono text-xs text-rose-800">
            {job.lastError}
          </p>
        </div>
      )}

      {/* Metadata grid */}
      <section className="rounded-xl border border-slate-200 bg-white p-5 shadow-sm">
        <h2 className="text-sm font-semibold text-slate-900">Job Configuration & Lifecycle</h2>
        <dl className="mt-4 grid grid-cols-1 gap-4 text-sm sm:grid-cols-2 lg:grid-cols-4">
          <div>
            <dt className="text-xs text-slate-500">Job Type</dt>
            <dd className="mt-0.5 font-mono text-slate-900">{job.jobType}</dd>
          </div>
          <div>
            <dt className="text-xs text-slate-500">Owner ID</dt>
            <dd className="mt-0.5 font-mono text-xs text-slate-700">
              {job.ownerId ?? 'Ownerless (System)'}
            </dd>
          </div>
          <div>
            <dt className="text-xs text-slate-500">Priority / Est. Duration</dt>
            <dd className="mt-0.5 text-slate-900">
              {job.priority} · {formatDurationMs(job.estimatedDurationMs)}
            </dd>
          </div>
          <div>
            <dt className="text-xs text-slate-500">Retries / Timeout</dt>
            <dd className="mt-0.5 text-slate-900">
              {job.retryCount} / {job.maxRetries} · {formatDurationMs(job.timeoutMs)}
            </dd>
          </div>
          <div>
            <dt className="text-xs text-slate-500">Submitted At</dt>
            <dd className="mt-0.5 text-xs text-slate-700">{formatTimestamp(job.submittedAt)}</dd>
          </div>
          <div>
            <dt className="text-xs text-slate-500">Scheduled At</dt>
            <dd className="mt-0.5 text-xs text-slate-700">{formatTimestamp(job.scheduledAt)}</dd>
          </div>
          <div>
            <dt className="text-xs text-slate-500">Started At</dt>
            <dd className="mt-0.5 text-xs text-slate-700">{formatTimestamp(job.startedAt)}</dd>
          </div>
          <div>
            <dt className="text-xs text-slate-500">Completed At</dt>
            <dd className="mt-0.5 text-xs text-slate-700">{formatTimestamp(job.completedAt)}</dd>
          </div>
        </dl>

        {job.dependencyIds.length > 0 && (
          <div className="mt-5 border-t border-slate-100 pt-4">
            <h3 className="text-xs font-medium uppercase tracking-wide text-slate-500">
              Prerequisite Dependencies ({job.dependencyIds.length})
            </h3>
            <div className="mt-2 flex flex-wrap gap-2">
              {job.dependencyIds.map((depId) => (
                <Link
                  key={depId}
                  to={`/jobs/${depId}`}
                  className="rounded-md border border-slate-200 bg-slate-50 px-2.5 py-1 font-mono text-xs text-slate-700 hover:bg-slate-100"
                >
                  {depId}
                </Link>
              ))}
            </div>
          </div>
        )}

        <div className="mt-5 border-t border-slate-100 pt-4">
          <h3 className="text-xs font-medium uppercase tracking-wide text-slate-500">Payload</h3>
          <pre className="mt-2 max-h-40 overflow-auto whitespace-pre-wrap break-words rounded-lg bg-slate-50 p-3 font-mono text-xs text-slate-800">
            {job.payload ? job.payload : '(empty)'}
          </pre>
        </div>
      </section>

      {/* Execution Attempts */}
      <section className="rounded-xl border border-slate-200 bg-white p-5 shadow-sm">
        <h2 className="text-sm font-semibold text-slate-900">
          Execution Attempts ({attempts.length})
        </h2>

        {attempts.length === 0 ? (
          <div className="mt-4">
            <EmptyState
              title="No execution attempts yet"
              description="Execution attempt history will appear once a worker claims this job."
            />
          </div>
        ) : (
          <div className="mt-4 overflow-x-auto">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-medium uppercase tracking-wide text-slate-500">
                <tr>
                  <th className="px-3 py-2">#</th>
                  <th className="px-3 py-2">Worker</th>
                  <th className="px-3 py-2">Outcome</th>
                  <th className="px-3 py-2">Duration</th>
                  <th className="px-3 py-2">Retry Decision</th>
                  <th className="px-3 py-2">Started</th>
                  <th className="px-3 py-2">Failure Reason</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-slate-100">
                {attempts.map((attempt) => (
                  <tr key={attempt.attemptNumber}>
                    <td className="px-3 py-2.5 tabular-nums font-medium text-slate-900">
                      {attempt.attemptNumber}{' '}
                      {attempt.retry && (
                        <span className="ml-1 rounded bg-amber-100 px-1.5 py-0.5 text-[10px] font-medium text-amber-800">
                          RETRY
                        </span>
                      )}
                    </td>
                    <td className="px-3 py-2.5 font-mono text-xs text-slate-700">
                      {attempt.workerId}
                    </td>
                    <td className="px-3 py-2.5">
                      <JobStatusBadge status={attempt.outcomeStatus} />
                      {attempt.timedOut && (
                        <span className="ml-1.5 rounded bg-rose-100 px-1.5 py-0.5 text-[10px] font-medium text-rose-700">
                          TIMEOUT
                        </span>
                      )}
                    </td>
                    <td className="px-3 py-2.5 tabular-nums text-xs text-slate-700">
                      {formatDurationMs(attempt.durationMs)}
                    </td>
                    <td className="px-3 py-2.5 font-mono text-xs text-slate-600">
                      {attempt.retryDecision}
                    </td>
                    <td className="px-3 py-2.5 text-xs text-slate-500">
                      {formatTimestamp(attempt.startedAt)}
                    </td>
                    <td className="max-w-xs break-words px-3 py-2.5 font-mono text-xs text-rose-700">
                      {attempt.failureReason ?? '—'}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>

      <ConfirmDialog
        open={confirmAction !== null}
        title={confirmAction === 'cancel' ? 'Cancel this job?' : 'Delete this job?'}
        description={
          confirmAction === 'cancel'
            ? 'Cancelling will interrupt active execution if cooperative and cascade to dependents.'
            : 'Deleting soft-deletes the job record while retaining backend audit history.'
        }
        confirmLabel={confirmAction === 'cancel' ? 'Cancel Job' : 'Delete Job'}
        busy={busy}
        onConfirm={() => void handleConfirm()}
        onCancel={() => setConfirmAction(null)}
      />
    </div>
  );
}
