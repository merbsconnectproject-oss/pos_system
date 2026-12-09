import React, { useEffect, useRef, useState } from 'react';
import { customerDisplayApi, type CustomerDisplayState } from '../customerDisplayApi';

/**
 * The customer screen, full screen on the counter's second monitor.
 *
 * Read-only and never signed in: it shows what the till last described and
 * nothing else. Sized from the viewport, because these screens run from a
 * 7-inch 800×480 panel to a full 15-inch monitor.
 */
const POLL_MS = 500;
/** "Thank you" stays this long if the cashier leaves the receipt open. */
const THANK_YOU_MS = 20_000;

const money = (amount: number | undefined, symbol = 'GH₵') =>
  `${symbol} ${(amount ?? 0).toLocaleString('en-GH', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;

const quantityText = (quantity: number) =>
  Number.isInteger(quantity) ? String(quantity) : quantity.toLocaleString('en-GH', { maximumFractionDigits: 3 });

export const CustomerDisplay: React.FC = () => {
  const [state, setState] = useState<CustomerDisplayState | null>(null);
  const [offline, setOffline] = useState(false);
  const [logoOk, setLogoOk] = useState(true);
  const [doneExpired, setDoneExpired] = useState(false);
  const version = useRef(-1);
  const listEnd = useRef<HTMLDivElement>(null);

  useEffect(() => {
    document.title = 'Radiance POS — Customer display';
    let stopped = false;
    let timer: ReturnType<typeof setTimeout>;
    const poll = async () => {
      try {
        const next = await customerDisplayApi.read(version.current);
        if (next) {
          version.current = next.version;
          setState(next.state);
          setLogoOk(true);
        }
        setOffline(false);
      } catch {
        // The server restarting, or not up yet after boot: keep asking.
        setOffline(true);
      }
      if (!stopped) timer = setTimeout(poll, POLL_MS);
    };
    void poll();
    return () => { stopped = true; clearTimeout(timer); };
  }, []);

  useEffect(() => {
    setDoneExpired(false);
    if (state?.phase !== 'DONE') return;
    const timer = setTimeout(() => setDoneExpired(true), THANK_YOU_MS);
    return () => clearTimeout(timer);
  }, [state]);

  // The newest line is the one the customer is watching the cashier ring up.
  useEffect(() => {
    listEnd.current?.scrollIntoView?.({ block: 'end' });
  }, [state?.lines.length]);

  const symbol = state?.currencySymbol || 'GH₵';
  const phase = offline || !state || (state.phase === 'DONE' && doneExpired) ? 'IDLE' : state.phase;

  if (phase === 'IDLE' || (phase === 'SALE' && state!.lines.length === 0)) {
    return (
      <main className="flex h-screen w-screen flex-col items-center justify-center gap-[4vh] bg-slate-950 p-[5vw] text-center text-white">
        {logoOk && (
          <img
            src="/api/customer-display/logo"
            alt=""
            onError={() => setLogoOk(false)}
            className="max-h-[35vh] max-w-[60vw] rounded-2xl bg-white object-contain p-[2vh]"
          />
        )}
        {state?.shopName && <h1 className="text-[min(7vw,9vh)] font-black leading-tight">{state.shopName}</h1>}
        <p className="text-[min(4vw,5vh)] font-semibold text-slate-300">Welcome</p>
      </main>
    );
  }

  const current = state!;
  const showChange = phase === 'PAYMENT' || phase === 'DONE';

  return (
    <main className="flex h-screen w-screen flex-col bg-slate-100 text-slate-900 landscape:flex-row">
      <section className="flex min-h-0 flex-1 flex-col bg-white">
        <header className="flex items-center justify-between gap-4 bg-slate-950 px-[3vw] py-[2vh] text-white">
          <span className="truncate text-[min(3.2vw,4.5vh)] font-black">{current.shopName || 'Your purchase'}</span>
          <span className="shrink-0 text-[min(2.4vw,3.4vh)] font-bold text-slate-300">
            {current.lines.length} {current.lines.length === 1 ? 'item' : 'items'}
          </span>
        </header>
        <div className="min-h-0 flex-1 overflow-hidden px-[3vw] py-[1.5vh]">
          <ul className="divide-y divide-slate-200">
            {current.lines.map((line, index) => (
              <li
                key={`${index}-${line.name}`}
                className={`flex items-baseline justify-between gap-4 py-[1.4vh] ${index === current.lines.length - 1 && phase === 'SALE' ? 'font-black' : ''}`}
              >
                <span className="min-w-0">
                  <span className="block truncate text-[min(2.8vw,4vh)] font-bold">{line.name}</span>
                  <span className="block text-[min(2.1vw,3vh)] text-slate-500">
                    {quantityText(line.quantity)} {line.unit} × {money(line.unitPrice, symbol)}
                  </span>
                </span>
                <span className="shrink-0 text-[min(2.8vw,4vh)] font-black tabular-nums">{money(line.lineTotal, symbol)}</span>
              </li>
            ))}
          </ul>
          <div ref={listEnd} />
        </div>
      </section>

      <aside className="flex shrink-0 flex-col justify-center gap-[2vh] bg-slate-950 px-[3vw] py-[3vh] text-white landscape:w-[38vw]">
        {phase === 'DONE' && <p className="text-[min(4vw,6vh)] font-black text-emerald-400">Thank you!</p>}
        {(current.discount ?? 0) > 0 && (
          <div className="flex justify-between text-[min(2.4vw,3.4vh)] text-slate-300">
            <span>Discount</span><span className="tabular-nums">− {money(current.discount, symbol)}</span>
          </div>
        )}
        {(current.tax ?? 0) > 0 && (
          <div className="flex justify-between text-[min(2.4vw,3.4vh)] text-slate-300">
            <span>Tax</span><span className="tabular-nums">{money(current.tax, symbol)}</span>
          </div>
        )}
        <div>
          <p className="text-[min(2.4vw,3.4vh)] font-bold uppercase tracking-wide text-slate-400">Total</p>
          <p className="text-[min(6.5vw,10vh)] font-black leading-none tabular-nums">{money(current.total, symbol)}</p>
        </div>
        {(current.saving ?? 0) > 0 && (
          <p className="rounded-xl bg-emerald-500/15 px-[1.5vw] py-[1vh] text-[min(2.6vw,3.6vh)] font-bold text-emerald-300">
            You saved {money(current.saving, symbol)}
          </p>
        )}
        {showChange && (current.paid ?? 0) > 0 && (
          <div className="flex justify-between text-[min(2.8vw,4vh)] text-slate-200">
            <span>Paid</span><span className="tabular-nums">{money(current.paid, symbol)}</span>
          </div>
        )}
        {showChange && (current.change ?? 0) > 0 && (
          <div className="rounded-2xl bg-white px-[2vw] py-[1.5vh] text-slate-950">
            <p className="text-[min(2.4vw,3.4vh)] font-bold uppercase tracking-wide text-slate-500">Your change</p>
            <p className="text-[min(5.5vw,8.5vh)] font-black leading-none tabular-nums">{money(current.change, symbol)}</p>
          </div>
        )}
      </aside>
    </main>
  );
};
