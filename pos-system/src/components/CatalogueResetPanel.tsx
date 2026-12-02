import React, { useCallback, useEffect, useState } from 'react';
import { AlertTriangle, Lock, Rocket, RotateCcw } from 'lucide-react';
import { catalogueResetApi, type CatalogueResetWire } from '../backupsApi';

interface CatalogueResetPanelProps {
  /** The reset takes a backup; the status above should show it. */
  onBackupTaken: () => void;
}

const PHRASE = 'RESET';

const message = (failure: unknown, fallback: string) => (failure instanceof Error ? failure.message : fallback);

/** The signed-in user's PIN or password, asked again before anything permanent. */
const SecretField: React.FC<{ value: string; onChange: (value: string) => void }> = ({ value, onChange }) => (
  <label className="block text-xs font-bold text-slate-700">
    Your PIN or password
    <input
      type="password"
      value={value}
      onChange={(event) => onChange(event.target.value)}
      autoComplete="current-password"
      className="mt-1 block w-56 rounded-lg border border-slate-300 px-3 py-2 text-sm"
    />
  </label>
);

/**
 * Start afresh before the shop trades for real: every product and every sale,
 * receipt, order and stock record that points at one. People, stores and
 * settings stay. The server backs up first and refuses if that fails.
 *
 * Switched off for good once the shop is marked live, or by itself once enough
 * sales have been made since the last reset.
 */
export const CatalogueResetPanel: React.FC<CatalogueResetPanelProps> = ({ onBackupTaken }) => {
  const [state, setState] = useState<CatalogueResetWire | null>(null);
  const [mode, setMode] = useState<'idle' | 'reset' | 'live'>('idle');
  const [typed, setTyped] = useState('');
  const [secret, setSecret] = useState('');
  const [understood, setUnderstood] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [done, setDone] = useState<CatalogueResetWire | null>(null);

  const load = useCallback(() => {
    catalogueResetApi.preview()
      .then(setState)
      .catch((failure) => setError(message(failure, 'Could not read the reset status')));
  }, []);

  useEffect(load, [load]);

  const close = () => {
    setMode('idle');
    setTyped('');
    setSecret('');
    setUnderstood(false);
    setError(null);
  };

  const runReset = async () => {
    setBusy(true);
    setError(null);
    try {
      const result = await catalogueResetApi.reset(typed, secret);
      setDone(result);
      setState(result);
      close();
      onBackupTaken();
    } catch (failure) {
      setError(message(failure, 'The reset failed. Nothing was removed.'));
      setSecret('');
    } finally {
      setBusy(false);
    }
  };

  const runGoLive = async () => {
    setBusy(true);
    setError(null);
    try {
      setState(await catalogueResetApi.goLive(secret));
      close();
    } catch (failure) {
      setError(message(failure, 'The shop could not be marked live.'));
      setSecret('');
    } finally {
      setBusy(false);
    }
  };

  if (state?.lockedReason) {
    return (
      <div className="p-4 rounded-xl border border-slate-200 bg-slate-50 space-y-2">
        <div className="flex items-start gap-2">
          <Lock className="w-4 h-4 text-slate-500 mt-0.5 shrink-0" />
          <div className="space-y-1">
            <h3 className="text-xs font-bold text-slate-900">Catalogue reset is switched off</h3>
            <p className="text-xs text-slate-600">{state.lockedReason}</p>
            <p className="text-xs text-slate-500">
              Correct products by importing an updated sheet (matching SKUs are updated), stock with
              Adjust stock, and remove products by switching them off.
            </p>
          </div>
        </div>
        {done && (
          <p className="text-xs font-bold text-emerald-800">
            Reset complete. Backup taken first: <span className="font-mono">{done.backupFile}</span>
          </p>
        )}
      </div>
    );
  }

  return (
    <div className="p-4 rounded-xl border border-rose-200 bg-rose-50/40 space-y-3">
      <div className="flex items-start gap-2">
        <AlertTriangle className="w-4 h-4 text-rose-600 mt-0.5 shrink-0" />
        <div className="space-y-1">
          <h3 className="text-xs font-bold text-slate-900">Start afresh: reset product catalogue</h3>
          <p className="text-xs text-slate-600">
            Removes every product together with all sales, returns, goods receipts, purchase orders,
            instalment plans, shifts, expenses and stock history. Users, stores, terminals, suppliers,
            customers, categories, brands and settings are kept. For use before the shop trades for real.
          </p>
          {state && (
            <p className="text-xs text-slate-500">
              Switches itself off after {state.autoLockAfter} sales since the last reset
              ({state.salesSinceReset} so far), or when you mark the shop live below.
            </p>
          )}
        </div>
      </div>

      {done && (
        <div className="rounded-lg border border-emerald-200 bg-emerald-50 px-3 py-2 text-xs text-emerald-900 space-y-2">
          <p className="font-bold">
            Reset complete. Backup taken first: <span className="font-mono">{done.backupFile}</span>
          </p>
          <button
            type="button"
            onClick={() => window.location.reload()}
            className="rounded-lg bg-emerald-700 px-3 py-1.5 font-bold text-white cursor-pointer"
          >
            Reload the app
          </button>
        </div>
      )}

      {mode === 'idle' && (
        <div className="flex flex-wrap gap-2">
          {!done && (
            <button
              type="button"
              onClick={() => { setMode('reset'); setError(null); load(); }}
              className="inline-flex items-center gap-2 rounded-lg border border-rose-300 bg-white px-3 py-2 text-xs font-bold text-rose-700 hover:bg-rose-50 cursor-pointer"
            >
              <RotateCcw className="w-4 h-4" /> Reset product catalogue…
            </button>
          )}
          <button
            type="button"
            onClick={() => { setMode('live'); setError(null); }}
            className="inline-flex items-center gap-2 rounded-lg border border-slate-300 bg-white px-3 py-2 text-xs font-bold text-slate-700 hover:bg-slate-50 cursor-pointer"
          >
            <Rocket className="w-4 h-4" /> Mark shop as live…
          </button>
        </div>
      )}

      {mode === 'reset' && (
        <div className="space-y-3 rounded-lg border border-rose-200 bg-white p-3">
          {!state && <p className="text-xs text-slate-500">Counting what would be removed…</p>}
          {state && (
            <ul className="grid grid-cols-2 sm:grid-cols-3 gap-x-4 gap-y-1 text-xs">
              {Object.entries(state.counts).map(([label, count]) => (
                <li key={label} className="flex justify-between gap-2">
                  <span className="text-slate-600">{label}</span>
                  <span className="font-bold text-slate-900 tabular-nums">{count.toLocaleString()}</span>
                </li>
              ))}
            </ul>
          )}
          <div className="flex flex-wrap gap-4">
            <label className="block text-xs font-bold text-slate-700">
              Type {PHRASE} to confirm
              <input
                value={typed}
                onChange={(event) => setTyped(event.target.value)}
                autoComplete="off"
                className="mt-1 block w-48 rounded-lg border border-slate-300 px-3 py-2 text-sm font-mono"
              />
            </label>
            <SecretField value={secret} onChange={setSecret} />
          </div>
          <div className="flex flex-wrap gap-2">
            <button type="button" onClick={close} className="rounded-lg border border-slate-300 px-3 py-2 text-xs font-bold text-slate-700 cursor-pointer">
              Cancel
            </button>
            <button
              type="button"
              disabled={busy || typed.trim() !== PHRASE || !secret || !state}
              onClick={() => void runReset()}
              className="rounded-lg bg-red-600 hover:bg-red-700 px-3 py-2 text-xs font-black text-white disabled:opacity-50 disabled:cursor-not-allowed cursor-pointer"
            >
              {busy ? 'Backing up and resetting…' : 'Back up, then reset everything listed'}
            </button>
          </div>
        </div>
      )}

      {mode === 'live' && (
        <div className="space-y-3 rounded-lg border border-slate-300 bg-white p-3">
          <p className="text-xs text-slate-700">
            Do this on the day real trading starts. The reset above is then switched off permanently,
            for everyone. <span className="font-bold">This cannot be undone from the app.</span>
          </p>
          <label className="flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input type="checkbox" checked={understood} onChange={(event) => setUnderstood(event.target.checked)} />
            I understand the catalogue can never be reset again
          </label>
          <SecretField value={secret} onChange={setSecret} />
          <div className="flex flex-wrap gap-2">
            <button type="button" onClick={close} className="rounded-lg border border-slate-300 px-3 py-2 text-xs font-bold text-slate-700 cursor-pointer">
              Cancel
            </button>
            <button
              type="button"
              disabled={busy || !understood || !secret}
              onClick={() => void runGoLive()}
              className="rounded-lg bg-slate-900 hover:bg-black px-3 py-2 text-xs font-black text-white disabled:opacity-50 disabled:cursor-not-allowed cursor-pointer"
            >
              {busy ? 'Marking live…' : 'Mark shop as live'}
            </button>
          </div>
        </div>
      )}

      {error && (
        <div role="alert" className="rounded-lg border border-rose-200 bg-rose-50 px-3 py-2 text-xs font-semibold text-rose-800">
          {error}
        </div>
      )}
    </div>
  );
};
