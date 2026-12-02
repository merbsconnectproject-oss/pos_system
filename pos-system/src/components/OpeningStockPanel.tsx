import React, { useEffect, useMemo, useState } from 'react';
import { CheckCircle2, Download, UploadCloud } from 'lucide-react';
import type { Outlet, Product } from '../types';
import { parseDelimited, type ParsedFile } from '../productImport';
import { buildOpeningSheet, validateOpeningSheet, type OpeningLine } from '../openingStock';
import { carriedAt } from '../productStores';
import { stockApi } from '../stockApi';

export type OpeningStockLine = OpeningLine;

interface OpeningStockPanelProps {
  products: Product[];
  stores: Outlet[];
  defaultStore: string;
  onCommit: (outletId: string, lines: OpeningStockLine[]) => Promise<number>;
}

const download = (filename: string, text: string) => {
  const url = URL.createObjectURL(new Blob([text], { type: 'text/csv;charset=utf-8;' }));
  const link = document.createElement('a');
  link.href = url;
  link.download = filename;
  link.click();
  URL.revokeObjectURL(url);
};

/**
 * Opening quantity, cost and reorder level for products already in the
 * catalogue — one sheet per store, committed together, instead of one goods
 * receipt per product.
 */
export const OpeningStockPanel: React.FC<OpeningStockPanelProps> = ({ products, stores, defaultStore, onCommit }) => {
  const [storeId, setStoreId] = useState(defaultStore);
  // Products this store has already stocked, read from the server rather than
  // from whichever store's figures the screen happens to hold.
  const [stocked, setStocked] = useState<Set<string> | null>(null);
  const [parsed, setParsed] = useState<ParsedFile | null>(null);
  const [fileName, setFileName] = useState('');
  const [committing, setCommitting] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [saved, setSaved] = useState<number | null>(null);

  useEffect(() => {
    if (!storeId) return;
    let active = true;
    setStocked(null);
    stockApi.atOutlet(storeId)
      .then((levels) => {
        if (active) setStocked(new Set(levels.filter((level) => level.quantity !== 0).map((level) => level.productId)));
      })
      .catch(() => { if (active) setStocked(new Set()); });
    return () => { active = false; };
  }, [storeId, saved]);

  const carried = useMemo(() => products.filter((product) => carriedAt(product, storeId)), [products, storeId]);
  const result = useMemo(
    () => (parsed && stocked ? validateOpeningSheet(parsed, carried, stocked) : null),
    [carried, parsed, stocked],
  );
  const storeName = stores.find((store) => store.id === storeId)?.name || 'this store';
  const waiting = stocked ? carried.filter((product) => product.active && !stocked.has(product.id)).length : null;

  const reset = () => {
    setParsed(null);
    setFileName('');
    setError(null);
  };

  const commit = async () => {
    if (!result || result.valid.length === 0) return;
    setCommitting(true);
    setError(null);
    try {
      const count = await onCommit(storeId, result.valid.flatMap((row) => (row.line ? [row.line] : [])));
      setSaved(count);
      reset();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : 'The opening stock could not be saved.');
    } finally {
      setCommitting(false);
    }
  };

  return (
    <div className="mt-6 bg-white border border-slate-200 rounded-xl shadow-xs overflow-hidden">
      <div className="p-5 border-b border-slate-200">
        <h2 className="text-lg font-black text-slate-900">Opening stock and costs</h2>
        <p className="text-sm text-slate-500">
          For products already in the catalogue. Download the sheet, fill in quantity, unit cost and reorder level, then upload it. Every line is saved at once.
        </p>
      </div>
      <div className="p-6 space-y-5">
        <div className="flex flex-wrap items-end gap-3">
          <label className="text-xs font-bold text-slate-700">
            Store
            <select
              value={storeId}
              onChange={(event) => { setStoreId(event.target.value); reset(); setSaved(null); }}
              className="mt-1 block w-64 rounded-lg border border-slate-300 bg-white px-3 py-2 text-sm"
            >
              <option value="" disabled>Choose a store</option>
              {stores.map((store) => <option key={store.id} value={store.id}>{store.name}</option>)}
            </select>
          </label>
          <button
            type="button"
            disabled={!storeId || !stocked}
            onClick={() => stocked && download(`opening-stock-${storeName.replace(/\W+/g, '-').toLowerCase()}.csv`, buildOpeningSheet(carried, stocked))}
            className="inline-flex items-center gap-2 rounded-lg border border-slate-300 px-3 py-2 text-xs font-bold text-slate-700 hover:bg-slate-50 disabled:opacity-50"
          >
            <Download className="h-4 w-4" /> Download sheet{waiting !== null ? ` (${waiting} products)` : ''}
          </button>
          <label className={`inline-flex items-center gap-2 rounded-lg bg-accent-600 px-3 py-2 text-xs font-bold text-white ${storeId ? 'cursor-pointer' : 'pointer-events-none opacity-50'}`}>
            <UploadCloud className="h-4 w-4" /> Upload filled sheet
            <input
              type="file"
              accept=".csv,.tsv,text/csv"
              className="hidden"
              onChange={(event) => {
                const file = event.target.files?.[0];
                event.target.value = '';
                if (!file) return;
                setSaved(null);
                void file.text().then((text) => {
                  setFileName(file.name);
                  setParsed(parseDelimited(text, file.name.endsWith('.tsv') ? '\t' : ','));
                });
              }}
            />
          </label>
        </div>

        {saved !== null && (
          <div className="flex items-center gap-2 rounded-lg border border-emerald-200 bg-emerald-50 px-4 py-3 text-sm font-semibold text-emerald-800">
            <CheckCircle2 className="h-4 w-4" /> Opening stock saved for {saved} product{saved === 1 ? '' : 's'} in {storeName}.
          </div>
        )}

        {parsed && !result && <p className="text-xs text-slate-500">Checking {fileName}…</p>}

        {result && (
          <div className="space-y-4">
            <p className="text-xs text-slate-500"><span className="font-bold text-slate-700">{fileName}</span> for {storeName}</p>
            <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
              <div className="rounded-lg border border-emerald-200 bg-emerald-50 p-4">
                <p className="text-[10px] font-black uppercase text-emerald-700">Ready to save</p>
                <p className="mt-1 text-xl font-black text-emerald-900">{result.valid.length}</p>
              </div>
              <div className="rounded-lg border border-rose-200 bg-rose-50 p-4">
                <p className="text-[10px] font-black uppercase text-rose-700">Rows with errors</p>
                <p className="mt-1 text-xl font-black text-rose-900">{result.invalid.length}</p>
              </div>
              <div className="rounded-lg border border-slate-200 bg-slate-50 p-4">
                <p className="text-[10px] font-black uppercase text-slate-500">Left blank</p>
                <p className="mt-1 text-xl font-black text-slate-900">{result.blank}</p>
              </div>
            </div>

            {result.invalid.length > 0 && (
              <div className="max-h-64 overflow-auto rounded-xl border border-rose-200">
                <table className="w-full text-left text-xs">
                  <thead className="bg-rose-50 text-[10px] uppercase tracking-wider text-rose-700">
                    <tr><th className="px-4 py-2">Row</th><th className="px-4 py-2">SKU</th><th className="px-4 py-2">Reason</th></tr>
                  </thead>
                  <tbody>
                    {result.invalid.slice(0, 50).map((row) => (
                      <tr key={row.rowNumber} className="border-t border-slate-100">
                        <td className="px-4 py-2 font-mono text-slate-500">{row.rowNumber}</td>
                        <td className="px-4 py-2 font-bold text-slate-800">{row.sku || '—'}</td>
                        <td className="px-4 py-2 text-rose-700">{row.errors.join('; ')}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}

            <div className="flex flex-wrap gap-2">
              <button type="button" onClick={reset} className="rounded-lg border border-slate-300 px-4 py-2.5 text-xs font-bold text-slate-700">
                Cancel
              </button>
              <button
                type="button"
                disabled={committing || result.valid.length === 0}
                onClick={() => void commit()}
                className="rounded-lg bg-emerald-700 px-4 py-2.5 text-xs font-black text-white disabled:cursor-not-allowed disabled:opacity-60"
              >
                {committing ? 'Saving…' : `Save opening stock for ${result.valid.length} product${result.valid.length === 1 ? '' : 's'}`}
              </button>
            </div>
            {error && (
              <div role="alert" className="rounded-lg border border-rose-200 bg-rose-50 px-4 py-3 text-sm font-semibold text-rose-800">
                Nothing was saved: {error}
              </div>
            )}
          </div>
        )}
      </div>
    </div>
  );
};
