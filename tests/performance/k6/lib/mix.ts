// The traffic mix shared by load.ts and stress.ts.
//
//   60% reads             one of balance (v1), balances (v2), recent, summary
//   30% movement          one TRANSFER between the user's own two accounts, then polled to its outcome
//   10% idempotent replay a TRANSFER, resent with the same key and intent (same id must come back),
//                         then resent with the same key and a different amount (409 expected)
//
// Movements are TRANSFERS between a user's own accounts only. That is deliberate: it makes
// the pair total invariant, so the teardown can assert "total == seed" exactly without
// knowing how many movements any VU sent (k6 teardown cannot see VU state). See README.
import { check } from 'k6';
import { amounts, config } from './config.ts';
import type { PerfUser } from './fixtures.ts';
import { awaitOutcome, conflict, replay, submitMovement, transfer } from './movements.ts';
import { readOne } from './reads.ts';

export const MIX = { read: 0.6, movement: 0.3 /* replay is the remaining 0.1 */ };

function randomTransfer(user: PerfUser) {
  const cents = amounts.transferMin + Math.floor(Math.random() * (amounts.transferMax - amounts.transferMin + 1));
  const forward = Math.random() < 0.5;
  return forward
    ? transfer(user.accountA, user.accountB, cents)
    : transfer(user.accountB, user.accountA, cents);
}

export function movementIteration(user: PerfUser): void {
  const submitted = submitMovement(user.token, randomTransfer(user));
  if (!submitted.id || !config.pollOutcome) return;
  const settled = awaitOutcome(user.token, submitted);
  check(settled, { 'movement reaches POSTED within the poll timeout': (s) => s.status === 'POSTED' });
}

export function replayIteration(user: PerfUser): void {
  const submitted = submitMovement(user.token, randomTransfer(user));
  if (!submitted.id) return;
  replay(user.token, submitted);
  conflict(user.token, submitted);
}

export function mixedIteration(user: PerfUser): void {
  const roll = Math.random();
  if (roll < MIX.read) readOne(user);
  else if (roll < MIX.read + MIX.movement) movementIteration(user);
  else replayIteration(user);
}
