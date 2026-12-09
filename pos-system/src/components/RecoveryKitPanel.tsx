import React, { useState } from 'react';
import { AlertTriangle, KeyRound } from 'lucide-react';
import { backupsApi } from '../backupsApi';
import { useIsBranch } from '../syncApi';

const MINIMUM_PASSPHRASE = 12;

/**
 * The head office recovery kit.
 *
 * Off-site backups are encrypted with a key that exists only on this computer.
 * If it is lost, so is every backup with it. The kit is that key and the cloud
 * keys, locked with a passphrase the owner chooses, so a new computer can be
 * restored from the latest backup instead of starting again.
 *
 * Head office only: a branch's own data is rebuilt from head office.
 */
export const RecoveryKitPanel: React.FC = () => {
  const isBranch = useIsBranch();
  const [passphrase, setPassphrase] = useState('');
  const [confirm, setConfirm] = useState('');
  const [password, setPassword] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [done, setDone] = useState(false);

  if (isBranch) return null;

  const problem = passphrase.length > 0 && passphrase.length < MINIMUM_PASSPHRASE
    ? `At least ${MINIMUM_PASSPHRASE} characters.`
    : confirm.length > 0 && confirm !== passphrase
      ? 'The two passphrases differ.'
      : null;
  const ready = passphrase.length >= MINIMUM_PASSPHRASE && confirm === passphrase && password.length > 0 && !busy;

  const download = async () => {
    setBusy(true);
    setError(null);
    setDone(false);
    try {
      await backupsApi.downloadRecoveryKit(passphrase, password);
      setDone(true);
      setPassphrase('');
      setConfirm('');
      setPassword('');
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : 'The recovery kit could not be made.');
    } finally {
      setBusy(false);
    }
  };

  const field = 'mt-1 block w-full rounded-lg border border-slate-300 px-3 py-2 text-sm';

  return (
    <div className="p-4 rounded-xl border border-slate-300 bg-slate-50 space-y-3">
      <div className="flex items-center gap-2 text-xs font-bold text-slate-900">
        <KeyRound className="w-4 h-4 text-accent-500" />
        Head office recovery kit
      </div>
      <p className="text-[11px] leading-5 text-slate-600">
        If this computer is lost or replaced, the kit lets a new one become head office again: it
        restores the latest cloud backup — staff, products, sales history and branches. Without it,
        the cloud backups cannot be opened, because their key exists only on this computer.
      </p>
      <p className="text-[11px] leading-5 text-slate-600">
        To use it on a new computer: install Radiance POS and, when setup asks which computer this is,
        choose <strong>Replace the owner&apos;s computer, from a recovery kit</strong>. Pick the kit and
        type the passphrase; setup does the rest.
      </p>

      <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
        <label className="block text-xs font-bold text-slate-700">
          Choose a passphrase
          <input type="password" autoComplete="new-password" value={passphrase}
                 onChange={(event) => setPassphrase(event.target.value)} className={field} />
        </label>
        <label className="block text-xs font-bold text-slate-700">
          Type it again
          <input type="password" autoComplete="new-password" value={confirm}
                 onChange={(event) => setConfirm(event.target.value)} className={field} />
        </label>
        <label className="block text-xs font-bold text-slate-700">
          Your own password
          <input type="password" autoComplete="current-password" value={password}
                 onChange={(event) => setPassword(event.target.value)} className={field} />
        </label>
      </div>
      {problem && <p className="text-[11px] font-bold text-amber-700">{problem}</p>}

      <div className="flex items-start gap-2.5 rounded-xl border border-amber-200 bg-amber-50 p-3 text-[11px] text-amber-900">
        <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-amber-600" />
        <div className="leading-relaxed">
          Whoever has the kit <em>and</em> the passphrase can read every backup. Keep the kit on a USB
          stick or in a password manager — never in email or chat — and keep the passphrase somewhere
          else. A lost passphrase cannot be recovered: make a new kit instead.
        </div>
      </div>

      {error && (
        <div className="p-3 rounded-lg bg-rose-50 border border-rose-200 text-xs font-bold text-rose-800">{error}</div>
      )}
      {done && (
        <div className="p-3 rounded-lg bg-emerald-50 border border-emerald-200 text-xs font-bold text-emerald-800">
          Recovery kit downloaded. Move it from Downloads to somewhere safe and offline.
        </div>
      )}

      <button
        type="button"
        onClick={() => void download()}
        disabled={!ready}
        className="flex items-center gap-2 rounded-xl bg-slate-900 px-4 py-2.5 text-xs font-bold text-white hover:bg-black disabled:cursor-not-allowed disabled:opacity-40"
      >
        <KeyRound className="w-4 h-4" />
        {busy ? 'Sealing the kit…' : 'Download recovery kit'}
      </button>
    </div>
  );
};
