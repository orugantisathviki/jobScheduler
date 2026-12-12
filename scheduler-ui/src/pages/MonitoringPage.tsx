import {
  Activity,
  CheckCircle2,
  Clock,
  Cpu,
  Gauge,
  Layers,
  RefreshCw,
  Timer,
} from 'lucide-react';
import { useCallback, useEffect, useState } from 'react';
import { Link } from 'react-router-dom';
import { Bar, BarChart, CartesianGrid, ResponsiveContainer, Tooltip, XAxis, YAxis } from 'recharts';
import { StatCard } from '../components/StatCard';
import { EmptyState, ErrorBanner, LoadingState } from '../components/StateBanner';
import { WorkerStateBadge } from '../components/StatusBadge';
import { monitoringService } from '../services/monitoringService';
import { ApiClientError } from '../types/api';
import type {
  MonitoringMetricsResponse,
  MonitoringQueueResponse,
  MonitoringSummaryResponse,
  WorkersOverviewResponse,
} from '../types/monitoring';
import { formatDurationMs, formatPercent, formatTimestamp } from '../utils/format';

export function MonitoringPage() {
  const [summary, setSummary] = useState<MonitoringSummaryResponse | null>(null);
  const [workers, setWorkers] = useState<WorkersOverviewResponse | null>(null);
  const [queue, setQueue] = useState<MonitoringQueueResponse | null>(null);
  const [metrics, setMetrics] = useState<MonitoringMetricsResponse | null>(null);
  const [prometheusText, setPrometheusText] = useState<string | null>(null);
  const [showPrometheus, setShowPrometheus] = useState(false);

  const [autoRefresh, setAutoRefresh] = useState(false);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  const loadMonitoring = useCallback(async () => {
    setError(null);
    try {
      const [sumRes, workerRes, queueRes, metricsRes] = await Promise.all([
        monitoringService.getSummary(),
        monitoringService.getWorkers(),
        monitoringService.getQueue(),
        monitoringService.getMetrics(),
      ]);
      setSummary(sumRes);
      setWorkers(workerRes);
      setQueue(queueRes);
      setMetrics(metricsRes);
    } catch (err) {
      setError(
        err instanceof ApiClientError ? err.message : 'Failed to load scheduler monitoring metrics'
      );
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadMonitoring();
  }, [loadMonitoring]);

  useEffect(() => {
    if (!autoRefresh) {
      return;
    }
    const id = window.setInterval(() => {
      void loadMonitoring();
    }, 5_000);
    return () => window.clearInterval(id);
  }, [autoRefresh, loadMonitoring]);

  const loadPrometheus = async () => {
    if (showPrometheus) {
      setShowPrometheus(false);
      return;
    }
    try {
      const text = await monitoringService.getPrometheusMetrics();
      setPrometheusText(text);
      setShowPrometheus(true);
    } catch (err) {
      setError(err instanceof ApiClientError ? err.message : 'Failed to scrape Prometheus endpoint');
    }
  };

  if (loading && !summary) {
    return <LoadingState message="Loading live scheduler telemetry…" />;
  }

  const cumulativeChartData = summary
    ? [
        { metric: 'Completed', count: summary.cumulative.completedJobs },
        { metric: 'Failed', count: summary.cumulative.failedJobs },
        { metric: 'Retried', count: summary.cumulative.retriedJobs },
        { metric: 'Cancelled', count: summary.cumulative.cancelledJobs },
        { metric: 'Timed Out', count: summary.cumulative.timedOutJobs },
      ]
    : [];

  const liveCapacityData = summary
    ? [
        { item: 'Active Workers', count: summary.current.activeWorkers },
        { item: 'Available Workers', count: summary.current.availableWorkers },
        { item: 'Ready Queue', count: summary.current.readyQueueSize },
        { item: 'Waiting Queue', count: summary.current.waitingQueueSize },
      ]
    : [];

  return (
    <div className="space-y-6">
      <div className="flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
        <div>
          <h1 className="text-xl font-semibold text-slate-900">Scheduler Monitoring</h1>
          <p className="text-sm text-slate-500">
            Live worker pool, priority queues, Micrometer counters, and execution latency.
          </p>
        </div>

        <div className="flex flex-wrap items-center gap-2.5">
          <label className="inline-flex items-center gap-2 rounded-lg border border-slate-200 bg-white px-3 py-1.5 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={autoRefresh}
              onChange={(e) => setAutoRefresh(e.target.checked)}
              className="rounded border-slate-300"
            />
            <span>Auto-refresh (5s)</span>
          </label>
          <button
            type="button"
            onClick={() => void loadMonitoring()}
            className="inline-flex items-center gap-1.5 rounded-lg border border-slate-300 bg-white px-3 py-1.5 text-xs font-medium text-slate-700 hover:bg-slate-50"
          >
            <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
            <span>Refresh</span>
          </button>
          <button
            type="button"
            onClick={() => void loadPrometheus()}
            className="rounded-lg bg-slate-900 px-3 py-1.5 text-xs font-medium text-white hover:bg-slate-800"
          >
            {showPrometheus ? 'Hide Prometheus Scrape' : 'Inspect /actuator/prometheus'}
          </button>
        </div>
      </div>

      {error && <ErrorBanner message={error} />}

      {summary && metrics && workers && queue && (
        <>
          {/* Current State Gauges */}
          <div>
            <h2 className="mb-3 text-xs font-semibold uppercase tracking-wide text-slate-500">
              Current Runtime State · Policy: {summary.activePolicy}
            </h2>
            <div className="grid grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-4">
              <StatCard
                label="Worker Utilization"
                value={formatPercent(summary.current.workerUtilization)}
                subtitle={`${summary.current.activeWorkers} active / ${summary.current.availableWorkers} available (${summary.current.totalWorkers} total)`}
                icon={Gauge}
                tone="info"
              />
              <StatCard
                label="Ready Queue Size"
                value={summary.current.readyQueueSize}
                subtitle={`Policy: ${queue.activePolicy}`}
                icon={Layers}
              />
              <StatCard
                label="Waiting Queue Size"
                value={summary.current.waitingQueueSize}
                subtitle="Dependencies, schedule, or backoff"
                icon={Clock}
                tone="warning"
              />
              <StatCard
                label="Execution Duration (Avg)"
                value={formatDurationMs(metrics.cumulative.averageExecutionDurationMs)}
                subtitle={`Max ${formatDurationMs(metrics.cumulative.maxExecutionDurationMs)} (${metrics.cumulative.executionAttemptsRecorded} attempts)`}
                icon={Timer}
              />
            </div>
          </div>

          {/* Cumulative Lifecycle Counters */}
          <div>
            <h2 className="mb-3 text-xs font-semibold uppercase tracking-wide text-slate-500">
              Cumulative Counters (Since Engine Start)
            </h2>
            <div className="grid grid-cols-2 gap-4 sm:grid-cols-3 lg:grid-cols-6">
              <StatCard label="Submitted" value={summary.cumulative.submittedJobs} icon={Activity} />
              <StatCard
                label="Completed"
                value={summary.cumulative.completedJobs}
                icon={CheckCircle2}
                tone="success"
              />
              <StatCard
                label="Failed"
                value={summary.cumulative.failedJobs}
                icon={Cpu}
                tone="danger"
              />
              <StatCard
                label="Retried"
                value={summary.cumulative.retriedJobs}
                icon={RefreshCw}
                tone="warning"
              />
              <StatCard
                label="Cancelled"
                value={summary.cumulative.cancelledJobs}
                icon={Layers}
              />
              <StatCard
                label="Queue Wait (Avg)"
                value={formatDurationMs(metrics.cumulative.averageQueueWaitDurationMs)}
                subtitle={`Max ${formatDurationMs(metrics.cumulative.maxQueueWaitDurationMs)}`}
                icon={Clock}
              />
            </div>
          </div>

          {/* Charts */}
          <div className="grid grid-cols-1 gap-6 lg:grid-cols-2">
            <section className="rounded-xl border border-slate-200 bg-white p-5 shadow-sm">
              <h3 className="text-sm font-semibold text-slate-900">Cumulative Job Outcomes</h3>
              <p className="text-xs text-slate-500">Micrometer counters emitted post-commit</p>
              <div className="mt-4 h-64 w-full">
                <ResponsiveContainer width="100%" height="100%">
                  <BarChart data={cumulativeChartData} margin={{ top: 8, right: 8, left: -16, bottom: 0 }}>
                    <CartesianGrid strokeDasharray="3 3" stroke="#e2e8f0" />
                    <XAxis dataKey="metric" tick={{ fontSize: 11, fill: '#475569' }} />
                    <YAxis allowDecimals={false} tick={{ fontSize: 11, fill: '#475569' }} />
                    <Tooltip />
                    <Bar dataKey="count" fill="#0f172a" radius={[4, 4, 0, 0]} />
                  </BarChart>
                </ResponsiveContainer>
              </div>
            </section>

            <section className="rounded-xl border border-slate-200 bg-white p-5 shadow-sm">
              <h3 className="text-sm font-semibold text-slate-900">Worker & Queue Snapshot</h3>
              <p className="text-xs text-slate-500">Live point-in-time pool & queue capacity</p>
              <div className="mt-4 h-64 w-full">
                <ResponsiveContainer width="100%" height="100%">
                  <BarChart data={liveCapacityData} margin={{ top: 8, right: 8, left: -16, bottom: 0 }}>
                    <CartesianGrid strokeDasharray="3 3" stroke="#e2e8f0" />
                    <XAxis dataKey="item" tick={{ fontSize: 11, fill: '#475569' }} />
                    <YAxis allowDecimals={false} tick={{ fontSize: 11, fill: '#475569' }} />
                    <Tooltip />
                    <Bar dataKey="count" fill="#0284c7" radius={[4, 4, 0, 0]} />
                  </BarChart>
                </ResponsiveContainer>
              </div>
            </section>
          </div>

          {/* Workers Table */}
          <section className="rounded-xl border border-slate-200 bg-white p-5 shadow-sm">
            <h3 className="text-sm font-semibold text-slate-900">
              Worker Pool ({workers.activeWorkers} busy / {workers.totalWorkers} total)
            </h3>
            <div className="mt-3 overflow-x-auto">
              <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
                <thead className="bg-slate-50 text-xs font-medium uppercase tracking-wide text-slate-500">
                  <tr>
                    <th className="px-3 py-2">Worker</th>
                    <th className="px-3 py-2">State</th>
                    <th className="px-3 py-2">Current Job</th>
                    <th className="px-3 py-2">Busy Since</th>
                    <th className="px-3 py-2">Completed</th>
                    <th className="px-3 py-2">Failed</th>
                    <th className="px-3 py-2">Cancelled</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-slate-100">
                  {workers.workers.map((w) => (
                    <tr key={w.workerId}>
                      <td className="px-3 py-2.5 font-mono text-xs font-medium text-slate-900">
                        {w.workerId}
                      </td>
                      <td className="px-3 py-2.5">
                        <WorkerStateBadge state={w.state} />
                      </td>
                      <td className="px-3 py-2.5 font-mono text-xs text-slate-700">
                        {w.currentJobId ? (
                          <Link to={`/jobs/${w.currentJobId}`} className="hover:underline">
                            {w.currentJobId}
                          </Link>
                        ) : (
                          '—'
                        )}
                      </td>
                      <td className="px-3 py-2.5 text-xs text-slate-500">
                        {formatTimestamp(w.busySince)}
                      </td>
                      <td className="px-3 py-2.5 tabular-nums text-xs text-slate-700">
                        {w.completedCount}
                      </td>
                      <td className="px-3 py-2.5 tabular-nums text-xs text-slate-700">
                        {w.failedCount}
                      </td>
                      <td className="px-3 py-2.5 tabular-nums text-xs text-slate-700">
                        {w.cancelledCount}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </section>

          {/* Ready Queue Table */}
          <section className="rounded-xl border border-slate-200 bg-white p-5 shadow-sm">
            <h3 className="text-sm font-semibold text-slate-900">
              Ready Priority Queue ({queue.readyQueueSize})
            </h3>
            {queue.readyJobs.length === 0 ? (
              <div className="mt-3">
                <EmptyState
                  title="Ready queue is empty"
                  description="No jobs are currently waiting for a free worker slot."
                />
              </div>
            ) : (
              <div className="mt-3 overflow-x-auto">
                <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
                  <thead className="bg-slate-50 text-xs font-medium uppercase tracking-wide text-slate-500">
                    <tr>
                      <th className="px-3 py-2">Job</th>
                      <th className="px-3 py-2">Type</th>
                      <th className="px-3 py-2">Priority</th>
                      <th className="px-3 py-2">Submitted</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-slate-100">
                    {queue.readyJobs.map((job) => (
                      <tr key={job.id}>
                        <td className="px-3 py-2.5">
                          <Link
                            to={`/jobs/${job.id}`}
                            className="font-medium text-slate-900 hover:underline"
                          >
                            {job.name}
                          </Link>
                        </td>
                        <td className="px-3 py-2.5 font-mono text-xs text-slate-700">
                          {job.jobType}
                        </td>
                        <td className="px-3 py-2.5 tabular-nums text-xs text-slate-700">
                          {job.priority}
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

          {showPrometheus && prometheusText !== null && (
            <section className="rounded-xl border border-slate-200 bg-white p-5 shadow-sm">
              <h3 className="text-sm font-semibold text-slate-900">
                Prometheus Scrape Output (/actuator/prometheus)
              </h3>
              <pre className="mt-3 max-h-80 overflow-auto rounded-lg bg-slate-950 p-4 font-mono text-xs text-slate-100">
                {prometheusText}
              </pre>
            </section>
          )}
        </>
      )}
    </div>
  );
}
