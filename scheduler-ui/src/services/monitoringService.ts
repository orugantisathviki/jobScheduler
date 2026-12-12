import type { SchedulingPolicyType } from '../types/job';
import type {
  ActuatorHealthResponse,
  MonitoringMetricsResponse,
  MonitoringQueueResponse,
  MonitoringSummaryResponse,
  SwitchPolicyRequest,
  WorkersOverviewResponse,
} from '../types/monitoring';
import { httpClient } from './httpClient';

export const monitoringService = {
  async getSummary(): Promise<MonitoringSummaryResponse> {
    const { data } = await httpClient.get<MonitoringSummaryResponse>('/api/scheduler/monitoring/summary');
    return data;
  },

  async getWorkers(): Promise<WorkersOverviewResponse> {
    const { data } = await httpClient.get<WorkersOverviewResponse>('/api/scheduler/monitoring/workers');
    return data;
  },

  async getQueue(): Promise<MonitoringQueueResponse> {
    const { data } = await httpClient.get<MonitoringQueueResponse>('/api/scheduler/monitoring/queue');
    return data;
  },

  async getMetrics(): Promise<MonitoringMetricsResponse> {
    const { data } = await httpClient.get<MonitoringMetricsResponse>('/api/scheduler/monitoring/metrics');
    return data;
  },

  async switchPolicy(request: SwitchPolicyRequest): Promise<{ activePolicy: SchedulingPolicyType }> {
    const { data } = await httpClient.put<{ activePolicy: SchedulingPolicyType }>(
      '/api/scheduler/policy',
      request
    );
    return data;
  },

  async getHealth(): Promise<ActuatorHealthResponse> {
    const { data } = await httpClient.get<ActuatorHealthResponse>('/actuator/health');
    return data;
  },

  async getPrometheusMetrics(): Promise<string> {
    const { data } = await httpClient.get<string>('/actuator/prometheus', {
      responseType: 'text',
    });
    return data;
  },
};
