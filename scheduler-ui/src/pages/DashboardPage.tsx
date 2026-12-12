import {
  CheckCircle2,
  Clock,
  Layers,
  PlayCircle,
  PlusCircle,
  RefreshCw,
  Timer,
  XCircle,
} from 'lucide-react';
import { useCallback, useEffect, useMemo, useState } from 'react';
import { Link } from 'react-router-dom';
import { Bar, BarChart, CartesianGrid, ResponsiveContainer, Tooltip, XAxis, YAxis } from 'recharts';
import { StatCard } from '../components/StatCard';
import { EmptyState, ErrorBanner, LoadingState } from '../components/StateBanner';
import { JobStatusBadge } from '../components/StatusBadge';
import { useAuth } from '../context/AuthContext';
import { jobService } from '../services/jobService';
import { ApiClientError } from '../types/api';
import type { JobResponse, JobSummaryResponse } from '../types/job';
import { formatTimestamp } from '../utils/format';

const EMPTY_SUMMARY: JobSummaryResponse = {
  totalJobs: 0,
  created: 0,
  waiting: 0,
  ready: 0,
  running: 0,
  completed: 0,
  failed: 0,
  cancelled: 0,
};

export function DashboardPage() {
  const { isAdmin } = useAuth();
  const [summary, setSummary] = useState<JobSummaryResponse>(EMPTY_SUMMARY);
  const [recentJobs, setRecentJobs] = useState<JobResponse[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  const loadDashboard = useCallback(async () => {
    setError(null);
    setLoading(true);
    try {
      const [summaryRes, recentRes] = await Promise.all([
        jobService.getSummary(),
        jobService.listJobsPaged({ page: 0, size: 8 }),
      ]);
      setSummary(summaryRes);
      setRecentJobs(recentRes.content);
    } catch (err) {
      setError(err instanceof ApiClientError ? err.message : 'Failed to load dashboard jobs');
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadDashboard();
  }, [loadDashboard]);

  const chartData = useMemo(
    () => [
      { status: 'Created', count: summary.created },
      { status: 'Waiting', count: summary.waiting },
      { status: 'Ready', count: summary.ready },
      { status: 'Running', count: summary.running },
      { status: 'Completed', count: summary.completed },
      { status: 'Failed', count: summary.failed },
      { status: 'Cancelled', count: summary.cancelled },
    ],
    [summary]
  );

  return (
    <div className="space-y-6">
      <div className="flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
        <div>
          <h1 className="text-xl font-semibold text-slate-900">
            {isAdmin ? 'Scheduler Overview' : 'My Job Dashboard'}
          </h1>
          <p className="text-sm text-slate-500">
            {isAdmin
              ? 'Aggregated database totals across all users and legacy ownerless jobs.'
              : 'Aggregated database totals and recent executions for your own jobs.'}
          </p>
        </div>

        <div className="flex items-center gap-2.5">
          <button
            type="button"
            onClick={() => void loadDashboard()}
            className="inline-flex items-center gap-1.5 rounded-lg border border-slate-300 bg-white px-3 py-2 text-xs font-medium text-slate-700 hover:bg-slate-50"
          >
            <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
            <span>Refresh</span>
          </button>
          <Link
            to="/jobs/new"
            className="inline-flex items-center gap-1.5 rounded-lg bg-slate-900 px-3.5 py-2 text-xs font-medium text-white hover:bg-slate-800"
          >
            <PlusCircle className="h-3.5 w-3.5" aria-hidden="true" />
            <span>Submit Job</span>
          </Link>
        </div>
      </div>

      {error && <ErrorBanner message={error} />}

      {loading ? (
        <LoadingState message="Fetching aggregated statistics from scheduler backend…" />
      ) : (
        <>
          <div className="grid grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-4">
            <StatCard label="Total Submitted Jobs" value={summary.totalJobs} icon={Layers} />
            <StatCard
              label="Created"
              value={summary.created}
              icon={Clock}
            />
            <StatCard
              label="Waiting"
              value={summary.waiting}
              icon={Timer}
              tone="warning"
            />
            <StatCard label="Ready" value={summary.ready} icon={Clock} tone="info" />
            <StatCard label="Running" value={summary.running} icon={PlayCircle} tone="info" />
            <StatCard label="Completed" value={summary.completed} icon={CheckCircle2} tone="success" />
            <StatCard label="Failed" value={summary.failed} icon={XCircle} tone="danger" />
            <StatCard label="Cancelled" value={summary.cancelled} icon={XCircle} />
          </div>

          <div className="grid grid-cols-1 gap-6 lg:grid-cols-5">
            <section className="rounded-xl border border-slate-200 bg-white p-5 shadow-sm lg:col-span-2">
              <h2 className="text-sm font-semibold text-slate-900">Job Status Distribution</h2>
              <p className="mt-0.5 text-xs text-slate-500">Live PostgreSQL counts by lifecycle status</p>
              <div className="mt-4 h-64 w-full">
                <ResponsiveContainer width="100%" height="100%">
                  <BarChart data={chartData} margin={{ top: 8, right: 8, left: -16, bottom: 0 }}>
                    <CartesianGrid strokeDasharray="3 3" stroke="#e2e8f0" />
                    <XAxis dataKey="status" tick={{ fontSize: 11, fill: '#475569' }} />
                    <YAxis allowDecimals={false} tick={{ fontSize: 11, fill: '#475569' }} />
                    <Tooltip />
                    <Bar dataKey="count" fill="#0f172a" radius={[4, 4, 0, 0]} />
                  </BarChart>
                </ResponsiveContainer>
              </div>
            </section>

            <section className="rounded-xl border border-slate-200 bg-white p-5 shadow-sm lg:col-span-3">
              <div className="flex items-center justify-between">
                <div>
                  <h2 className="text-sm font-semibold text-slate-900">Recent Jobs</h2>
                  <p className="mt-0.5 text-xs text-slate-500">Most recently submitted jobs</p>
                </div>
                <Link to="/jobs" className="text-xs font-medium text-slate-700 hover:text-slate-900">
                  View all →
                </Link>
              </div>

              {recentJobs.length === 0 ? (
                <div className="mt-4">
                  <EmptyState
                    title="No jobs submitted yet"
                    description="Create a job to observe scheduling priority, dependency release, and worker execution."
                    action={
                      <Link
                        to="/jobs/new"
                        className="rounded-lg bg-slate-900 px-3.5 py-2 text-xs font-medium text-white hover:bg-slate-800"
                      >
                        Submit your first job
                      </Link>
                    }
                  />
                </div>
              ) : (
                <div className="mt-4 overflow-x-auto">
                  <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
                    <thead>
                      <tr className="text-xs font-medium uppercase tracking-wide text-slate-500">
                        <th className="py-2 pr-3">Name</th>
                        <th className="px-3 py-2">Type</th>
                        <th className="px-3 py-2">Status</th>
                        <th className="px-3 py-2">Submitted</th>
                      </tr>
                    </thead>
                    <tbody className="divide-y divide-slate-100">
                      {recentJobs.map((job) => (
                        <tr key={job.id} className="hover:bg-slate-50">
                          <td className="py-2.5 pr-3">
                            <Link
                              to={`/jobs/${job.id}`}
                              className="font-medium text-slate-900 hover:underline"
                            >
                              {job.name}
                            </Link>
                            <p className="font-mono text-xs text-slate-400">{job.id.slice(0, 8)}…</p>
                          </td>
                          <td className="px-3 py-2.5 font-mono text-xs text-slate-600">{job.jobType}</td>
                          <td className="px-3 py-2.5">
                            <JobStatusBadge status={job.status} />
                          </td>
                          <td className="px-3 py-2.5 text-xs text-slate-500">
                            {formatTimestamp(job.submittedAt)}
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}
            </section>
          </div>
        </>
      )}
    </div>
  );
}
