import { statementMonths } from '../PeriodStatements';
import { bankMidnight } from '@/lib/format';

it('starts a Sydney day at the right moment in summer and winter', () => {
  expect(bankMidnight('2026-12-01').toISOString()).toBe(
    '2026-11-30T13:00:00.000Z',
  );
  expect(bankMidnight('2026-07-01').toISOString()).toBe(
    '2026-06-30T14:00:00.000Z',
  );
  // Clocks go forward on 4 October and back on 4 April, both after midnight.
  expect(bankMidnight('2026-10-04').toISOString()).toBe(
    '2026-10-03T14:00:00.000Z',
  );
  expect(bankMidnight('2027-04-04').toISOString()).toBe(
    '2027-04-03T13:00:00.000Z',
  );
});

it('offers this month and earlier ones back to the first recorded posting', () => {
  // Already 1 December in Sydney.
  const now = new Date('2026-11-30T13:30:00Z');
  expect(
    statementMonths(new Date('2026-10-20T00:00:00Z'), now).map(m => m.label),
  ).toEqual(['December 2026 so far', 'November 2026', 'October 2026']);
  expect(statementMonths(now, now)).toHaveLength(1);
  expect(statementMonths(new Date('2020-01-01'), now)).toHaveLength(13);
});
