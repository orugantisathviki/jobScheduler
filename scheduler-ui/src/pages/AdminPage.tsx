import { HeartPulse, ShieldCheck, SlidersHorizontal } from 'lucide-react';
import { useCallback, useEffect, useState } from 'react';
import { Link } from 'react-router-dom';
import { ConfirmDialog } from '../components/ConfirmDialog';
import { EmptyState, ErrorBanner, LoadingState } from '../components/StateBanner';
import { JobStatusBadge } from '../components/StatusBadge';
import { jobService } from '../services/jobService';
import { monitoringService } from '../services/monitoringService';
import { ApiClientError } from '../types/api';
import type { JobResponse, SchedulingPolicyType } from '../types/job';
import type { ActuatorHealthResponse, MonitoringSummaryResponse } from '../types/monitoring';
import { formatTimestamp } from '../utils/format';

const POLICIES: SchedulingPolicyType[] = ['FCFS', 'SJF', 'PRIORITY', 'HYBRID'];

export function AdminPage() {
  const [summary, setSummary] = useState<MonitoringSummaryResponse | null>(null);
  const [health, setHealth] = useState<ActuatorHealthResponse | null>(null);
  const [systemJobs, setSystemJobs] = useState<JobResponse[]>([]);
  const [selectedPolicy, setSelectedPolicy] = useState<SchedulingPolicyType>('HYBRID');
  const [confirmPolicySwitch, setConfirmPolicySwitch] = useState(false);

  const [loading, setLoading] = useState(true);
  const [switching, setSwitching] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);

  const loadAdminData = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      const [sumData, healthData, jobsData] = await Promise.all([
        monitoringService.getSummary(),
        monitoringService.getHealth(),
        jobService.listJobs({ page: 0, size: 50 }),
      ]);
      setSummary(sumData);
      setSelectedPolicy(sumData.activePolicy);
      setHealth(healthData);
      setSystemJobs(jobsData);
    } catch (err) {
      setError(err instanceof ApiClientError ? err.message : 'Failed to load admin console');
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadAdminData();
  }, [loadAdminData]);

  const applyPolicySwitch = async () => {
    setSwitching(true);
    setError(null);
    setNotice(null);
    try {
      const updated = await monitoringService.switchPolicy({ policy: selectedPolicy });
      setNotice(`Active scheduling policy switched to ${updated.activePolicy}.`);
      setConfirmPolicySwitch(false);
      await loadAdminData();
    } catch (err) {
      setError(err instanceof ApiClientError ? err.message : 'Failed to switch policy');
      setConfirmPolicySwitch(false);
    } finally {
      setSwitching(false);
    }
  };

  if (loading && !summary) {
    return <LoadingState message="Loading administrator console…" />;
  }

  return (
    <div className="space-y-6">
      <div>
        <h1 className="text-xl font-semibold text-slate-900">Administrator Console</h1>
        <p className="text-sm text-slate-500">
          System-wide job visibility (including legacy ownerless jobs), health, and scheduling policy control.
        </p>
      </div>

      {error && <ErrorBanner message={error} />}
      {notice && (
        <div
          role="status"
          className="rounded-xl border border-emerald-200 bg-emerald-50 px-4 py-3 text-sm text-emerald-800"
        >
          {notice}
        </div>
      )}

      <div className="grid grid-cols-1 gap-6 lg:grid-cols-2">
        {/* Runtime Policy Switcher */}
        <section className="rounded-xl border border-slate-200 bg-white p-5 shadow-sm">
          <div className="flex items-center gap-2">
            <SlidersHorizontal className="h-4 w-4 text-slate-600" aria-hidden="true" />
            <h2 className="text-sm font-semibold text-slate-900">Scheduling Policy Configuration</h2>
          </div>
          <p className="mt-1 text-xs text-slate-500">
            Active policy: <span className="font-mono font-semibold">{summary?.activePolicy}</span>
          </p>

          <div className="mt-4 flex flex-wrap items-center gap-3">
            <select
              aria-label="Scheduling policy"
              value={selectedPolicy}
              onChange={(e) => setSelectedPolicy(e.target.value as SchedulingPolicyType)}
              className="rounded-lg border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900"
            >
              {POLICIES.map((p) => (
                <option key={p} value={p}>
                  {p}
                </option>
              ))}
            </select>
            <button
              type="button"
              disabled={switching || selectedPolicy === summary?.activePolicy}
              onClick={() => setConfirmPolicySwitch(true)}
              className="rounded-lg bg-slate-900 px-4 py-2 text-sm font-medium text-white hover:bg-slate-800 disabled:opacity-40"
            >
              Apply Policy
            </button>
          </div>
        </section>

        {/* System Health Components */}
        <section className="rounded-xl border border-slate-200 bg-white p-5 shadow-sm">
          <div className="flex items-center gap-2">
            <HeartPulse className="h-4 w-4 text-slate-600" aria-hidden="true" />
            <h2 className="text-sm font-semibold text-slate-900">Actuator Health Status</h2>
          </div>
          <p className="mt-1 text-xs text-slate-500">
            Overall status:{' '}
            <span className="font-mono font-semibold text-emerald-700">{health?.status ?? '—'}</span>
          </p>

          {health?.components && (
            <div className="mt-4 flex flex-wrap gap-2">
              {Object.entries(health.components).map(([name, info]) => (
                <div
                  key={name}
                  className="flex items-center gap-2 rounded-lg border border-slate-200 bg-slate-50 px-3 py-1.5 text-xs"
                >
                  <ShieldCheck className="h-3.5 w-3.5 text-emerald-600" aria-hidden="true" />
                  <span className="font-mono font-medium text-slate-800">{name}</span>
                  <span className="text-emerald-700">{info.status}</span>
                </div>
              ))}
            </div>
          )}
        </section>
      </div>

      {/* System-Wide Job Visibility */}
      <section className="rounded-xl border border-slate-200 bg-white p-5 shadow-sm">
        <div className="flex items-center justify-between">
          <div>
            <h2 className="text-sm font-semibold text-slate-900">
              System-Wide Jobs ({systemJobs.length})
            </h2>
            <p className="text-xs text-slate-500">
              Includes user-owned and legacy ownerless jobs visible only to administrators.
            </p>
          </div>
          <Link
            to="/monitoring"
            className="text-xs font-medium text-slate-700 hover:text-slate-900 hover:underline"
          >
            Open Live Metrics →
          </Link>
        </div>

        {systemJobs.length === 0 ? (
          <div className="mt-4">
            <EmptyState
              title="No jobs in system"
              description="Submit a job to inspect ownership and worker assignment."
            />
          </div>
        ) : (
          <div className="mt-4 overflow-x-auto">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-medium uppercase tracking-wide text-slate-500">
                <tr>
                  <th className="px-3 py-2">Job</th>
                  <th className="px-3 py-2">Owner</th>
                  <th className="px-3 py-2">Type</th>
                  <th className="px-3 py-2">Status</th>
                  <th className="px-3 py-2">Submitted</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-slate-100">
                {systemJobs.map((job) => (
                  <tr key={job.id} className="hover:bg-slate-50">
                    <td className="px-3 py-2.5">
                      <Link
                        to={`/jobs/${job.id}`}
                        className="font-medium text-slate-900 hover:underline"
                      >
                        {job.name}
                      </Link>
                    </td>
                    <td className="px-3 py-2.5 font-mono text-xs text-slate-600">
                      {job.ownerId ? (
                        job.ownerId
                      ) : (
                        <span className="rounded bg-amber-50 px-1.5 py-0.5 text-amber-800">
                          Ownerless (Legacy)
                        </span>
                      )}
                    </td>
                    <td className="px-3 py-2.5 font-mono text-xs text-slate-700">{job.jobType}</td>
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

      <ConfirmDialog
        open={confirmPolicySwitch}
        title="Switch global scheduling policy?"
        description={`This changes the server-wide ReadyJobQueue ordering algorithm to ${selectedPolicy} and persists it to scheduler_config when database persistence is enabled.`}
        confirmLabel={`Switch to ${selectedPolicy}`}
        destructive={false}
        busy={switching}
        onConfirm={() => void applyPolicySwitch()}
        onCancel={() => setConfirmPolicySwitch(false)}
      />
    </div>
  );
}
