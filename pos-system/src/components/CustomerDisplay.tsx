import React, { useEffect, useRef, useState } from 'react';
import { CheckCircle2, ShoppingBag } from 'lucide-react';
import { customerDisplayApi, type CustomerDisplayState } from '../customerDisplayApi';

/**
 * The customer screen, full screen on the counter's second monitor.
 *
 * Read-only and never signed in: it shows what the till last described and
 * nothing else. One layout throughout — an empty sale is the same screen with
 * a placeholder where the items go — so the customer never sees it jump.
 * Sized from the viewport, because these screens run from a 7-inch 800×480
 * panel to a full 15-inch monitor.
 */
const POLL_MS = 500;
/** "Thank you" stays this long if the cashier leaves the receipt open. */
const THANK_YOU_MS = 20_000;

const money = (amount: number | undefined, symbol = 'GH₵') =>
  `${symbol} ${(amount ?? 0).toLocaleString('en-GH', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;

const quantityText = (quantity: number) =>
  Number.isInteger(quantity) ? String(quantity) : quantity.toLocaleString('en-GH', { maximumFractionDigits: 3 });

const useClock = () => {
  const [now, setNow] = useState(() => new Date());
  useEffect(() => {
    const timer = setInterval(() => setNow(new Date()), 15_000);
    return () => clearInterval(timer);
  }, []);
  return now;
};

const SummaryRow: React.FC<{ label: string; value: string; tone?: string }> = ({ label, value, tone = 'text-slate-600' }) => (
  <div className={`flex items-baseline justify-between gap-4 text-[clamp(13px,min(1.7vw,2.6vh),26px)] ${tone}`}>
    <span>{label}</span>
    <span className="font-semibold tabular-nums">{value}</span>
  </div>
);

export const CustomerDisplay: React.FC = () => {
  const [state, setState] = useState<CustomerDisplayState | null>(null);
  const [offline, setOffline] = useState(false);
  // Which shop's logo failed to load, so it is asked for again only when the shop changes.
  const [logoFailedFor, setLogoFailedFor] = useState<string | null>(null);
  const [logoLoaded, setLogoLoaded] = useState(false);
  const [doneExpired, setDoneExpired] = useState(false);
  const version = useRef(-1);
  const listEnd = useRef<HTMLDivElement>(null);
  const now = useClock();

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
  const cleared = offline || !state || state.phase === 'IDLE' || (state.phase === 'DONE' && doneExpired);
  const phase = cleared ? 'IDLE' : state!.phase;
  const lines = cleared ? [] : state!.lines;
  const figures = cleared ? {} as Partial<CustomerDisplayState> : state!;
  const showPayment = (phase === 'PAYMENT' || phase === 'DONE') && (figures.paid ?? 0) > 0;
  const itemCount = lines.length;

  return (
    <main className="flex h-screen w-screen flex-col gap-[1.6vh] overflow-hidden bg-slate-100 p-[1.6vh] text-slate-900">
      {/* Who the customer is buying from, and when. */}
      <header className="flex items-center justify-between gap-6 rounded-2xl border border-slate-200 bg-white px-[2vw] py-[1.4vh] shadow-sm">
        <div className="flex min-w-0 items-center gap-[1.2vw]">
          {logoFailedFor !== (state?.shopName ?? '') && (
            <img
              key={state?.shopName ?? ''}
              src="/api/customer-display/logo"
              alt=""
              onLoad={() => setLogoLoaded(true)}
              onError={() => { setLogoLoaded(false); setLogoFailedFor(state?.shopName ?? ''); }}
              className={`h-[clamp(36px,7vh,88px)] w-auto max-w-[18vw] rounded-lg border border-slate-200 bg-white object-contain p-1 ${logoLoaded ? '' : 'hidden'}`}
            />
          )}
          <div className="min-w-0">
            <p className="truncate text-[clamp(16px,min(2.4vw,3.6vh),36px)] font-black tracking-tight">
              {state?.shopName || 'Welcome'}
            </p>
            <p className="text-[clamp(11px,min(1.3vw,2vh),18px)] font-semibold uppercase tracking-[0.14em] text-slate-400">
              Customer display
            </p>
          </div>
        </div>
        <div className="shrink-0 text-right">
          <p className="text-[clamp(16px,min(2.2vw,3.3vh),32px)] font-black tabular-nums">
            {now.toLocaleTimeString('en-GH', { hour: '2-digit', minute: '2-digit' })}
          </p>
          <p className="flex items-center justify-end gap-2 text-[clamp(11px,min(1.3vw,2vh),18px)] text-slate-500">
            <span className={`inline-block h-2 w-2 rounded-full ${offline ? 'bg-slate-300' : 'bg-emerald-500'}`} aria-hidden />
            {offline ? 'Connecting…' : now.toLocaleDateString('en-GH', { weekday: 'short', day: 'numeric', month: 'short', year: 'numeric' })}
          </p>
        </div>
      </header>

      <div className="flex min-h-0 flex-1 flex-col gap-[1.6vh] landscape:flex-row">
        {/* The items, as the cashier rings them up. */}
        <section className="flex min-h-0 flex-1 flex-col overflow-hidden rounded-2xl border border-slate-200 bg-white shadow-sm">
          <div className="flex items-center justify-between border-b border-slate-200 px-[2vw] py-[1.4vh]">
            <h2 className="text-[clamp(13px,min(1.6vw,2.5vh),24px)] font-black uppercase tracking-[0.12em] text-slate-500">Your items</h2>
            <span className="rounded-full border border-slate-200 bg-slate-50 px-3 py-0.5 text-[clamp(12px,min(1.4vw,2.2vh),20px)] font-bold tabular-nums text-slate-600">
              {itemCount} {itemCount === 1 ? 'item' : 'items'}
            </span>
          </div>

          {itemCount === 0 ? (
            <div className="flex flex-1 items-center justify-center p-[3vh]">
              <div className="flex h-full max-h-[48vh] w-full max-w-[60vw] flex-col items-center justify-center gap-[1.6vh] rounded-2xl border-2 border-dashed border-slate-200 text-center">
                <ShoppingBag className="h-[clamp(32px,8vh,96px)] w-[clamp(32px,8vh,96px)] text-slate-300" strokeWidth={1.5} />
                <p className="text-[clamp(14px,min(1.9vw,2.9vh),28px)] font-bold text-slate-400">Your items will appear here</p>
              </div>
            </div>
          ) : (
            <>
              <div className="grid grid-cols-[minmax(0,1fr)_auto_auto] gap-x-[2vw] border-b border-slate-200 bg-slate-50 px-[2vw] py-[1vh] text-[clamp(11px,min(1.3vw,2vh),18px)] font-bold uppercase tracking-wider text-slate-400">
                <span>Item</span>
                <span className="text-right">Qty × Price</span>
                <span className="min-w-[14vw] text-right">Amount</span>
              </div>
              <div className="min-h-0 flex-1 overflow-hidden">
                {lines.map((line, index) => {
                  const latest = index === lines.length - 1 && phase === 'SALE';
                  return (
                    <div
                      key={`${index}-${line.name}`}
                      className={`grid grid-cols-[minmax(0,1fr)_auto_auto] items-center gap-x-[2vw] border-b border-l-4 border-b-slate-100 px-[2vw] py-[1.3vh] ${latest ? 'border-l-accent-500 bg-accent-50' : 'border-l-transparent'}`}
                    >
                      <span className="truncate text-[clamp(14px,min(2vw,3vh),30px)] font-bold">{line.name}</span>
                      <span className="text-right text-[clamp(12px,min(1.6vw,2.4vh),24px)] tabular-nums text-slate-500">
                        {quantityText(line.quantity)} {line.unit} × {money(line.unitPrice, symbol)}
                      </span>
                      <span className="min-w-[14vw] text-right text-[clamp(14px,min(2vw,3vh),30px)] font-black tabular-nums">
                        {money(line.lineTotal, symbol)}
                      </span>
                    </div>
                  );
                })}
                <div ref={listEnd} />
              </div>
            </>
          )}
        </section>

        {/* What it comes to. */}
        <aside className="flex shrink-0 flex-col gap-[1.6vh] landscape:w-[34vw]">
          <section className="flex flex-1 flex-col rounded-2xl border border-slate-200 bg-white shadow-sm">
            <h2 className="border-b border-slate-200 px-[2vw] py-[1.4vh] text-[clamp(13px,min(1.6vw,2.5vh),24px)] font-black uppercase tracking-[0.12em] text-slate-500">
              Summary
            </h2>
            <div className="flex flex-1 flex-col justify-end gap-[1.2vh] px-[2vw] py-[2vh]">
              <SummaryRow label="Subtotal" value={money(figures.subtotal, symbol)} />
              {(figures.discount ?? 0) > 0 && <SummaryRow label="Discount" value={`− ${money(figures.discount, symbol)}`} />}
              {(figures.tax ?? 0) > 0 && <SummaryRow label="Tax" value={money(figures.tax, symbol)} />}
              <div className="mt-[0.6vh] border-t-2 border-slate-900 pt-[1.4vh]">
                <p className="text-[clamp(12px,min(1.5vw,2.3vh),22px)] font-bold uppercase tracking-[0.14em] text-slate-500">Total</p>
                <p className="text-[clamp(30px,min(5.4vw,8.5vh),110px)] font-black leading-none tracking-tight tabular-nums">
                  {money(figures.total, symbol)}
                </p>
              </div>
              {(figures.saving ?? 0) > 0 && (
                <p className="rounded-xl border border-emerald-200 bg-emerald-50 px-[1.2vw] py-[0.9vh] text-center text-[clamp(13px,min(1.7vw,2.6vh),26px)] font-bold text-emerald-700">
                  You saved {money(figures.saving, symbol)}
                </p>
              )}
            </div>
          </section>

          {(showPayment || phase === 'DONE') && (
            <section className={`rounded-2xl border-2 bg-white px-[2vw] py-[1.8vh] shadow-sm ${phase === 'DONE' ? 'border-emerald-500' : 'border-slate-200'}`}>
              {phase === 'DONE' && (
                <p className="mb-[1.2vh] flex items-center gap-2 text-[clamp(16px,min(2.4vw,3.6vh),36px)] font-black text-emerald-700">
                  <CheckCircle2 className="h-[1.1em] w-[1.1em]" /> Thank you!
                </p>
              )}
              {showPayment && (
                <div className="space-y-[1vh]">
                  <SummaryRow label="Paid" value={money(figures.paid, symbol)} tone="text-slate-700" />
                  <div className="flex items-baseline justify-between gap-4 border-t border-slate-200 pt-[1vh]">
                    <span className="text-[clamp(13px,min(1.7vw,2.6vh),26px)] font-bold text-slate-700">Your change</span>
                    <span className="text-[clamp(22px,min(3.6vw,5.6vh),72px)] font-black tabular-nums text-emerald-700">
                      {money(figures.change, symbol)}
                    </span>
                  </div>
                </div>
              )}
            </section>
          )}
        </aside>
      </div>
    </main>
  );
};
