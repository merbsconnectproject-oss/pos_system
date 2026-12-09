import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';

/**
 * FR-CASH-04/05/06 · BR-14 — the blind close shows the server's expectation.
 *
 * The cashier's shift modal revealed the variance without ever calling the
 * server. An open shift carries no expectation (the server withholds it, and
 * `toShiftInfo` stands in a zero), so every drawer was compared against 0:
 * "Expected Drawer Cash" read GH₵ 0.00 and the whole count showed as "over".
 * Source assertions, like tills.test.ts, because the fault was a call that did
 * not exist rather than behaviour inside the rendering.
 */

const source = (path: string) => readFileSync(new URL(path, import.meta.url), 'utf8');

const shiftsModal = source('../components/ShiftsModal.tsx');
const app = source('../App.tsx');

describe('blind shift close — FR-CASH-04/05', () => {
  it('never works the variance out from the open shift', () => {
    expect(shiftsModal).not.toContain('countedNum - shiftInfo.expectedCash');
    expect(shiftsModal).not.toContain('formatMoney(shiftInfo.expectedCash');
  });

  it('submitting the count is the close, and the reveal is drawn from its answer', () => {
    expect(shiftsModal).toMatch(/const handlePerformBlindCount[\s\S]*?void submitClose\(\);/);
    expect(shiftsModal).toContain('const closed = await onCloseShift(countedNum, note);');
    expect(shiftsModal).toContain('expected = closed.expectedCash');
    expect(shiftsModal).toContain('formatMoney(closeStage.expected, currencySymbol)');
  });

  it('the shell hands the closed shift back instead of leaving it in shared state', () => {
    // shiftInfo is reset to the no-shift blank on the next workspace refresh.
    expect(app).toMatch(/const closed = toShiftInfo\(wire\);[\s\S]*?return closed;/);
    expect(shiftsModal).toContain('onCloseShift: (countedCash: number, note?: string) => Promise<ShiftInfo>;');
  });
});

describe('blind shift close — FR-CASH-06', () => {
  it('a refused close asks for a note using the variance the server named', () => {
    expect(shiftsModal).toContain("failure.code === 'VARIANCE_NEEDS_NOTE'");
    expect(shiftsModal).toContain('Number(failure.details.variance) / 100');
    expect(shiftsModal).toContain('void submitClose(varianceNote.trim());');
  });

  it('offers no recount once the expectation is on screen', () => {
    expect(shiftsModal).not.toContain('Recount Cash');
  });
});
