import crypto from 'node:crypto';
import { expect, test } from '@playwright/test';

const API_URL = process.env.E2E_API_URL || 'http://localhost:8080';
const ADMIN_EMAIL = process.env.E2E_ADMIN_EMAIL;
const ADMIN_PASSWORD = process.env.E2E_ADMIN_PASSWORD;

function generateEphemeralPassword(): string {
  return `E2eUser!${crypto.randomBytes(8).toString('hex')}9`;
}

test.describe('Intelligent Job Scheduler — Live Browser E2E', () => {
  test('executes full user lifecycle, dashboard stats, pagination, RBAC, and admin monitoring against live backend', async ({
    page,
    request,
  }) => {
    if (!ADMIN_EMAIL || !ADMIN_PASSWORD) {
      throw new Error(
        'E2E_ADMIN_EMAIL and E2E_ADMIN_PASSWORD must be provided in the environment to run browser E2E verification.'
      );
    }

    const runId = crypto.randomBytes(4).toString('hex');
    const userEmail = `e2e-operator-${runId}@example.com`;
    const userPassword = generateEphemeralPassword();

    // 1. Register a new user via UI
    await page.goto('/register');
    await page.getByLabel('Email address').fill(userEmail);
    await page.getByLabel('Password').fill(userPassword);
    await page.getByRole('button', { name: 'Create account' }).click();
    await expect(page.getByText(`Account registered for ${userEmail}`)).toBeVisible();

    // 2. Navigate to Sign in and log in via UI
    await page.getByRole('button', { name: 'Continue to Sign in' }).click();
    await expect(page).toHaveURL(/\/login$/);
    await page.getByLabel('Email address').fill(userEmail);
    await page.getByLabel('Password').fill(userPassword);
    await page.getByRole('button', { name: 'Sign in' }).click();
    await expect(page).toHaveURL(/\/dashboard$/);
    await expect(page.getByRole('heading', { name: 'My Job Dashboard' })).toBeVisible();

    // 3. Submit a NOOP job through UI
    const noopJobName = `e2e-noop-${runId}`;
    await page.getByRole('link', { name: 'Submit Job' }).first().click();
    await expect(page).toHaveURL(/\/jobs\/new$/);
    await page.getByLabel('Job Name').fill(noopJobName);
    await page.getByRole('button', { name: 'NOOP', exact: true }).click();
    await page.getByRole('button', { name: 'Submit Job' }).click();
    await expect(page).toHaveURL(/\/jobs\/[0-9a-f-]+$/);

    // 5 & 6. Open job details and wait for worker completion + execution attempts
    await expect(page.getByRole('heading', { name: noopJobName })).toBeVisible();
    await expect
      .poll(
        async () => {
          await page.getByRole('button', { name: 'Refresh' }).click();
          return page.getByText('COMPLETED').first().isVisible().catch(() => false);
        },
        { timeout: 15_000, intervals: [200, 400, 600] }
      )
      .toBe(true);
    await expect(page.getByRole('heading', { name: /Execution Attempts \(1\)/ })).toBeVisible();

    // 4. View the job in /jobs
    await page.getByRole('link', { name: 'Jobs', exact: true }).click();
    await expect(page).toHaveURL(/\/jobs$/);
    await expect(page.getByRole('link', { name: noopJobName })).toBeVisible();

    // 7. Submit a long SLEEP job and cancel it via confirmation dialog
    const cancelJobName = `e2e-cancel-${runId}`;
    await page.getByRole('link', { name: 'Submit Job' }).first().click();
    await page.getByLabel('Job Name').fill(cancelJobName);
    await page.getByRole('button', { name: 'SLEEP', exact: true }).click();
    await page.getByLabel('Payload (optional)').fill('60000');
    await page.getByLabel('Timeout (ms)').fill('120000');
    await page.getByRole('button', { name: 'Submit Job' }).click();
    await expect(page).toHaveURL(/\/jobs\/[0-9a-f-]+$/);

    await page.getByRole('button', { name: 'Cancel', exact: true }).click();
    await expect(page.getByRole('dialog')).toBeVisible();
    await page.getByRole('button', { name: 'Cancel Job' }).click();
    await expect(page.locator('span', { hasText: /^CANCELLED$/ }).first()).toBeVisible();

    // 8. Submit a short-timeout SLEEP job with maxRetries=0 -> FAILED -> manual Retry
    const retryJobName = `e2e-retry-${runId}`;
    await page.getByRole('link', { name: 'Submit Job' }).first().click();
    await page.getByLabel('Job Name').fill(retryJobName);
    await page.getByRole('button', { name: 'SLEEP', exact: true }).click();
    await page.getByLabel('Payload (optional)').fill('1500');
    await page.getByLabel('Max Retries').fill('0');
    await page.getByLabel('Timeout (ms)').fill('150');
    await page.getByRole('button', { name: 'Submit Job' }).click();
    await expect(page).toHaveURL(/\/jobs\/[0-9a-f-]+$/);

    await expect
      .poll(
        async () => {
          await page.getByRole('button', { name: 'Refresh' }).click();
          return page.getByRole('button', { name: 'Retry Job' }).isVisible().catch(() => false);
        },
        { timeout: 15_000, intervals: [250, 400, 600] }
      )
      .toBe(true);
    await expect(page.getByText('TIMEOUT', { exact: true })).toBeVisible();

    await page.getByRole('button', { name: 'Retry Job' }).click();
    await expect
      .poll(
        async () => {
          await page.getByRole('button', { name: 'Refresh' }).click();
          const hasTwoAttempts = await page
            .getByRole('heading', { name: /Execution Attempts \(2\)/ })
            .isVisible()
            .catch(() => false);
          const isFailed = await page
            .locator('span', { hasText: /^FAILED$/ })
            .first()
            .isVisible()
            .catch(() => false);
          return hasTwoAttempts && isFailed;
        },
        { timeout: 15_000, intervals: [250, 400, 600] }
      )
      .toBe(true);

    // Submit 8 more quick NOOP jobs via authenticated browser context to verify multi-page pagination (11 total > 10 page size)
    const token = await page.evaluate(async (apiUrl) => {
      const raw = window.localStorage.getItem('scheduler.auth.session');
      if (!raw) {
        throw new Error('Missing browser session');
      }
      const parsed = JSON.parse(raw) as { accessToken: string };
      for (let i = 1; i <= 8; i++) {
        const res = await fetch(`${apiUrl}/api/jobs`, {
          method: 'POST',
          headers: {
            'Content-Type': 'application/json',
            Authorization: `Bearer ${parsed.accessToken}`,
          },
          body: JSON.stringify({
            name: `e2e-batch-${i}`,
            jobType: 'NOOP',
          }),
        });
        if (!res.ok) {
          throw new Error(`Batch job creation failed with HTTP ${res.status}`);
        }
      }
      return parsed.accessToken;
    }, API_URL);

    // Verify pagination works across pages (11 total jobs -> Page 1 of 2 and Page 2 of 2)
    await page.getByRole('link', { name: 'Jobs', exact: true }).click();
    await expect(page.getByText('Page 1 of 2 · 11 total jobs')).toBeVisible();
    await expect(page.getByRole('button', { name: 'Previous' })).toBeDisabled();
    await expect(page.getByRole('button', { name: 'Next' })).toBeEnabled();
    await page.getByRole('button', { name: 'Next' }).click();
    await expect(page.getByText('Page 2 of 2 · 11 total jobs')).toBeVisible();
    await expect(page.getByRole('button', { name: 'Next' })).toBeDisabled();

    // 9. Verify Dashboard shows global total (11, beyond page size 8) and accurate status counts
    await page.getByRole('link', { name: 'Dashboard', exact: true }).click();
    await expect(page).toHaveURL(/\/dashboard$/);
    await expect(page.getByText('Total Submitted Jobs')).toBeVisible();
    const totalCard = page.locator('div.rounded-xl', { hasText: 'Total Submitted Jobs' });
    await expect(totalCard.getByText('11', { exact: true })).toBeVisible();
    const completedCard = page.locator('div.rounded-xl', { hasText: 'Completed' }).first();
    await expect
      .poll(
        async () => {
          await page.getByRole('button', { name: 'Refresh' }).click();
          return completedCard.getByText('9', { exact: true }).isVisible().catch(() => false);
        },
        { timeout: 15_000, intervals: [200, 400, 600] }
      )
      .toBe(true);
    const cancelledCard = page.locator('div.rounded-xl', { hasText: 'Cancelled' }).first();
    await expect(cancelledCard.getByText('1', { exact: true })).toBeVisible();

    // 10. Log out cleanly
    await page.getByRole('button', { name: /Logout/i }).click();
    await expect(page).toHaveURL(/\/login$/);
    expect(
      await page.evaluate(() => window.localStorage.getItem('scheduler.auth.session'))
    ).toBeNull();

    // 11. Log in as normal user and verify admin routes are inaccessible in UI
    await page.getByLabel('Email address').fill(userEmail);
    await page.getByLabel('Password').fill(userPassword);
    await page.getByRole('button', { name: 'Sign in' }).click();
    await expect(page).toHaveURL(/\/dashboard$/);
    await expect(page.getByRole('link', { name: 'Monitoring' })).toHaveCount(0);
    await expect(page.getByRole('link', { name: 'Admin Console' })).toHaveCount(0);

    await page.goto('/monitoring');
    await expect(page.getByText('Administrator access required')).toBeVisible();
    await page.goto('/admin');
    await expect(page.getByText('Administrator access required')).toBeVisible();

    // 12. Verify backend admin endpoints reject the normal user JWT (403 Forbidden)
    const monitoringResp = await request.get(`${API_URL}/api/scheduler/monitoring/summary`, {
      headers: { Authorization: `Bearer ${token}` },
    });
    expect(monitoringResp.status()).toBe(403);
    const workersResp = await request.get(`${API_URL}/api/scheduler/workers`, {
      headers: { Authorization: `Bearer ${token}` },
    });
    expect(workersResp.status()).toBe(403);

    // 13. Log out and sign in as Administrator -> verify Monitoring & Admin Console load live data
    await page.getByRole('button', { name: /Logout/i }).click();
    await expect(page).toHaveURL(/\/login$/);
    await page.getByLabel('Email address').fill(ADMIN_EMAIL);
    await page.getByLabel('Password').fill(ADMIN_PASSWORD);
    await page.getByRole('button', { name: 'Sign in' }).click();
    await expect(page).toHaveURL(/\/dashboard$/);

    await page.getByRole('link', { name: 'Monitoring' }).first().click();
    await expect(page).toHaveURL(/\/monitoring$/);
    await expect(page.getByRole('heading', { name: 'Scheduler Monitoring' })).toBeVisible();
    await expect(page.getByText('Worker Utilization')).toBeVisible();
    await expect(page.getByText('Ready Queue Size')).toBeVisible();
    await page.getByRole('button', { name: 'Inspect /actuator/prometheus' }).click();
    await expect(page.getByText(/scheduler_jobs_completed_total/)).toBeVisible();

    await page.getByRole('link', { name: 'Admin Console' }).first().click();
    await expect(page).toHaveURL(/\/admin$/);
    await expect(page.getByRole('heading', { name: 'Administrator Console' })).toBeVisible();
    await expect(page.getByText('Actuator Health Status')).toBeVisible();
    await expect(page.getByText('UP').first()).toBeVisible();
  });
});
