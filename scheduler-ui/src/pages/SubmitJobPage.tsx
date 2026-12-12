import { ArrowLeft, Send } from 'lucide-react';
import React, { useState } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import { ErrorBanner } from '../components/StateBanner';
import { jobService } from '../services/jobService';
import { ApiClientError } from '../types/api';
import type { CreateJobRequest } from '../types/job';

const UUID_REGEX = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const PRESET_JOB_TYPES = ['NOOP', 'ECHO', 'SLEEP'];

export function SubmitJobPage() {
  const navigate = useNavigate();

  const [name, setName] = useState('');
  const [jobType, setJobType] = useState('NOOP');
  const [payload, setPayload] = useState('');
  const [priority, setPriority] = useState(5);
  const [estimatedDurationMs, setEstimatedDurationMs] = useState(100);
  const [maxRetries, setMaxRetries] = useState(0);
  const [timeoutMs, setTimeoutMs] = useState(30_000);
  const [scheduledAtLocal, setScheduledAtLocal] = useState('');
  const [deadlineLocal, setDeadlineLocal] = useState('');
  const [dependencyInput, setDependencyInput] = useState('');

  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setError(null);
    setFieldErrors({});

    const deps = dependencyInput
      .split(',')
      .map((s) => s.trim())
      .filter((s) => s.length > 0);
    for (const dep of deps) {
      if (!UUID_REGEX.test(dep)) {
        setFieldErrors({ dependencyIds: `Invalid UUID format: ${dep}` });
        return;
      }
    }

    const request: CreateJobRequest = {
      name: name.trim(),
      jobType: jobType.trim(),
      payload,
      priority,
      estimatedDurationMs,
      maxRetries,
      timeoutMs,
      ...(deps.length > 0 ? { dependencyIds: deps } : {}),
      ...(scheduledAtLocal ? { scheduledAt: new Date(scheduledAtLocal).toISOString() } : {}),
      ...(deadlineLocal ? { deadline: new Date(deadlineLocal).toISOString() } : {}),
    };

    setSubmitting(true);
    try {
      const created = await jobService.createJob(request);
      navigate(`/jobs/${created.id}`);
    } catch (err) {
      if (err instanceof ApiClientError) {
        setError(err.message);
        setFieldErrors(err.fieldErrors);
      } else {
        setError('Failed to submit job');
      }
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="mx-auto max-w-3xl space-y-5">
      <div>
        <Link
          to="/jobs"
          className="inline-flex items-center gap-1.5 text-xs font-medium text-slate-600 hover:text-slate-900"
        >
          <ArrowLeft className="h-3.5 w-3.5" aria-hidden="true" />
          <span>Back to Jobs</span>
        </Link>
        <h1 className="mt-2 text-xl font-semibold text-slate-900">Submit Background Job</h1>
        <p className="text-sm text-slate-500">
          Jobs enter the scheduler queue under your account ownership and execute according to active policy.
        </p>
      </div>

      {error && <ErrorBanner message={error} />}

      <form
        onSubmit={handleSubmit}
        className="space-y-5 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
      >
        <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
          <div>
            <label htmlFor="job-name" className="block text-sm font-medium text-slate-700">
              Job Name
            </label>
            <input
              id="job-name"
              type="text"
              required
              maxLength={120}
              value={name}
              onChange={(e) => setName(e.target.value)}
              placeholder="daily-report-export"
              className="mt-1.5 w-full rounded-lg border border-slate-300 px-3 py-2 text-sm text-slate-900"
            />
            {fieldErrors.name && <p className="mt-1 text-xs text-rose-600">{fieldErrors.name}</p>}
          </div>

          <div>
            <label htmlFor="job-type" className="block text-sm font-medium text-slate-700">
              Job Type
            </label>
            <div className="mt-1.5 flex gap-2">
              <input
                id="job-type"
                type="text"
                required
                maxLength={80}
                value={jobType}
                onChange={(e) => setJobType(e.target.value)}
                className="w-full rounded-lg border border-slate-300 px-3 py-2 font-mono text-sm text-slate-900"
              />
            </div>
            <div className="mt-1.5 flex flex-wrap gap-1.5">
              {PRESET_JOB_TYPES.map((preset) => (
                <button
                  key={preset}
                  type="button"
                  onClick={() => setJobType(preset)}
                  className={`rounded border px-2 py-0.5 font-mono text-xs ${
                    jobType === preset
                      ? 'border-slate-900 bg-slate-900 text-white'
                      : 'border-slate-200 bg-slate-50 text-slate-700 hover:bg-slate-100'
                  }`}
                >
                  {preset}
                </button>
              ))}
            </div>
            {fieldErrors.jobType && (
              <p className="mt-1 text-xs text-rose-600">{fieldErrors.jobType}</p>
            )}
          </div>
        </div>

        <div>
          <label htmlFor="job-payload" className="block text-sm font-medium text-slate-700">
            Payload (optional)
          </label>
          <textarea
            id="job-payload"
            rows={3}
            value={payload}
            onChange={(e) => setPayload(e.target.value)}
            placeholder="For SLEEP job type, enter milliseconds (e.g. 500)"
            className="mt-1.5 w-full rounded-lg border border-slate-300 px-3 py-2 font-mono text-sm text-slate-900"
          />
        </div>

        <div className="grid grid-cols-1 gap-4 sm:grid-cols-4">
          <div>
            <label htmlFor="job-priority" className="block text-sm font-medium text-slate-700">
              Priority (1–10)
            </label>
            <input
              id="job-priority"
              type="number"
              min={1}
              max={10}
              required
              value={priority}
              onChange={(e) => setPriority(Number(e.target.value))}
              className="mt-1.5 w-full rounded-lg border border-slate-300 px-3 py-2 text-sm text-slate-900"
            />
            {fieldErrors.priority && (
              <p className="mt-1 text-xs text-rose-600">{fieldErrors.priority}</p>
            )}
          </div>

          <div>
            <label htmlFor="job-duration" className="block text-sm font-medium text-slate-700">
              Est. Duration (ms)
            </label>
            <input
              id="job-duration"
              type="number"
              min={0}
              required
              value={estimatedDurationMs}
              onChange={(e) => setEstimatedDurationMs(Number(e.target.value))}
              className="mt-1.5 w-full rounded-lg border border-slate-300 px-3 py-2 text-sm text-slate-900"
            />
          </div>

          <div>
            <label htmlFor="job-retries" className="block text-sm font-medium text-slate-700">
              Max Retries
            </label>
            <input
              id="job-retries"
              type="number"
              min={0}
              required
              value={maxRetries}
              onChange={(e) => setMaxRetries(Number(e.target.value))}
              className="mt-1.5 w-full rounded-lg border border-slate-300 px-3 py-2 text-sm text-slate-900"
            />
          </div>

          <div>
            <label htmlFor="job-timeout" className="block text-sm font-medium text-slate-700">
              Timeout (ms)
            </label>
            <input
              id="job-timeout"
              type="number"
              min={1}
              required
              value={timeoutMs}
              onChange={(e) => setTimeoutMs(Number(e.target.value))}
              className="mt-1.5 w-full rounded-lg border border-slate-300 px-3 py-2 text-sm text-slate-900"
            />
          </div>
        </div>

        <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
          <div>
            <label htmlFor="job-scheduled" className="block text-sm font-medium text-slate-700">
              Scheduled At (optional)
            </label>
            <input
              id="job-scheduled"
              type="datetime-local"
              value={scheduledAtLocal}
              onChange={(e) => setScheduledAtLocal(e.target.value)}
              className="mt-1.5 w-full rounded-lg border border-slate-300 px-3 py-2 text-sm text-slate-900"
            />
          </div>

          <div>
            <label htmlFor="job-deadline" className="block text-sm font-medium text-slate-700">
              Deadline (optional)
            </label>
            <input
              id="job-deadline"
              type="datetime-local"
              value={deadlineLocal}
              onChange={(e) => setDeadlineLocal(e.target.value)}
              className="mt-1.5 w-full rounded-lg border border-slate-300 px-3 py-2 text-sm text-slate-900"
            />
          </div>
        </div>

        <div>
          <label htmlFor="job-deps" className="block text-sm font-medium text-slate-700">
            Dependency Job IDs (optional, comma-separated UUIDs)
          </label>
          <input
            id="job-deps"
            type="text"
            value={dependencyInput}
            onChange={(e) => setDependencyInput(e.target.value)}
            placeholder="e.g. 550e8400-e29b-41d4-a716-446655440000"
            className="mt-1.5 w-full rounded-lg border border-slate-300 px-3 py-2 font-mono text-xs text-slate-900"
          />
          {fieldErrors.dependencyIds && (
            <p className="mt-1 text-xs text-rose-600">{fieldErrors.dependencyIds}</p>
          )}
        </div>

        <div className="flex justify-end gap-3 border-t border-slate-100 pt-4">
          <Link
            to="/jobs"
            className="rounded-lg border border-slate-300 bg-white px-4 py-2 text-sm font-medium text-slate-700 hover:bg-slate-50"
          >
            Cancel
          </Link>
          <button
            type="submit"
            disabled={submitting}
            className="inline-flex items-center gap-2 rounded-lg bg-slate-900 px-4 py-2 text-sm font-medium text-white hover:bg-slate-800 disabled:opacity-50"
          >
            <Send className="h-4 w-4" aria-hidden="true" />
            <span>{submitting ? 'Submitting…' : 'Submit Job'}</span>
          </button>
        </div>
      </form>
    </div>
  );
}
