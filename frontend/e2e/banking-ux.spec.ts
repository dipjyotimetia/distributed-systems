import { mkdirSync } from 'node:fs';
import path from 'node:path';
import { test, expect, type Page, type TestInfo } from '@playwright/test';
import { mockBankingApi } from './support/banking-fixtures';

// Customer screens against the sample data in support/banking-fixtures.ts. Each test saves a
// full-page screenshot to test-results/screens/, which the CI e2e job uploads as an artifact.
test.use({ locale: 'en-AU', timezoneId: 'Australia/Sydney' });

const screensDir = path.join('test-results', 'screens');

async function capture(page: Page, testInfo: TestInfo, name: string) {
  await page.waitForLoadState('networkidle');
  await expect(page.getByRole('status').filter({ hasText: /Loading/ })).toHaveCount(0);
  mkdirSync(screensDir, { recursive: true });
  const body = await page.screenshot({ fullPage: true, path: path.join(screensDir, `${name}.png`) });
  await testInfo.attach(name, { body, contentType: 'image/png' });
}

const desktop = { width: 1440, height: 900 };
const mobile = { width: 390, height: 844 };

test.describe('banking screens', () => {
  test('sign in', async ({ page }, testInfo) => {
    await mockBankingApi(page, { signedIn: false });
    await page.setViewportSize(desktop);
    await page.goto('/login');
    await capture(page, testInfo, '01-sign-in');
  });

  test('home', async ({ page }, testInfo) => {
    await mockBankingApi(page);
    await page.setViewportSize(desktop);
    await page.goto('/dashboard');
    await capture(page, testInfo, '02-home');
  });

  test('accounts', async ({ page }, testInfo) => {
    await mockBankingApi(page);
    await page.setViewportSize(desktop);
    await page.goto('/accounts');
    await capture(page, testInfo, '03-accounts');
  });

  test('account detail', async ({ page }, testInfo) => {
    await mockBankingApi(page);
    await page.setViewportSize(desktop);
    await page.goto('/accounts/101');
    await capture(page, testInfo, '04-account-detail');
  });

  test('transfer', async ({ page }, testInfo) => {
    await mockBankingApi(page);
    await page.setViewportSize(desktop);
    await page.goto('/accounts/101/transfer');
    await capture(page, testInfo, '05-transfer');
  });

  test('activity', async ({ page }, testInfo) => {
    await mockBankingApi(page);
    await page.setViewportSize(desktop);
    await page.goto('/transactions');
    await capture(page, testInfo, '07-activity');
  });

  test('cards', async ({ page }, testInfo) => {
    await mockBankingApi(page);
    await page.setViewportSize(desktop);
    await page.goto('/cards');
    await capture(page, testInfo, '08-cards');
  });

  test('home on a phone', async ({ page }, testInfo) => {
    await mockBankingApi(page);
    await page.setViewportSize(mobile);
    await page.goto('/dashboard');
    await capture(page, testInfo, '09-home-mobile');
  });

  test('account detail on a phone', async ({ page }, testInfo) => {
    await mockBankingApi(page);
    await page.setViewportSize(mobile);
    await page.goto('/accounts/101');
    await capture(page, testInfo, '10-account-detail-mobile');
  });
});
