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
  await expect(
    page.getByRole('status').filter({ hasText: /Loading/ }),
  ).toHaveCount(0);
  mkdirSync(screensDir, { recursive: true });
  const body = await page.screenshot({
    fullPage: true,
    path: path.join(screensDir, `${name}.png`),
  });
  await testInfo.attach(name, { body, contentType: 'image/png' });
}

const desktop = { width: 1440, height: 900 };
const mobile = { width: 390, height: 844 };

test.describe('banking screens', () => {
  test('sign in shows security guidance and a password toggle', async ({
    page,
  }, testInfo) => {
    await mockBankingApi(page, { signedIn: false });
    await page.setViewportSize(desktop);
    await page.goto('/login');
    await expect(
      page.getByText(/never ask for your password or a security code/),
    ).toBeVisible();
    await page.getByRole('button', { name: 'Show password' }).click();
    await expect(page.getByPlaceholder('Enter your password')).toHaveAttribute(
      'type',
      'text',
    );
    await page.getByRole('button', { name: 'Hide password' }).click();
    await capture(page, testInfo, '01-sign-in');
  });

  test('home greets the customer and shows available funds in AUD', async ({
    page,
  }, testInfo) => {
    await mockBankingApi(page);
    await page.setViewportSize(desktop);
    await page.goto('/dashboard');
    await expect(page.getByRole('heading', { level: 1 })).toHaveText(
      'Good morning, alex.chen',
    );
    const position = page.getByRole('region', { name: 'Available to spend' });
    // 4,701.37 + 18,250.00 available in AUD, and the USD account on its own line.
    await expect(position).toContainText('$22,951.37');
    await expect(position).toContainText('USD 640.12');
    await expect(position).toContainText('On hold $120.00');
    const activity = page.getByRole('region', { name: 'Recent activity' });
    await expect(
      activity.getByRole('heading', { name: 'Today' }),
    ).toBeVisible();
    await expect(
      activity.getByRole('heading', { name: 'Yesterday' }),
    ).toBeVisible();
    await expect(activity).toContainText('Harris Farm Markets');
    await expect(activity).toContainText('+$3,920.55');
    await capture(page, testInfo, '02-home');
  });

  test('accounts are grouped with balances and available funds', async ({
    page,
  }, testInfo) => {
    await mockBankingApi(page);
    await page.setViewportSize(desktop);
    await page.goto('/accounts');
    await expect(
      page.getByRole('link', { name: /House deposit/ }),
    ).toBeVisible();
    await expect(
      page.getByRole('link', { name: /^Everyday account/ }),
    ).toContainText('$4,701.37 available');
    await expect(page.getByText('062-000 1234 5678')).toHaveCount(0);
    await capture(page, testInfo, '03-accounts');
  });

  test('account detail shows its own activity', async ({ page }, testInfo) => {
    await mockBankingApi(page);
    await page.setViewportSize(desktop);
    await page.goto('/accounts/101');
    await expect(
      page.getByRole('heading', { level: 1, name: 'Everyday account' }),
    ).toBeVisible();
    await expect(page.getByText('062-000 1234 5678')).toBeVisible();
    const recent = page.getByRole('region', { name: 'Recent transactions' });
    await expect(recent).toContainText('Northwind Pty Ltd');
    // The weekly savings transfer leaves this account, so it reads as money out.
    await expect(recent).toContainText('−$500.00');
    await capture(page, testInfo, '04-account-detail');
  });

  test('a transfer is reviewed before it is sent', async ({
    page,
  }, testInfo) => {
    await mockBankingApi(page);
    await page.setViewportSize(desktop);
    await page.goto('/accounts/101/transfer');
    await page.getByLabel('To account').selectOption('102');
    await page.getByLabel(/^Amount/).fill('250');
    await page.getByLabel(/^Description/).fill('Savings top-up');
    await capture(page, testInfo, '05-transfer');
    await page.getByRole('button', { name: 'Review transfer' }).click();
    await expect(
      page.getByRole('heading', { name: 'Check your transfer' }),
    ).toBeVisible();
    await expect(page.getByText('House deposit •••• 4321')).toBeVisible();
    await expect(page.getByText('$4,451.37')).toBeVisible();
    await capture(page, testInfo, '06-transfer-review');
  });

  test('a withdrawal over the available balance is stopped', async ({
    page,
  }, testInfo) => {
    await mockBankingApi(page);
    await page.setViewportSize(desktop);
    await page.goto('/accounts/101/withdraw');
    await page.getByLabel(/^Amount/).fill('5000');
    await page.getByRole('button', { name: 'Review withdrawal' }).click();
    // Next's route announcer is also an alert, so pick ours by its text.
    await expect(
      page
        .getByRole('alert')
        .filter({ hasText: 'more than the $4,701.37 available' }),
    ).toBeVisible();
    await capture(page, testInfo, '07-withdraw-limit');
  });

  test('activity is grouped by day with search and filters', async ({
    page,
  }, testInfo) => {
    await mockBankingApi(page);
    await page.setViewportSize(desktop);
    await page.goto('/transactions');
    await expect(
      page.getByRole('searchbox', { name: 'Search activity' }),
    ).toBeVisible();
    const list = page.getByRole('region', { name: 'Transactions' });
    await expect(list.getByRole('heading', { name: 'Today' })).toBeVisible();
    await expect(list).toContainText(
      'From Everyday account •••• 5678 · To House deposit •••• 4321',
    );
    await expect(list).toContainText('Under review');
    await capture(page, testInfo, '08-activity');
  });

  test('cards', async ({ page }, testInfo) => {
    await mockBankingApi(page);
    await page.setViewportSize(desktop);
    await page.goto('/cards');
    await expect(
      page.getByText('Linked to Everyday account •••• 5678'),
    ).toBeVisible();
    await capture(page, testInfo, '09-cards');
  });

  test('home on a phone has a tab bar', async ({ page }, testInfo) => {
    await mockBankingApi(page);
    await page.setViewportSize(mobile);
    await page.goto('/dashboard');
    const tabs = page.getByRole('navigation', { name: 'Quick links' });
    await expect(tabs.getByRole('link', { name: 'Home' })).toHaveAttribute(
      'aria-current',
      'page',
    );
    await capture(page, testInfo, '10-home-mobile');
  });

  test('account detail on a phone', async ({ page }, testInfo) => {
    await mockBankingApi(page);
    await page.setViewportSize(mobile);
    await page.goto('/accounts/101');
    await expect(
      page.getByRole('navigation', { name: 'Account actions' }),
    ).toBeVisible();
    await capture(page, testInfo, '11-account-detail-mobile');
  });

  test('activity on a phone', async ({ page }, testInfo) => {
    await mockBankingApi(page);
    await page.setViewportSize(mobile);
    await page.goto('/transactions');
    await expect(
      page.getByRole('region', { name: 'Transactions' }),
    ).toContainText('Harris Farm Markets');
    await capture(page, testInfo, '12-activity-mobile');
  });
});
