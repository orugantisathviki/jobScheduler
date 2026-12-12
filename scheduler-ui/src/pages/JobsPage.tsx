import { Ban, PlusCircle, RefreshCw, RotateCcw, Trash2 } from 'lucide-react';
import { useCallback, useEffect, useState } from 'react';
import { Link } from 'react-router-dom';
import { ConfirmDialog } from '../components/ConfirmDialog';
import { EmptyState, ErrorBanner, LoadingState } from '../components/StateBanner';
import { JobStatusBadge } from '../components/StatusBadge';
import { jobService } from '../services/jobService';
import { ApiClientError } from '../types/api';
import type { JobResponse, JobStatus, PagedResponse } from '../types/job';
import { formatTimestamp } from '../utils/format';

const STATUS_OPTIONS: Array<JobStatus | ''> = [
  '',
  'CREATED',
  'WAITING',
  'READY',
  'RUNNING',
  'COMPLETED',
  'FAILED',
  'CANCELLED',
];

const PAGE_SIZE = 10;

const EMPTY_PAGE: PagedResponse<JobResponse> = {
  content: [],
  page: 0,
  size: PAGE_SIZE,
  totalElements: 0,
  totalPages: 0,
  first: true,
  last: true,
};

export function JobsPage() {
  const [pageData, setPageData] = useState<PagedResponse<JobResponse>>(EMPTY_PAGE);
  const [statusFilter, setStatusFilter] = useState<JobStatus | ''>('');
  const [jobTypeFilter, setJobTypeFilter] = useState('');
  const [page, setPage] = useState(0);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [actionBusy, setActionBusy] = useState(false);

  const [pendingAction, setPendingAction] = useState<{
    kind: 'cancel' | 'delete';
    job: JobResponse;
  } | null>(null);

  const loadJobs = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      const response = await jobService.listJobsPaged({
        status: statusFilter,
        jobType: jobTypeFilter,
        page,
        size: PAGE_SIZE,
      });
      setPageData(response);
    } catch (err) {
      setError(err instanceof ApiClientError ? err.message : 'Failed to load jobs');
    } finally {
      setLoading(false);
    }
  }, [statusFilter, jobTypeFilter, page]);

  const jobs = pageData.content;

  useEffect(() => {
    void loadJobs();
  }, [loadJobs]);

  const handleRetry = async (jobId: string) => {
    setActionBusy(true);
    setError(null);
    try {
      await jobService.retryJob(jobId, { reason: 'Retried via UI' });
      await loadJobs();
    } catch (err) {
      setError(err instanceof ApiClientError ? err.message : 'Retry request failed');
    } finally {
      setActionBusy(false);
    }
  };

  const confirmPendingAction = async () => {
    if (!pendingAction) {
      return;
    }
    setActionBusy(true);
    setError(null);
    try {
      if (pendingAction.kind === 'cancel') {
        await jobService.cancelJob(pendingAction.job.id, { reason: 'Cancelled via UI' });
      } else {
        await jobService.deleteJob(pendingAction.job.id);
      }
      setPendingAction(null);
      await loadJobs();
    } catch (err) {
      setError(err instanceof ApiClientError ? err.message : 'Operation failed');
      setPendingAction(null);
    } finally {
      setActionBusy(false);
    }
  };

  return (
    <div className="space-y-5">
      <div className="flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
        <div>
          <h1 className="text-xl font-semibold text-slate-900">Jobs</h1>
          <p className="text-sm text-slate-500">Filter, inspect, retry, cancel, or delete accessible jobs.</p>
        </div>
        <Link
          to="/jobs/new"
          className="inline-flex items-center gap-1.5 self-start rounded-lg bg-slate-900 px-3.5 py-2 text-xs font-medium text-white hover:bg-slate-800"
        >
          <PlusCircle className="h-3.5 w-3.5" aria-hidden="true" />
          <span>Submit Job</span>
        </Link>
      </div>

      {/* Filters */}
      <div className="flex flex-wrap items-end gap-3 rounded-xl border border-slate-200 bg-white p-4 shadow-sm">
        <div>
          <label htmlFor="filter-status" className="block text-xs font-medium text-slate-600">
            Status
          </label>
          <select
            id="filter-status"
            value={statusFilter}
            onChange={(e) => {
              setPage(0);
              setStatusFilter(e.target.value as JobStatus | '');
            }}
            className="mt-1 rounded-lg border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          >
            {STATUS_OPTIONS.map((opt) => (
              <option key={opt || 'ALL'} value={opt}>
                {opt || 'All statuses'}
              </option>
            ))}
          </select>
        </div>

        <div className="min-w-[180px] flex-1 sm:flex-none">
          <label htmlFor="filter-job-type" className="block text-xs font-medium text-slate-600">
            Job Type
          </label>
          <input
            id="filter-job-type"
            type="text"
            value={jobTypeFilter}
            onChange={(e) => {
              setPage(0);
              setJobTypeFilter(e.target.value);
            }}
            placeholder="e.g. NOOP, ECHO"
            className="mt-1 w-full rounded-lg border border-slate-300 px-3 py-1.5 text-sm text-slate-900"
          />
        </div>

        <button
          type="button"
          onClick={() => void loadJobs()}
          className="inline-flex items-center gap-1.5 rounded-lg border border-slate-300 bg-white px-3 py-1.5 text-sm font-medium text-slate-700 hover:bg-slate-50"
        >
          <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
          <span>Refresh</span>
        </button>
      </div>

      {error && <ErrorBanner message={error} />}

      {loading ? (
        <LoadingState message="Loading jobs…" />
      ) : jobs.length === 0 ? (
        <EmptyState
          title="No matching jobs"
          description={
            statusFilter || jobTypeFilter
              ? 'Try clearing your status or job type filters.'
              : 'Submit a job to get started.'
          }
        />
      ) : (
        <div className="overflow-hidden rounded-xl border border-slate-200 bg-white shadow-sm">
          <div className="overflow-x-auto">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-medium uppercase tracking-wide text-slate-500">
                <tr>
                  <th className="px-4 py-3">Job</th>
                  <th className="px-4 py-3">Type</th>
                  <th className="px-4 py-3">Priority</th>
                  <th className="px-4 py-3">Status</th>
                  <th className="px-4 py-3">Retries</th>
                  <th className="px-4 py-3">Submitted</th>
                  <th className="px-4 py-3 text-right">Actions</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-slate-100">
                {jobs.map((job) => {
                  const isTerminal = job.status === 'COMPLETED' || job.status === 'CANCELLED';
                  const canCancel = !isTerminal;
                  const canRetry = job.status === 'FAILED';
                  const canDelete = job.status !== 'RUNNING';
                  return (
                    <tr key={job.id} className="hover:bg-slate-50">
                      <td className="px-4 py-3">
                        <Link
                          to={`/jobs/${job.id}`}
                          className="font-medium text-slate-900 hover:underline"
                        >
                          {job.name}
                        </Link>
                        <p className="font-mono text-xs text-slate-400">{job.id}</p>
                      </td>
                      <td className="px-4 py-3 font-mono text-xs text-slate-700">{job.jobType}</td>
                      <td className="px-4 py-3 tabular-nums text-slate-700">{job.priority}</td>
                      <td className="px-4 py-3">
                        <JobStatusBadge status={job.status} />
                      </td>
                      <td className="px-4 py-3 tabular-nums text-xs text-slate-600">
                        {job.retryCount} / {job.maxRetries}
                      </td>
                      <td className="px-4 py-3 text-xs text-slate-500">
                        {formatTimestamp(job.submittedAt)}
                      </td>
                      <td className="px-4 py-3 text-right">
                        <div className="inline-flex items-center gap-1.5">
                          {canRetry && (
                            <button
                              type="button"
                              disabled={actionBusy}
                              onClick={() => void handleRetry(job.id)}
                              className="inline-flex items-center gap-1 rounded-md border border-slate-300 bg-white px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-50 disabled:opacity-50"
                            >
                              <RotateCcw className="h-3 w-3" aria-hidden="true" />
                              <span>Retry</span>
                            </button>
                          )}
                          {canCancel && (
                            <button
                              type="button"
                              disabled={actionBusy}
                              onClick={() => setPendingAction({ kind: 'cancel', job })}
                              className="inline-flex items-center gap-1 rounded-md border border-amber-300 bg-amber-50 px-2.5 py-1 text-xs font-medium text-amber-800 hover:bg-amber-100 disabled:opacity-50"
                            >
                              <Ban className="h-3 w-3" aria-hidden="true" />
                              <span>Cancel</span>
                            </button>
                          )}
                          {canDelete && (
                            <button
                              type="button"
                              disabled={actionBusy}
                              onClick={() => setPendingAction({ kind: 'delete', job })}
                              className="inline-flex items-center gap-1 rounded-md border border-rose-200 bg-rose-50 px-2.5 py-1 text-xs font-medium text-rose-700 hover:bg-rose-100 disabled:opacity-50"
                            >
                              <Trash2 className="h-3 w-3" aria-hidden="true" />
                              <span>Delete</span>
                            </button>
                          )}
                        </div>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>

          <div className="flex items-center justify-between border-t border-slate-200 px-4 py-3 text-xs text-slate-600">
            <span>
              Page {pageData.page + 1} of {Math.max(1, pageData.totalPages)} · {pageData.totalElements}{' '}
              total jobs
            </span>
            <div className="flex gap-2">
              <button
                type="button"
                disabled={pageData.first}
                onClick={() => setPage((p) => Math.max(0, p - 1))}
                className="rounded-md border border-slate-300 px-3 py-1 font-medium text-slate-700 hover:bg-slate-50 disabled:opacity-40"
              >
                Previous
              </button>
              <button
                type="button"
                disabled={pageData.last}
                onClick={() => setPage((p) => p + 1)}
                className="rounded-md border border-slate-300 px-3 py-1 font-medium text-slate-700 hover:bg-slate-50 disabled:opacity-40"
              >
                Next
              </button>
            </div>
          </div>
        </div>
      )}

      <ConfirmDialog
        open={pendingAction !== null}
        title={pendingAction?.kind === 'cancel' ? 'Cancel job execution?' : 'Delete job record?'}
        description={
          pendingAction?.kind === 'cancel'
            ? `Cancelling "${pendingAction.job.name}" will stop pending or cooperative execution and cascade cancellation to dependent jobs.`
            : `Deleting "${pendingAction?.job.name ?? ''}" removes it from active job queries.`
        }
        confirmLabel={pendingAction?.kind === 'cancel' ? 'Cancel Job' : 'Delete Job'}
        busy={actionBusy}
        onConfirm={() => void confirmPendingAction()}
        onCancel={() => setPendingAction(null)}
      />
    </div>
  );
}
