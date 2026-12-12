import type {
  CreateJobRequest,
  JobActionRequest,
  JobExecutionAttemptResponse,
  JobResponse,
  JobStatus,
} from '../types/job';
import { httpClient } from './httpClient';

export interface ListJobsParams {
  status?: JobStatus | '';
  jobType?: string;
  page?: number;
  size?: number;
}

export const jobService = {
  async listJobs(params: ListJobsParams = {}): Promise<JobResponse[]> {
    const query: Record<string, string | number> = {};
    if (params.status) {
      query.status = params.status;
    }
    if (params.jobType && params.jobType.trim().length > 0) {
      query.jobType = params.jobType.trim();
    }
    if (typeof params.page === 'number') {
      query.page = params.page;
    }
    if (typeof params.size === 'number') {
      query.size = params.size;
    }
    const { data } = await httpClient.get<JobResponse[]>('/api/jobs', { params: query });
    return data;
  },

  async createJob(request: CreateJobRequest): Promise<JobResponse> {
    const { data } = await httpClient.post<JobResponse>('/api/jobs', request);
    return data;
  },

  async getJob(id: string): Promise<JobResponse> {
    const { data } = await httpClient.get<JobResponse>(`/api/jobs/${id}`);
    return data;
  },

  async deleteJob(id: string): Promise<void> {
    await httpClient.delete(`/api/jobs/${id}`);
  },

  async retryJob(id: string, request?: JobActionRequest): Promise<JobResponse> {
    const { data } = await httpClient.post<JobResponse>(
      `/api/jobs/${id}/retry`,
      request ?? null
    );
    return data;
  },

  async cancelJob(id: string, request?: JobActionRequest): Promise<JobResponse> {
    const { data } = await httpClient.post<JobResponse>(
      `/api/jobs/${id}/cancel`,
      request ?? null
    );
    return data;
  },

  async getExecutions(id: string): Promise<JobExecutionAttemptResponse[]> {
    const { data } = await httpClient.get<JobExecutionAttemptResponse[]>(`/api/jobs/${id}/executions`);
    return data;
  },
};
