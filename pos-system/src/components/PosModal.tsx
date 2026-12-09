import React, { useState, useEffect, useRef } from 'react';
import {
  X,
  Search,
  ShoppingCart,
  Trash2,
  Plus,
  Minus,
  PauseCircle,
  Receipt,
  Printer,
  CheckCircle2,
  Barcode,
  Smartphone,
  CreditCard,
  Building2,
  DollarSign,
  ArrowLeft,
  User,
  ShieldAlert,
  Percent,
  Calculator,
  Tag,
  Phone,
  AlertTriangle,
  Clock,
  List,
  LayoutGrid,
  Rows3,
  Maximize2,
  Minimize2,
} from 'lucide-react';
import {
  Product,
  CartItem,
  CompletedSale,
  Outlet,
  PaymentMethod,
  PaymentSplit,
  Customer,
  ShiftInfo,
} from '../types';
import { findByBarcodeOrSku } from '../catalogue';
import type { PermissionSet } from '../permissions';
import { useScanner } from '../useScanner';
import { createBlock, issueReceiptNumber, remainingInBlock } from '../receiptSequence';
import { receiptsApi } from '../receiptsApi';
import { ThermalReceiptSlip } from './ThermalReceiptSlip';
import type { ReceiptBranding } from './ThermalReceiptSlip';
import { printReceipt } from '../printService';
import { formatQuantity, lineTotal, moneyEquals, roundMoney, roundQuantity, settleCash, sumMoney, taxOn } from '../money';
import { ManagerPinModal } from './ManagerPinModal';
import {
  cartDiscountAmount,
  clampLineDiscount,
  floorFor,
  needsApproval,
  priceLevelFor,
  unitPriceFor,
  customerRateSaving,
  type BranchPrice,
} from '../discounts';
import { pricingApi } from '../productsApi';
import { heldSalesApi, type HeldSaleWire } from '../heldSalesApi';
import { catalogueApi, type CatalogueListItem } from '../catalogueApi';
import { ProductCategoryVisual } from './ProductCategoryVisual';
import { carriedAt } from '../productStores';
import { customerDisplayApi, describeCart, type CustomerDisplayState } from '../customerDisplayApi';

const PAYMENT_METHOD_LABELS: Record<PaymentMethod, string> = {
  cash: 'Cash',
  momo: 'Mobile Money',
  card: 'Card',
  transfer: 'Bank Transfer',
};

/**
 * The database list is authoritative. Product-derived names are only a
 * continuity fallback when the list endpoint is temporarily unavailable.
 */
export const posCategoryOptions = (
  catalogueCategories: CatalogueListItem[] | null,
  products: Product[],
  outletId: string,
) => {
  const names = catalogueCategories !== null
    ? catalogueCategories.filter((category) => category.active).map((category) => category.name)
    : products
        .filter((product) => product.active && carriedAt(product, outletId))
        .map((product) => product.category);
  return ['All', ...Array.from(new Set(names.filter(Boolean))).sort((a, b) => a.localeCompare(b))];
};

interface PosModalProps {
  isOpen: boolean;
  onClose: () => void;
  products: Product[];
  currentOutlet: Outlet;
  customers: Customer[];
  shiftInfo: ShiftInfo;
  onOpenShift: () => void;
  /**
   * FR-CUST-03: saved by the server, which owns the id and decides whether
   * that number already belongs to somebody. The saved record comes back and
   * is what gets attached — a locally invented id would match no customer.
   */
  onAddCustomer: (customer: Customer) => Promise<Customer>;
  /**
   * BR-6: the server issues the receipt number, so this returns the committed
   * sale rather than accepting one. The number is printed and handed over — it
   * has to be the one the database recorded, not one this screen guessed.
   *
   * Resolves to null when the sale was refused; the cart is kept so the cashier
   * can fix it rather than losing what they rang up.
   */
  onSaleCompleted: (sale: CompletedSale) => Promise<CompletedSale | null>;
  permissions: PermissionSet;
  /**
   * FR-POS-10: the largest discount this cashier may give unapproved, as a
   * percentage. The server enforces it too and is the authority; this is so
   * the cashier is told before the customer is, not after.
   */
  discountCeilingPercent: number;
  onLockSession?: () => void;
  /**
   * FR-SET-01: the configured currency, not a compiled-in one. The till used to
   * print "GHS (GH₵)" whatever Settings said, which made the setting a lie on
   * every screen a cashier actually looks at.
   */
  currencyCode: string;
  currencySymbol: string;
  /**
   * FR-SET-01: the tax rate from Settings, or zero while tax is off. Added on
   * top of the discounted bill; the server charges the same and refuses a
   * payment that does not cover it.
   */
  taxRatePercent: number;
  /**
   * FR-SET-01, FR-SET-02: whose shop is on the slip handed over.
   *
   * Assembled once by the app from Settings and the outlet, so the receipt the
   * customer is given and the one reprinted from the history carry the same
   * header. This screen used to have no idea what the business was called.
   */
  receiptBranding: ReceiptBranding;
  /**
   * Who is signed in. The shift's cashier is the authority for the title bar
   * (the drawer belongs to whoever opened it); this is the fallback for the
   * moment before the shift record has loaded.
   */
  currentUserName: string;
  /**
   * Whether a sale prints on its own, and from what bill. Below the minimum
   * the sale and its receipt are stored exactly the same; only the paper is
   * saved. The cashier can override either way for the sale in hand.
   */
  autoPrintReceipt: boolean;
  receiptPrintMinimum: number;
  /** The paper this outlet's printer takes; it used to be 80mm whatever Settings said. */
  receiptPrinterWidth: '80mm' | '58mm';
}

export const PosModal: React.FC<PosModalProps> = ({
  isOpen,
  onClose,
  products,
  currentOutlet,
  customers,
  shiftInfo,
  onOpenShift,
  onAddCustomer,
  onSaleCompleted,
  permissions,
  discountCeilingPercent,
  onLockSession,
  currencyCode,
  currencySymbol,
  taxRatePercent,
  receiptBranding,
  currentUserName,
  autoPrintReceipt,
  receiptPrintMinimum,
  receiptPrinterWidth,
}) => {
  const canOversell = permissions.has('stock.oversell');
  const canDiscount = permissions.has('sale.discount');
  const searchInputRef = useRef<HTMLInputElement>(null);

  /**
   * NFR-12: the highlighted search result, so a sale needs no mouse.
   *
   * <p>The results were a list of buttons and nothing else — reachable only by
   * clicking. A cashier with a scanner in one hand and a customer waiting cannot
   * put the scanner down to point at a screen, which is what "core selling
   * requires no mouse" is protecting.
   */
  const [highlighted, setHighlighted] = useState(0);
  /**
   * The till is a window, not a fixed sheet. A cashier on a small counter screen
   * wants every pixel; one checking stock in the app behind it wants the till out
   * of the way without losing the cart. Minimised keeps this component mounted,
   * so the cart, the held sales and the receipt block all survive the round trip.
   */
  const [windowState, setWindowState] = useState<'normal' | 'maximized' | 'minimized'>('normal');
  const [selectedCategory, setSelectedCategory] = useState<string>('All');
  const [catalogueCategories, setCatalogueCategories] = useState<CatalogueListItem[] | null>(null);
  const [categoriesUnavailable, setCategoriesUnavailable] = useState(false);
  const [catalogueView, setCatalogueView] = useState<'list' | 'grid' | 'table'>('list');
  const [searchQuery, setSearchQuery] = useState('');
  const [cart, setCart] = useState<CartItem[]>([]);
  const [selectedCustomer, setSelectedCustomer] = useState<Customer | null>(null);
  const [customerSearchPhone, setCustomerSearchPhone] = useState('');
  const [cartDiscountPercent, setCartDiscountPercent] = useState<number>(0);
  /** FR-POS-10: set when the bill concession passed the seller's own ceiling. */
  const [cartDiscountApproverId, setCartDiscountApproverId] = useState<string | undefined>();
  const [cartDiscountApprovalPin, setCartDiscountApprovalPin] = useState<string | undefined>();
  const [cartDiscountApprover, setCartDiscountApprover] = useState<string | undefined>();
  /** The concession waiting on a manager's PIN, if one is. */
  const [pendingCartDiscount, setPendingCartDiscount] = useState<number | null>(null);
  const [discountDraft, setDiscountDraft] = useState('0');
  const [heldCarts, setHeldCarts] = useState<Array<{ id: string; label: string; items: CartItem[]; customer: Customer | null; total: number; heldAt: string }>>([]);
  const [holdLabel, setHoldLabel] = useState('');
  const [holdModalOpen, setHoldModalOpen] = useState(false);
  const [heldDrawerOpen, setHeldDrawerOpen] = useState(false);
  const [discountModalOpen, setDiscountModalOpen] = useState(false);
  const [customerSaving, setCustomerSaving] = useState(false);
  const [customerError, setCustomerError] = useState<string | null>(null);
  const [customerModalOpen, setCustomerModalOpen] = useState(false);
  const [unitPickerProduct, setUnitPickerProduct] = useState<Product | null>(null);
  const [newCustomerName, setNewCustomerName] = useState('');
  const [newCustomerPhone, setNewCustomerPhone] = useState('');
  const [newCustomerType, setNewCustomerType] = useState<Customer['customerType'] | ''>('');
  const [inlineNotice, setInlineNotice] = useState<{ type: 'warning' | 'error' | 'success'; title: string; message: string } | null>(null);

  const cartFromHeld = (held: HeldSaleWire): CartItem[] => held.lines.map((line) => {
    const known = products.find((product) => product.id === line.productId);
    const product = known ?? {
      id: line.productId, name: line.productName, sku: line.sku, category: 'Hardware & Tools' as Product['category'],
      brand: '', description: '', barcodes: [], baseUnit: line.selectedUnit as Product['baseUnit'],
      sellingUnits: [], retailPrice: line.unitPrice, tradePrice: line.unitPrice, floorPrice: line.unitPrice,
      costPrice: {}, stock: {}, minStockAlert: {}, imageUrl: '', salesCount: 0, active: false,
    };
    return {
      product, selectedUnit: line.selectedUnit, conversionFactor: line.conversionFactor,
      quantity: line.quantity, unitPrice: line.unitPrice, discount: line.discount,
      lineTotal: line.lineTotal, frozenCostPrice: line.frozenCostPrice,
    };
  });

  useEffect(() => {
    if (!isOpen || currentOutlet.id === 'all-outlets') return;
    let active = true;
    heldSalesApi.list(currentOutlet.id).then((rows) => {
      if (!active) return;
      setHeldCarts(rows.map((held) => ({
        id: held.id, label: held.label, items: cartFromHeld(held),
        customer: held.customerId ? customers.find((customer) => customer.id === held.customerId) || {
          id: held.customerId, name: held.customerName || 'Customer', phone: held.customerPhone || '',
          email: '', address: '', customerType: 'retail', totalPurchased: 0, salesCount: 0, discountRate: 0, active: true,
        } : null,
        total: held.total / 100, heldAt: new Date(held.heldAt).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' }),
      })));
    }).catch(() => { /* the POS remains usable; the server will retry on reopen */ });
    return () => { active = false; };
  }, [isOpen, currentOutlet.id, products, customers]);

  useEffect(() => {
    if (!isOpen) return;
    let active = true;
    setCategoriesUnavailable(false);
    catalogueApi.list('categories')
      .then((categories) => {
        if (active) setCatalogueCategories(categories);
      })
      .catch(() => {
        if (active) {
          setCatalogueCategories(null);
          setCategoriesUnavailable(true);
        }
      });
    return () => { active = false; };
  }, [isOpen]);

  // Payment modal states
  const [paymentModalOpen, setPaymentModalOpen] = useState(false);
  const [activePaymentTab, setActivePaymentTab] = useState<'cash' | 'momo' | 'card' | 'transfer' | 'split'>('cash');
  const [cashTendered, setCashTendered] = useState<string>('');
  
  // MoMo details
  const [momoProvider, setMomoProvider] = useState<'MTN MoMo' | 'Telecel Cash' | 'AT Money'>('MTN MoMo');
  const [momoPhone, setMomoPhone] = useState('');
  const [momoReference, setMomoReference] = useState('');
  const [momoVerified, setMomoVerified] = useState(false);

  // FR-PAY-04 / C-15: split across two or more methods, with a live remaining balance.
  const [splitParts, setSplitParts] = useState<{ id: string; method: PaymentMethod; amount: number; reference: string }[]>([
    { id: 'split-1', method: 'cash', amount: 0, reference: '' },
    { id: 'split-2', method: 'momo', amount: 0, reference: '' },
  ]);
  const [cardReference, setCardReference] = useState('');
  const [transferReference, setTransferReference] = useState('');
  const [externalPaymentVerified, setExternalPaymentVerified] = useState(false);

  // Receipt modal state
  const [completedSale, setCompletedSale] = useState<CompletedSale | null>(null);
  const [receiptReprint, setReceiptReprint] = useState(false);
  const [receiptPrintStatus, setReceiptPrintStatus] = useState<'ready' | 'sent' | 'failed'>('ready');
  const [mobileCartDrawerOpen, setMobileCartDrawerOpen] = useState(false);

  // Manager PIN modal state for Floor Price Override (BR-10)
  const [floorOverrideTarget, setFloorOverrideTarget] = useState<{ productId: string; requestedPrice: number } | null>(null);

  // Barcode simulation
  const [barcodeInput, setBarcodeInput] = useState('');
  const [scanNotice, setScanNotice] = useState<string | null>(null);
  // FR-POS-05: a rescanned product flashes its existing line rather than adding a second.
  const [flashLineKey, setFlashLineKey] = useState<string | null>(null);
  // C-18 / FR-RCPT-05: a print failure never blocks or reverses a committed sale.
  const [printFailed, setPrintFailed] = useState(false);
  // C-21: an insufficient-stock strip, not a modal — it must not block the counter.
  const [unknownBarcode, setUnknownBarcode] = useState<string | null>(null);
  const [committing, setCommitting] = useState(false);
  // Read at the moment of a key press or click rather than from the render
  // that set up the listener: the Enter shortcut used to act on the payment as
  // it stood when the panel opened, so every typed amount read as nothing.
  const finalizeRef = useRef<(print: boolean) => void>(() => {});
  // A second Enter or click while the first sale is with the server would send
  // a second sale under a fresh id: the same goods, charged twice.
  const committingRef = useRef(false);
  const [receiptBlock, setReceiptBlock] = useState(() =>
    createBlock(currentOutlet.receiptPrefix, shiftInfo.terminalId || '01', 4312),
  );
  const [oversellPrompt, setOversellPrompt] = useState<{
    product: Product;
    unitIndex: number;
    available: number;
    requested: number;
    unitName: string;
  } | null>(null);

  // App opens the counter only in a real store, never in "All stores".
  const outletId = currentOutlet.id;

  // Reset category and cart when active outlet changes
  useEffect(() => {
    setSelectedCategory('All');
    setCart([]);
  }, [currentOutlet.id]);

  /**
   * FR-PRICE-03: this branch's own prices, where it set any. The server holds a
   * sale to them, so a till charging the shared price instead would have its
   * difference counted as a discount — and refused past the cashier's ceiling.
   * Read on every opening so a price changed in the back office applies.
   */
  const [branchPrices, setBranchPrices] = useState<Map<string, BranchPrice>>(new Map());
  useEffect(() => {
    if (!isOpen || outletId === 'all-outlets') return;
    let active = true;
    pricingApi.atBranch(outletId)
      .then((rows) => {
        if (active) setBranchPrices(new Map(rows.map((row) => [row.productId, row])));
      })
      // Offline or not yet allowed: the shared prices still sell, and the
      // server says so if this branch differs.
      .catch(() => { if (active) setBranchPrices(new Map()); });
    return () => { active = false; };
  }, [isOpen, outletId]);

  // Product Catalogue → Catalogue Setup is the single source of truth. This
  // means a category added by a merchant appears at the till without a code
  // change or a new installer.
  const categories = React.useMemo(
    () => posCategoryOptions(catalogueCategories, products, outletId),
    [catalogueCategories, products, outletId],
  );

  // A category pill that no longer exists would filter the catalogue to nothing.
  useEffect(() => {
    if (!categories.includes(selectedCategory)) setSelectedCategory('All');
  }, [categories, selectedCategory]);

  // Calculate totals
  const subtotal = sumMoney(cart.map((item) => item.lineTotal));
  // FR-POS-10: after the line discounts, which is how the server resolves it.
  const discountTotal = cartDiscountAmount(subtotal, cartDiscountPercent);
  const netTotal = Math.max(0, roundMoney(subtotal - discountTotal));
  const taxTotal = taxOn(netTotal, taxRatePercent);
  const total = roundMoney(netTotal + taxTotal);
  // FR-PRICE-05: already inside the line prices; shown so the cashier can see
  // it was applied rather than add a cart discount on top of it.
  const customerRateTotal = sumMoney(cart.map((item) => {
    const unit = item.product.sellingUnits?.find((candidate) => candidate.name === item.selectedUnit);
    return customerRateSaving(item.product,
      { price: unit?.price, tradePrice: unit?.tradePrice, conversionFactor: item.conversionFactor },
      selectedCustomer, item.quantity, item.unitPrice, branchPrices.get(item.product.id));
  }));
  // Which of the two complete buttons is highlighted and taken by Enter.
  const printByDefault = autoPrintReceipt && total >= receiptPrintMinimum;
  const cashTenderedNum = parseFloat(cashTendered) || 0;
  const cashSettlement = settleCash(total, cashTenderedNum);
  const changeDue = cashSettlement.changeDue;
  const splitTotal = sumMoney(splitParts.map((part) => part.amount));
  const splitRemaining = roundMoney(total - splitTotal);

  // FR-POS-03..06: scanner keystrokes reach the cart wherever focus sits.
  useScanner({
    enabled: isOpen && windowState !== 'minimized' && !paymentModalOpen && !completedSale,
    onScan: (code) => {
      // The code was typed into the search box by the type-to-search capture
      // below; the scanner owns it from here, so clear what it left behind.
      setSearchQuery('');
      setHighlighted(0);
      const stocked = products.filter(
        (p) => carriedAt(p, outletId),
      );
      const match = findByBarcodeOrSku(stocked, code);
      if (!match) {
        // C-19 / FR-POS-07: an unknown code is an inline strip, never a modal.
        setUnknownBarcode(code);
        return;
      }
      setUnknownBarcode(null);
      const unitIndex = match.product.sellingUnits?.findIndex((unit) => unit.name === match.unitName);
      handleAddToCart(match.product, unitIndex !== undefined && unitIndex >= 0 ? unitIndex : undefined);
    },
  });

  // Keyboard shortcut listener
  useEffect(() => {
    if (!isOpen) return;
    const handleKeyDown = (e: KeyboardEvent) => {
      // Minimised, the till is a dock strip; it must not eat the keyboard of
      // whatever screen the cashier minimised it to look at. Enter restores it.
      if (windowState === 'minimized') {
        if (e.key === 'Enter' && document.activeElement === document.body) {
          e.preventDefault();
          setWindowState('normal');
        }
        return;
      }

      // NFR-12. The payment step was the last part of a sale that needed a
      // pointer: F2 opened it, the cash field took focus, and then the only way
      // to finish was to click. Enter finishes it; Escape steps back to the cart
      // rather than abandoning the sale.
      if (paymentModalOpen && !completedSale) {
        if (e.key === 'Enter') {
          e.preventDefault();
          finalizeRef.current(printByDefault);
        } else if (e.key === 'Escape') {
          e.preventDefault();
          setPaymentModalOpen(false);
        }
        return;
      }

      if (e.key === 'F11') {
        // The browser's own full-screen is the wrong tool here: the app chrome
        // behind the till should stay put, only the till window grows.
        e.preventDefault();
        setWindowState((state) => (state === 'maximized' ? 'normal' : 'maximized'));
        return;
      }

      if (e.key === 'Escape' && !paymentModalOpen && !completedSale) {
        onClose();
      } else if (e.key === 'F2' && cart.length > 0 && !paymentModalOpen) {
        e.preventDefault();
        setPaymentModalOpen(true);
      } else if (e.key === 'F3' && cart.length > 0 && !paymentModalOpen) {
        e.preventDefault();
        setHoldModalOpen(true);
      } else if (e.key === 'F4' && !paymentModalOpen) {
        e.preventDefault();
        searchInputRef.current?.focus();
      } else if (e.key === 'F9' && !paymentModalOpen) {
        e.preventDefault();
        onLockSession?.();
      }
    };
    window.addEventListener('keydown', handleKeyDown);
    return () => window.removeEventListener('keydown', handleKeyDown);
  }, [isOpen, cart, paymentModalOpen, completedSale, windowState, printByDefault]);

  /**
   * FR-POS-04 / NFR-12: type anywhere, search starts.
   *
   * The search box previously had to be clicked or reached with F4, so a cashier
   * who simply started typing a product name watched their keystrokes go
   * nowhere. Anything printable typed outside a field is treated as the start of
   * a product search and routed into the box, focus and all.
   *
   * It stays out of the way of the scanner (which reads raw key events wherever
   * focus sits), of any field the cashier is already in, and of the overlays that
   * are meant to hold attention — payment, the receipt, the PIN prompts.
   */
  const typingBlocked =
    paymentModalOpen ||
    Boolean(completedSale) ||
    holdModalOpen ||
    heldDrawerOpen ||
    discountModalOpen ||
    customerModalOpen ||
    Boolean(unitPickerProduct) ||
    Boolean(floorOverrideTarget);

  useEffect(() => {
    if (!isOpen || windowState === 'minimized' || typingBlocked || !shiftInfo.isOpen) return;

    const handleTyping = (event: KeyboardEvent) => {
      if (event.ctrlKey || event.metaKey || event.altKey) return;
      if (event.key.length !== 1) return;
      // Space is how a keyboard user presses the focused button, and it is never
      // a useful first character of a search.
      if (event.key === ' ') return;

      const active = document.activeElement as HTMLElement | null;
      if (active === searchInputRef.current) return;
      const tag = active?.tagName;
      if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || active?.isContentEditable) return;

      event.preventDefault();
      setSearchQuery(event.key);
      setHighlighted(0);
      searchInputRef.current?.focus();
    };

    window.addEventListener('keydown', handleTyping);
    return () => window.removeEventListener('keydown', handleTyping);
  }, [isOpen, windowState, typingBlocked, shiftInfo.isOpen]);

  // A till that was minimised when something else closed it (an idle lock, say)
  // must come back as a till, not as the dock strip it was left in.
  useEffect(() => {
    if (isOpen) setWindowState((state) => (state === 'minimized' ? 'normal' : state));
  }, [isOpen]);

  // Opening the till puts the caret where selling starts.
  useEffect(() => {
    if (!isOpen || windowState === 'minimized' || !shiftInfo.isOpen) return;
    const frame = requestAnimationFrame(() => searchInputRef.current?.focus());
    return () => cancelAnimationFrame(frame);
  }, [isOpen, windowState, shiftInfo.isOpen]);

  // The customer screen follows the till. Sent on change only, never on a
  // timer, and a failure is silent: no second monitor must cost a sale.
  const shopName = receiptBranding.outletName || receiptBranding.companyName || currentOutlet?.name || '';
  const customerView: CustomerDisplayState = !isOpen
    ? { phase: 'IDLE', shopName, currencySymbol, lines: [] }
    : completedSale
      ? describeCart(completedSale.items, {
          phase: 'DONE', shopName, currencySymbol,
          subtotal: completedSale.subtotal, discount: completedSale.discountTotal, tax: completedSale.taxTotal,
          total: completedSale.total, saving: completedSale.customerSaving,
          paid: sumMoney(completedSale.payments.map((payment) => payment.amount)), change: completedSale.changeDue,
        })
      : describeCart(cart, {
          phase: cart.length === 0 ? 'IDLE' : paymentModalOpen ? 'PAYMENT' : 'SALE', shopName, currencySymbol,
          subtotal, discount: discountTotal, tax: taxTotal, total, saving: customerRateTotal,
          paid: paymentModalOpen && activePaymentTab === 'cash' ? cashTenderedNum : undefined,
          change: paymentModalOpen && activePaymentTab === 'cash' ? changeDue : undefined,
        });
  const customerViewKey = JSON.stringify(customerView);
  const lastCustomerView = useRef('');
  useEffect(() => {
    if (!permissions.has('pos.sell') || customerViewKey === lastCustomerView.current) return;
    const timer = setTimeout(() => {
      lastCustomerView.current = customerViewKey;
      customerDisplayApi.show(JSON.parse(customerViewKey)).catch(() => { lastCustomerView.current = ''; });
    }, 150);
    return () => clearTimeout(timer);
  }, [customerViewKey, permissions]);

  if (!isOpen) return null;

  // Add product to cart with selling unit support & trade pricing
  const handleAddToCart = (product: Product, unitIndex?: number, options?: { force?: boolean }) => {
    if (unitIndex === undefined && product.sellingUnits && product.sellingUnits.length > 1) {
      setUnitPickerProduct(product);
      return;
    }

    const selectedUnitIndex = unitIndex ?? 0;
    const unit = product.sellingUnits && product.sellingUnits[selectedUnitIndex]
      ? product.sellingUnits[selectedUnitIndex]
      : { name: product.baseUnit, conversionFactor: 1, price: product.retailPrice, tradePrice: product.tradePrice };

    // FR-PRICE-04 · FR-PRICE-05: the customer's level, then their agreed rate.
    const unitPrice = priceFor(product, unit, selectedCustomer);
    const frozenCost = frozenCostFor(product, unit.conversionFactor);

    // BR-9 / FR-POS-13: negative stock is blocked unless the user holds stock.oversell.
    const stockOnHand = product.stock[outletId] || 0;
    const alreadyInCart = cart
      .filter((item) => item.product.id === product.id)
      .reduce((sum, item) => sum + item.quantity * item.conversionFactor, 0);
    const requestedBase = roundQuantity(alreadyInCart + unit.conversionFactor);
    if (requestedBase > stockOnHand && !options?.force) {
      setOversellPrompt({
        product,
        unitIndex: selectedUnitIndex,
        available: stockOnHand,
        requested: requestedBase,
        unitName: unit.name,
      });
      return;
    }

    // FR-POS-05: a rescan increments the existing line and flashes it.
    const lineKey = `${product.id}-${unit.name}`;
    const lineExists = cart.some(
      (item) => item.product.id === product.id && item.selectedUnit === unit.name,
    );
    if (lineExists) {
      setFlashLineKey(lineKey);
      window.setTimeout(() => setFlashLineKey(null), 700);
    }

    setCart((prev) => {
      const existing = prev.find((item) => item.product.id === product.id && item.selectedUnit === unit.name);
      if (existing) {
        const newQty = existing.quantity + 1;
        return prev.map((item) =>
          item.product.id === product.id && item.selectedUnit === unit.name
            ? { ...item, quantity: roundQuantity(newQty), lineTotal: lineTotal(newQty, item.unitPrice) }
            : item
        );
      } else {
        return [
          ...prev,
          {
            product,
            quantity: 1,
            selectedUnit: unit.name,
            conversionFactor: unit.conversionFactor,
            unitPrice,
            frozenCostPrice: frozenCost,
            discount: 0,
            lineTotal: unitPrice,
          },
        ];
      }
    });

    setScanNotice(`Added ${product.name} (${unit.name})`);
    setUnitPickerProduct(null);
    setTimeout(() => setScanNotice(null), 1500);
  };

  /** C-05: switch a line to a different selling unit, reconverting quantity and price. */
  const handleChangeLineUnit = (productId: string, currentUnitName: string, nextUnitName: string) => {
    setCart((prev) => {
      const line = prev.find((item) => item.product.id === productId && item.selectedUnit === currentUnitName);
      if (!line || currentUnitName === nextUnitName) return prev;
      const product = line.product;
      const nextUnit = product.sellingUnits?.find((unit) => unit.name === nextUnitName);
      const factor = nextUnit?.conversionFactor ?? 1;
      const price = priceFor(product,
        { price: nextUnit?.price, tradePrice: nextUnit?.tradePrice, conversionFactor: factor },
        selectedCustomer);
      const frozenCost = frozenCostFor(product, factor);
      return prev.map((item) =>
        item.product.id === productId && item.selectedUnit === currentUnitName
          ? {
              ...item,
              selectedUnit: nextUnitName,
              conversionFactor: factor,
              unitPrice: price,
              frozenCostPrice: frozenCost,
              lineTotal: lineTotal(item.quantity, price, item.discount),
            }
          : item,
      );
    });
  };

  /**
   * FR-POS-10: a per-line discount, capped by the role's discount ceiling.
   *
   * <p>The cap is a percentage of the line, so it is worked out against this
   * line's gross rather than applied as a flat amount — the same cedi off a
   * bulb and off a distribution board are not the same concession. The server
   * refuses anything past it regardless of what this does.
   */
  const handleLineDiscount = (productId: string, unitName: string, amount: number) => {
    setCart((prev) =>
      prev.map((item) => {
        if (item.product.id !== productId || item.selectedUnit !== unitName) return item;
        const gross = roundMoney(item.quantity * item.unitPrice);
        const capped = clampLineDiscount(gross, amount, discountCeilingPercent);
        return { ...item, discount: capped, lineTotal: lineTotal(item.quantity, item.unitPrice, capped) };
      }),
    );
  };

  const handleUpdateQuantity = (productId: string, unitName: string, newQty: number) => {
    if (newQty <= 0) {
      handleRemoveItem(productId, unitName);
      return;
    }
    setCart((prev) =>
      prev.map((item) => {
        if (item.product.id === productId && item.selectedUnit === unitName) {
          return {
            ...item,
            quantity: newQty,
            lineTotal: lineTotal(newQty, item.unitPrice),
          };
        }
        return item;
      })
    );
  };

  const handleUpdatePrice = (productId: string, unitName: string, newPrice: number) => {
    const item = cart.find((i) => i.product.id === productId && i.selectedUnit === unitName);
    if (!item) return;

    // Floor price check in base units (BR-10)
    const effectiveFloorPrice = floorOf(item.product, item.conversionFactor);
    if (newPrice < effectiveFloorPrice && !item.floorPriceApproved) {
      // Trigger manager PIN modal
      setFloorOverrideTarget({ productId, requestedPrice: newPrice });
      return;
    }

    setCart((prev) =>
      prev.map((i) => {
        if (i.product.id === productId && i.selectedUnit === unitName) {
          return {
            ...i,
            unitPrice: newPrice,
            lineTotal: lineTotal(i.quantity, newPrice),
          };
        }
        return i;
      })
    );
  };

  const handleFloorPinSuccess = (approverName: string, approverId: string, pin: string) => {
    if (!floorOverrideTarget) return;
    const { productId, requestedPrice } = floorOverrideTarget;

    setCart((prev) =>
      prev.map((item) => {
        if (item.product.id === productId) {
          return {
            ...item,
            unitPrice: requestedPrice,
            lineTotal: lineTotal(item.quantity, requestedPrice),
            floorPriceApproved: true,
            floorPriceApprover: approverName,
            floorPriceApproverId: approverId,
            floorPriceApprovalPin: pin,
          };
        }
        return item;
      })
    );

    setFloorOverrideTarget(null);
  };

  const handleRemoveItem = (productId: string, unitName: string) => {
    setCart((prev) => prev.filter((i) => !(i.product.id === productId && i.selectedUnit === unitName)));
  };

  /**
   * FR-PRICE-04 · FR-PRICE-05: attach or detach a customer, and re-price the cart.
   *
   * <p>One function because there are four ways to attach a customer — typing a
   * phone number, picking from the list, creating one at the till, resuming a
   * held sale — and only the first of them used to re-price. A contractor
   * created at the counter, or chosen from the list rather than found by
   * phone, was charged retail: their trade level and their agreed rate were
   * both on the record and neither reached the line.
   *
   * <p>Detaching re-prices too. The comment here has always claimed it did,
   * and it did not: clearing the customer left their trade prices in the cart,
   * so the next walk-in bought at contractor rates.
   */
  const attachCustomer = (customer: Customer | null) => {
    setSelectedCustomer(customer);
    setCart((prev) =>
      prev.map((item) => {
        // The line's own unit, with its own price: a drum or a box is often
        // priced below its pieces, and re-pricing from the factor alone put
        // it back up to pieces × factor whenever a customer was attached.
        const unit = item.product.sellingUnits?.find((candidate) => candidate.name === item.selectedUnit);
        const price = priceFor(item.product,
          { price: unit?.price, tradePrice: unit?.tradePrice, conversionFactor: item.conversionFactor },
          customer);
        // A line discount set against the old price may be larger than the new
        // line. Clamped rather than carried, so re-pricing can never hand the
        // customer a line worth less than nothing.
        const gross = roundMoney(item.quantity * price);
        const discount = Math.min(item.discount || 0, gross);
        return {
          ...item,
          unitPrice: price,
          discount,
          lineTotal: lineTotal(item.quantity, price, discount),
        };
      }),
    );
  };

  const handleCustomerPhoneLookup = (phone: string) => {
    setCustomerSearchPhone(phone);
    const found = customers.find((c) => c.phone.includes(phone));
    if (found) attachCustomer(found);
  };

  const handleHoldCart = async () => {
    if (cart.length === 0) return;
    const label = holdLabel.trim() || `Held #${heldCarts.length + 1} (${selectedCustomer?.name || 'Walk-in'})`;
    try {
      const saved = await heldSalesApi.hold(currentOutlet.id, shiftInfo.terminalId, label, selectedCustomer, total, cart);
      setHeldCarts((previous) => [{
        id: saved.id, label: saved.label, items: cartFromHeld(saved), customer: selectedCustomer,
        total: saved.total / 100, heldAt: new Date(saved.heldAt).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' }),
      }, ...previous]);
    } catch (failure) {
      setInlineNotice({ type: 'error', title: 'Could not hold sale', message: failure instanceof Error ? failure.message : 'The server could not save this held sale.' });
      return;
    }
    setCart([]);
    setSelectedCustomer(null);
    setCartDiscountPercent(0);
    setCartDiscountApproverId(undefined);
    setCartDiscountApprovalPin(undefined);
    setCartDiscountApprover(undefined);
    setHoldLabel('');
    setHoldModalOpen(false);
    setInlineNotice({
      type: 'success',
      title: 'Sale held',
      message: `${label} is parked and can be resumed from Held Sales.`,
    });
  };

  const handleResumeCart = async (index: number) => {
    const selected = heldCarts[index];
    try { await heldSalesApi.remove(selected.id); } catch (failure) {
      setInlineNotice({ type: 'error', title: 'Could not resume sale', message: failure instanceof Error ? failure.message : 'The server could not release this held sale.' });
      return;
    }
    setCart(selected.items);
    // Deliberately not attachCustomer: a held sale keeps the prices it was
    // held at. Re-pricing here would silently move a quote the customer has
    // already been given.
    setSelectedCustomer(selected.customer);
    setHeldCarts(heldCarts.filter((_, i) => i !== index));
    setHeldDrawerOpen(false);
  };

  const handleBarcodeSubmit = (e: React.FormEvent) => {
    e.preventDefault();
    if (!barcodeInput) return;
    const clean = barcodeInput.trim();
    const stocked = products.filter(
      (p) => carriedAt(p, outletId)
    );
    const match = findByBarcodeOrSku(stocked, clean);
    if (match) {
      // FR-PROD-04: the scanned code names a unit, so a carton code adds a full carton.
      const unitIndex = match.product.sellingUnits?.findIndex((unit) => unit.name === match.unitName);
      handleAddToCart(match.product, unitIndex !== undefined && unitIndex >= 0 ? unitIndex : undefined);
      setBarcodeInput('');
    } else {
      const otherStoreProd = findByBarcodeOrSku(products, clean)?.product;
      if (otherStoreProd) {
        setInlineNotice({
          type: 'warning',
          title: 'Barcode belongs to another store',
          message: `${otherStoreProd.name} is not sold in ${currentOutlet.name}. Add this store to the product in the catalogue to sell it here.`,
        });
      } else {
        setInlineNotice({
          type: 'warning',
          title: 'Unknown barcode',
          message: `No product found for barcode or SKU "${clean}". Search manually or assign it to a product from the catalogue.`,
        });
      }
    }
  };

  /**
   * FR-POS-10: a concession off the whole bill.
   *
   * <p>Past the seller's own ceiling this asks for a manager rather than
   * quietly reducing the figure to what the cashier may give. Clamping was
   * worse than refusing: the cashier typed 20, the screen showed 10, and the
   * customer was told a number nobody had agreed to. The server refuses
   * anything past the ceiling without a verified approver regardless.
   */
  const handleApplyDiscount = () => {
    const asked = Math.max(0, Number(discountDraft) || 0);
    if (asked > 100) {
      setInlineNotice({
        type: 'error',
        title: 'Discount too large',
        message: 'A discount cannot be more than 100% of the bill.',
      });
      return;
    }
    if (needsApproval(asked, discountCeilingPercent)) {
      setPendingCartDiscount(asked);
      setDiscountModalOpen(false);
      return;
    }
    setCartDiscountPercent(asked);
    setCartDiscountApproverId(undefined);
    setCartDiscountApprovalPin(undefined);
    setCartDiscountApprover(undefined);
    setDiscountModalOpen(false);
  };

  /** FR-POS-10: the manager who signed for a concession past the ceiling. */
  const handleCartDiscountPinSuccess = (approverName: string, approverId: string, pin: string) => {
    if (pendingCartDiscount === null) return;
    setCartDiscountPercent(pendingCartDiscount);
    setCartDiscountApproverId(approverId);
    setCartDiscountApprovalPin(pin);
    setCartDiscountApprover(approverName);
    setPendingCartDiscount(null);
  };

  /**
   * FR-PRICE-04 · FR-PRICE-05: the price this customer pays for this unit.
   *
   * <p>The rule itself lives in `discounts.ts`, where it is tested and where
   * every caller reaches the same answer. It used to be written out here, and
   * the level test — `type === 'electrician' || 'contractor'` — appeared three
   * times and omitted `company` in all three, so a firm was charged retail.
   */
  const priceFor = (
    product: Product,
    unit: { price?: number; tradePrice?: number; conversionFactor: number },
    customer: Customer | null,
  ) => unitPriceFor(product, unit, customer, branchPrices.get(product.id));

  /** BR-10: this line's floor, per selected unit, at this branch. */
  const floorOf = (product: Product, conversionFactor: number) =>
    floorFor(product, conversionFactor, branchPrices.get(product.id)) ?? 0;

  /**
   * BR-5: what this line cost, frozen.
   *
   * <p>Zero when nothing was recorded — stock adjusted in rather than
   * received has no cost, and 70% of retail was a guess that looked precise
   * on a profit report.
   */
  const frozenCostFor = (product: Product, factor: number) =>
    (product.costPrice[outletId] ?? 0) * factor;

  const handleQuickCreateCustomer = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!newCustomerName.trim() || !newCustomerPhone.trim()) return;

    setCustomerSaving(true);
    setCustomerError(null);
    try {
      // The id is the server's. Attaching a locally minted one would put a
      // customer on the sale that no later screen can look up.
      const saved = await onAddCustomer({
        id: '',
        name: newCustomerName.trim(),
        phone: newCustomerPhone.trim(),
        customerType: newCustomerType || 'retail',
        totalPurchased: 0,
        salesCount: 0,
        // FR-PRICE-05: discounts are the owner's to set on the customer record,
        // not a preset that rides in with the type.
        discountRate: 0,
      });
      attachCustomer(saved);
      setCustomerSearchPhone(saved.phone);
      setNewCustomerName('');
      setNewCustomerPhone('');
      setNewCustomerType('retail');
      setCustomerModalOpen(false);
    } catch (failure) {
      // FR-CUST-03: most often this is the number already belonging to
      // somebody, and the server says who.
      setCustomerError(failure instanceof Error ? failure.message : 'That customer could not be saved.');
    } finally {
      setCustomerSaving(false);
    }
  };

  // Complete Payment and Sale
  const sendCompletedReceipt = async (sale: CompletedSale, reprint: boolean) => {
    setPrintFailed(false);
    setReceiptPrintStatus('ready');
    try {
      const receipt = reprint
        ? await receiptsApi.reprint(sale.id, receiptPrinterWidth)
        : await receiptsApi.forSale(sale.id, receiptPrinterWidth);
      const result = await printReceipt({
        receiptNumber: receipt.receiptNumber,
        paperWidth: receipt.width,
        isReprint: reprint,
        payload: receipt.escPos,
      });
      if (!result.ok) {
        setPrintFailed(true);
        setReceiptPrintStatus('failed');
        return;
      }
      setReceiptReprint(reprint);
      setReceiptPrintStatus('sent');
    } catch {
      setPrintFailed(true);
      setReceiptPrintStatus('failed');
    }
  };

  const handleFinalizeSale = (print: boolean) => {
    if (committingRef.current) return;
    const payments: PaymentSplit[] = [];

    if (activePaymentTab === 'cash') {
      if (!cashSettlement.sufficient) {
        setInlineNotice({
          type: 'error',
          title: 'Cash is short',
          message: `${formatMoney(roundMoney(total - cashSettlement.amount))} is still due. Enter the full amount received before completing the sale.`,
        });
        return;
      }
      payments.push({
        method: 'cash',
        // Persist what was actually handed over. The server derives and stores
        // change from this figure, and the printer renders that stored result.
        amount: cashSettlement.amount,
      });
    } else if (activePaymentTab === 'momo') {
      if (!momoReference.trim()) {
        setInlineNotice({ type: 'error', title: 'Reference required', message: 'Enter the MoMo transaction reference before completing the sale.' });
        return;
      }
      if (!momoVerified) {
        setInlineNotice({ type: 'error', title: 'Confirm receipt', message: 'Confirm the payment SMS on the shop phone before completing the sale.' });
        return;
      }
      payments.push({
        method: 'momo',
        amount: total,
        provider: momoProvider,
        reference: momoReference,
        verified: true,
      });
    } else if (activePaymentTab === 'card') {
      if (!cardReference.trim() || !externalPaymentVerified) {
        setInlineNotice({ type: 'error', title: 'Card details required', message: 'Enter the card reference and confirm the funds were received.' });
        return;
      }
      payments.push({
        method: 'card',
        amount: total,
        provider: 'Visa/Mastercard',
        reference: cardReference,
        verified: true,
      });
    } else if (activePaymentTab === 'transfer') {
      if (!transferReference.trim() || !externalPaymentVerified) {
        setInlineNotice({ type: 'error', title: 'Transfer details required', message: 'Enter the transfer reference and confirm the funds were received.' });
        return;
      }
      payments.push({
        method: 'transfer',
        amount: total,
        provider: 'Bank Transfer',
        reference: transferReference,
        verified: true,
      });
    } else if (activePaymentTab === 'split') {
      const funded = splitParts.filter((part) => part.amount > 0);
      if (!moneyEquals(splitTotal, total)) {
        setInlineNotice({
          type: 'error',
          title: 'Split does not balance',
          message: `Parts total ${formatMoney(splitTotal)} against ${formatMoney(total)} due. ${
            splitRemaining > 0
              ? `${formatMoney(splitRemaining)} still to allocate.`
              : `${formatMoney(-splitRemaining)} over.`
          }`,
        });
        return;
      }
      // FR-PAY-03: non-cash parts need a reference and an explicit confirmation.
      const missingRef = funded.find((part) => part.method !== 'cash' && !part.reference.trim());
      if (missingRef) {
        setInlineNotice({
          type: 'error',
          title: 'Reference required',
          message: `Enter the reference for the ${PAYMENT_METHOD_LABELS[missingRef.method]} part before completing.`,
        });
        return;
      }
      funded.forEach((part) => {
        payments.push({
          method: part.method,
          amount: part.amount,
          provider: part.method === 'momo' ? momoProvider : undefined,
          reference: part.method === 'cash' ? undefined : part.reference.trim(),
          verified: part.method !== 'cash' ? true : undefined,
        });
      });
    }

    // BR-6 is the server's: it holds the terminal's block under a row lock, so
    // two tills cannot issue the same number. What is built here is the request;
    // the receipt number on it is a placeholder until the server answers.
    const sale: CompletedSale = {
      id: crypto.randomUUID(),
      receiptNumber: '',
      outletId,
      outletName: currentOutlet.name,
      terminalId: shiftInfo.terminalId,
      cashierName: shiftInfo.cashier || currentUserName,
      customerId: selectedCustomer?.id,
      customerName: selectedCustomer ? selectedCustomer.name : 'Walk-in Customer',
      customerPhone: selectedCustomer?.phone,
      customerType: selectedCustomer?.customerType || 'retail',
      items: [...cart],
      subtotal,
      discountTotal,
      taxTotal,
      taxRatePercent,
      // FR-POS-10: the percentage, so the server can resolve the concession
      // against its own subtotal rather than trusting the cedis computed here.
      cartDiscountPercent: cartDiscountPercent > 0 ? cartDiscountPercent : undefined,
      cartDiscountApproverId: cartDiscountPercent > 0 ? cartDiscountApproverId : undefined,
      cartDiscountApprovalPin: cartDiscountPercent > 0 ? cartDiscountApprovalPin : undefined,
      total,
      payments,
      changeDue: activePaymentTab === 'cash' ? changeDue : 0,
      createdAt: new Date().toLocaleDateString('en-GB') + ' ' + new Date().toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' }),
      status: 'COMPLETED',
    };

    // FR-RCPT-01: the sale is committed before any print is attempted — and
    // now genuinely so, because nothing is shown until the server has it.
    committingRef.current = true;
    setCommitting(true);
    void onSaleCompleted(sale).catch(() => null).then((committed) => {
      committingRef.current = false;
      setCommitting(false);
      // Refused: the cart is left exactly as it was so the cashier can correct
      // the price or the payment instead of ringing it all up again.
      if (!committed) return;

      setCompletedSale(committed);
      setReceiptPrintStatus('ready');
      setReceiptReprint(false);
      setPrintFailed(false);

      // FR-RCPT-01/05: the sale is committed before any print is attempted, and a
      // print failure surfaces a retry — it never reverses the sale.
      //
      // The payload is fetched rather than assembled here. It previously sent the
      // receipt *number* as the whole payload, so the printer received
      // "INC-01-000123" and nothing else — no items, no totals. The server
      // renders the real receipt from the sale it just stored.
      //
      // Not printing leaves the receipt 'ready': stored, numbered, and one
      // press of Print away as an original, not a reprint.
      if (print) void sendCompletedReceipt(committed, false);
      setPaymentModalOpen(false);
      setCart([]);
      setSelectedCustomer(null);
      // FR-POS-10: the concession belonged to that bill. Left standing, the
      // next customer in the queue silently got the same discount — and the
      // one after that, until somebody noticed at the cash-up.
      setCartDiscountPercent(0);
      setCartDiscountApproverId(undefined);
      setCartDiscountApprovalPin(undefined);
      setCartDiscountApprover(undefined);
      setDiscountDraft('0');
      setCashTendered('');
      setMomoReference('');
      setMomoVerified(false);
      setCardReference('');
      setTransferReference('');
      setExternalPaymentVerified(false);
    });
  };
  finalizeRef.current = handleFinalizeSale;

  /** Everything this branch can sell — the denominator for the title bar count. */
  const outletProducts = products.filter(
    (p) => p.active && carriedAt(p, outletId),
  );
  const catalogueSize = outletProducts.length;

  const needle = searchQuery.trim().toLowerCase();
  const matchesQuery = (p: Product) =>
    !needle ||
    p.name.toLowerCase().includes(needle) ||
    p.sku.toLowerCase().includes(needle) ||
    (p.brand || '').toLowerCase().includes(needle) ||
    p.barcodes.some((entry) => entry.code.toLowerCase().includes(needle));

  const filteredProducts = outletProducts.filter(
    (p) => (selectedCategory === 'All' || p.category === selectedCategory) && matchesQuery(p),
  );

  /**
   * The suggestion list deliberately ignores the category pill. A cashier who
   * left "Plumbing" selected and then typed a cable's name got "No product
   * matches" for something the branch plainly stocks; what they typed is the
   * more specific instruction, so it wins over what they last clicked.
   */
  const searchResults = needle ? outletProducts.filter(matchesQuery).slice(0, 8) : [];

  // FR-SET-01: one symbol, from Settings, used everywhere money is shown here.
  const formatMoney = (amount: number) => `${currencySymbol} ${amount.toFixed(2)}`;
  /** Who the drawer belongs to — the shift's cashier, not whoever is compiled in. */
  const cashierName = shiftInfo.cashier || currentUserName || 'Unknown';
  const terminalLabel = shiftInfo.terminalId || '—';
  const isMaximized = windowState === 'maximized';
  // Change is the server's figure. It computes it as payments less total when
  // the sale is committed, and recomputing it here is how the old receipt came
  // to show double.

  /**
   * Minimised: a dock strip instead of the till. This component stays mounted,
   * so restoring lands on exactly the cart that was left — nothing is re-rung.
   */
  if (windowState === 'minimized') {
    return (
      <div className="fixed bottom-4 right-4 z-60 animate-fade-in">
        <button
          type="button"
          onClick={() => setWindowState('normal')}
          className="flex items-center gap-3 rounded-xl border border-slate-700 bg-[#1e293b] px-4 py-3 text-white shadow-2xl hover:bg-slate-800 cursor-pointer"
          title="Restore till"
        >
          <span className="rounded-lg bg-accent-500 px-1.5 py-1 text-xs font-black tracking-wider">POS</span>
          <span className="text-left">
            <span className="block text-xs font-black">{currentOutlet.name} • Terminal #{terminalLabel}</span>
            <span className="block text-[10px] text-slate-300">
              {cart.length > 0
                ? `${cart.length} line${cart.length === 1 ? '' : 's'} • ${formatMoney(total)}`
                : 'Cart empty'}
            </span>
          </span>
          <Maximize2 className="h-4 w-4 text-slate-300" />
        </button>
      </div>
    );
  }

  if (!shiftInfo.isOpen) {
    return (
      <div className="fixed inset-0 z-60 bg-slate-900/80 backdrop-blur-xs flex items-center justify-center p-4 animate-modal-backdrop">
        <div className="bg-white rounded-2xl w-full max-w-xl border border-slate-200 shadow-2xl p-8 text-center animate-modal-card">
          <div className="w-16 h-16 rounded-2xl bg-amber-50 border border-amber-200 text-amber-600 flex items-center justify-center mx-auto">
            <Clock className="w-8 h-8" />
          </div>
          <h2 className="text-2xl font-black text-slate-900 mt-6">Open a shift to begin selling</h2>
          <p className="text-sm text-slate-500 mt-2 max-w-md mx-auto">
            POS is blocked until the cashier records an opening float for this terminal.
          </p>
          <div className="mt-6 grid grid-cols-1 sm:grid-cols-2 gap-3">
            <button
              type="button"
              onClick={onClose}
              className="py-3 rounded-xl border border-slate-300 text-slate-700 text-sm font-bold hover:bg-slate-50"
            >
              Back
            </button>
            <button
              type="button"
              onClick={onOpenShift}
              className="py-3 rounded-xl bg-accent-500 text-white text-sm font-black hover:bg-accent-600"
            >
              Open shift
            </button>
          </div>
        </div>
      </div>
    );
  }

  return (
    <div
      className={
        isMaximized
          ? 'fixed inset-0 z-60 bg-slate-900/80 backdrop-blur-xs flex animate-modal-backdrop'
          : 'fixed inset-0 z-60 bg-slate-900/80 backdrop-blur-xs flex items-center justify-center p-2 sm:p-4 animate-modal-backdrop'
      }
    >
      <div
        className={`bg-slate-100 flex flex-col overflow-hidden shadow-2xl animate-modal-card ${
          isMaximized
            ? 'w-full h-full'
            : 'ui-pos-window-normal rounded-xl max-w-[1550px] border border-slate-300'
        }`}
      >
        {/* POS Top Bar */}
        <div className="bg-[#1e293b] text-white px-4 py-2.5 flex items-center justify-between shrink-0">
          <div className="flex items-center gap-3">
            <div className="bg-accent-500 text-white p-1.5 rounded-lg font-black text-xs tracking-wider">
              POS
            </div>
            <div>
              <div className="font-black text-sm flex items-center gap-2">
                <span>{currentOutlet.name}</span>
                <span className="text-[11px] font-semibold text-accent-400 bg-white/10 px-2 py-0.5 rounded-md">
                  Terminal #{terminalLabel}
                </span>
                <span className="hidden sm:inline-block text-[10px] uppercase font-bold tracking-wider px-2 py-0.5 rounded bg-amber-500/20 text-amber-300 border border-amber-500/30">
                  {filteredProducts.length} of {catalogueSize} items
                </span>
              </div>
              <div className="text-[10px] text-slate-300">
                Cashier: <strong>{cashierName}</strong> • Currency:{' '}
                <strong>{currencyCode} ({currencySymbol})</strong> • Town: <strong>{currentOutlet.town}</strong>
                {shiftInfo.openedAt && (
                  <span className="hidden lg:inline"> • Shift since <strong>{shiftInfo.openedAt}</strong></span>
                )}
              </div>
            </div>
          </div>

          {/* Barcode Quick Scanner input */}
          <form onSubmit={handleBarcodeSubmit} className="hidden md:flex items-center gap-2 bg-slate-800/80 border border-slate-700 px-3 py-1.5 rounded-lg">
            <Barcode className="w-4 h-4 text-accent-400" />
            <input
              type="text"
              value={barcodeInput}
              onChange={(e) => setBarcodeInput(e.target.value)}
              placeholder="Scan barcode or type SKU..."
              className="text-xs bg-transparent text-white placeholder-slate-400 focus:outline-none w-48 font-mono"
            />
            <button type="submit" className="text-[10px] bg-accent-500 hover:bg-accent-600 text-white font-bold px-2 py-0.5 rounded">
              Enter
            </button>
          </form>

          <div className="flex items-center gap-2">
            {heldCarts.length > 0 && (
              <div className="relative">
                <button
                  onClick={() => setHeldDrawerOpen(true)}
                  className="bg-accent-500 hover:bg-accent-600 text-white text-xs font-bold px-2.5 py-1.5 rounded-lg flex items-center gap-1.5 shadow-xs cursor-pointer"
                >
                  <PauseCircle className="w-4 h-4" />
                  <span>Resume Held ({heldCarts.length})</span>
                </button>
              </div>
            )}
            <button
              type="button"
              onClick={() => setWindowState('minimized')}
              className="p-1.5 hover:bg-white/10 rounded-lg text-slate-300 hover:text-white transition-colors cursor-pointer"
              title="Minimise till (cart is kept)"
              aria-label="Minimise till"
            >
              <Minus className="w-5 h-5" />
            </button>
            <button
              type="button"
              onClick={() => setWindowState(isMaximized ? 'normal' : 'maximized')}
              className="p-1.5 hover:bg-white/10 rounded-lg text-slate-300 hover:text-white transition-colors cursor-pointer"
              title={isMaximized ? 'Restore till (F11)' : 'Maximise till (F11)'}
              aria-label={isMaximized ? 'Restore till' : 'Maximise till'}
            >
              {isMaximized ? <Minimize2 className="w-5 h-5" /> : <Maximize2 className="w-5 h-5" />}
            </button>
            <button
              onClick={onClose}
              className="p-1.5 hover:bg-white/10 rounded-lg text-slate-300 hover:text-white transition-colors"
              title="Close POS (Esc)"
            >
              <X className="w-5 h-5" />
            </button>
          </div>
        </div>

        {/* C-21: insufficient stock — reduce, or sell anyway with stock.oversell */}
        {oversellPrompt && (
          <div className="flex flex-wrap items-center justify-between gap-3 border-b border-amber-200 bg-amber-50 px-4 py-2.5 text-xs text-amber-900">
            <div className="font-bold">
              Only {formatQuantity(oversellPrompt.available)} {oversellPrompt.product.baseUnit} of{' '}
              {oversellPrompt.product.name} at {currentOutlet.name}.
              <span className="ml-1 font-semibold">
                This adds {formatQuantity(oversellPrompt.requested)}.
              </span>
            </div>
            <div className="flex items-center gap-2">
              <button
                type="button"
                onClick={() => setOversellPrompt(null)}
                className="rounded-lg border border-amber-300 bg-white px-3 py-1.5 font-bold text-amber-800"
              >
                Reduce quantity
              </button>
              {canOversell && (
                <button
                  type="button"
                  onClick={() => {
                    const prompt = oversellPrompt;
                    setOversellPrompt(null);
                    handleAddToCart(prompt.product, prompt.unitIndex, { force: true });
                  }}
                  className="rounded-lg bg-slate-900 hover:bg-black px-3 py-1.5 font-bold text-white cursor-pointer"
                  title="Recorded as a flagged movement on the exceptions report (BR-9)"
                >
                  Sell anyway
                </button>
              )}
            </div>
          </div>
        )}

        {/* C-19: scanned code not in the catalogue */}
        {unknownBarcode && (
          <div className="flex flex-wrap items-center justify-between gap-3 border-b border-amber-200 bg-amber-50 px-4 py-2.5 text-xs text-amber-900">
            <div className="font-bold">
              No product matches barcode <span className="font-mono">{unknownBarcode}</span>.
            </div>
            <div className="flex items-center gap-2">
              <button
                type="button"
                onClick={() => {
                  setSearchQuery(unknownBarcode);
                  setUnknownBarcode(null);
                  searchInputRef.current?.focus();
                }}
                className="rounded-lg border border-amber-300 bg-white px-3 py-1.5 font-bold text-amber-800"
              >
                Search manually
              </button>
              <button
                type="button"
                onClick={() => setUnknownBarcode(null)}
                className="rounded-lg border border-amber-300 bg-white px-3 py-1.5 font-bold text-amber-800"
              >
                Dismiss
              </button>
            </div>
          </div>
        )}

        {/* Scan Toast Notice */}
        {scanNotice && (
          <div className="bg-emerald-600 text-white text-xs font-bold py-1.5 px-4 text-center animate-fade-in shadow-md">
            ✓ {scanNotice}
          </div>
        )}

        {inlineNotice && (
          <div
            className={`text-xs font-bold py-2 px-4 flex items-center justify-between gap-3 border-b ${
              inlineNotice.type === 'error'
                ? 'bg-rose-50 text-rose-800 border-rose-200'
                : inlineNotice.type === 'success'
                ? 'bg-emerald-50 text-emerald-800 border-emerald-200'
                : 'bg-amber-50 text-amber-900 border-amber-200'
            }`}
          >
            <div className="flex items-center gap-2">
              <AlertTriangle className="w-4 h-4 shrink-0" />
              <span>{inlineNotice.title}: {inlineNotice.message}</span>
            </div>
            <button type="button" onClick={() => setInlineNotice(null)} className="p-1 rounded hover:bg-white/60">
              <X className="w-4 h-4" />
            </button>
          </div>
        )}

        {/* POS Body: Left Catalogue & Right Cart Checkout */}
        <div className="flex-1 flex flex-col lg:flex-row overflow-hidden">
          {/* LEFT: PRODUCTS CATALOGUE GRID */}
          <div className="flex-1 flex flex-col overflow-hidden p-3 sm:p-4 space-y-3">
            {/* Search and Category Pills */}
            <div className="flex w-full flex-col gap-2">
              <div className="relative w-full min-w-0">
                <Search aria-hidden="true" className="pointer-events-none absolute left-3.5 top-1/2 z-10 h-5 w-5 -translate-y-1/2 text-slate-500" />
                <input
                  ref={searchInputRef}
                  type="text"
                  aria-label="Search products by name, SKU, or barcode"
                  value={searchQuery}
                  onChange={(e) => {
                    setSearchQuery(e.target.value);
                    setHighlighted(0);
                  }}
                  onKeyDown={(event) => {
                    if (searchResults.length === 0) return;

                    if (event.key === 'ArrowDown') {
                      event.preventDefault();
                      setHighlighted((at) => (at + 1) % searchResults.length);
                    } else if (event.key === 'ArrowUp') {
                      event.preventDefault();
                      setHighlighted((at) => (at - 1 + searchResults.length) % searchResults.length);
                    } else if (event.key === 'Enter') {
                      // A scanner's terminating Enter is claimed by useScanner,
                      // which adds the scanned line itself. Acting on it here too
                      // would add the highlighted suggestion a second time.
                      if (event.defaultPrevented || event.nativeEvent.defaultPrevented) return;
                      // The whole point: type a few letters, press Enter, keep
                      // serving. Nothing here needs the pointer.
                      event.preventDefault();
                      const chosen = searchResults[highlighted] ?? searchResults[0];
                      if (chosen) {
                        handleAddToCart(chosen);
                        setSearchQuery('');
                        setHighlighted(0);
                      }
                    } else if (event.key === 'Escape' && searchQuery.trim()) {
                      // Dismisses the list without closing the till behind it.
                      event.stopPropagation();
                      setSearchQuery('');
                    }
                  }}
                  placeholder="Start typing a product, SKU or barcode…  ↑↓ choose · Enter adds"
                  className="block w-full min-w-0 rounded-xl border-2 border-slate-300 bg-white py-3 pl-11 pr-4 text-left text-sm font-semibold leading-5 text-slate-900 caret-accent-600 shadow-xs placeholder:font-normal placeholder:text-slate-500 focus:border-accent-500 focus:outline-none focus:ring-2 focus:ring-accent-500/20"
                />
                {searchQuery.trim() && (
                  <div className="absolute left-0 right-0 top-[calc(100%+0.375rem)] z-40 max-h-[60vh] overflow-y-auto bg-white border border-slate-200 rounded-xl shadow-xl p-2">
                    {searchResults.length > 0 ? (
                      searchResults.map((product, index) => {
                        const stock = product.stock[outletId] || 0;
                        const isHighlighted = index === highlighted;
                        return (
                          <button
                            key={product.id}
                            type="button"
                            onMouseEnter={() => setHighlighted(index)}
                            onClick={() => {
                              handleAddToCart(product);
                              setSearchQuery('');
                              setHighlighted(0);
                            }}
                            className={`w-full flex items-center justify-between gap-3 px-3 py-2.5 rounded-lg text-left ${
                              isHighlighted ? 'bg-accent-50 ring-1 ring-accent-300' : 'hover:bg-slate-50'
                            }`}
                          >
                            <div className="min-w-0">
                              <div className="text-sm font-bold text-slate-800 truncate">{product.name}</div>
                              <div className="text-[11px] text-slate-400 font-mono">
                                {product.sku} • {product.baseUnit} • {formatMoney(product.retailPrice)}
                              </div>
                            </div>
                            <span className="text-[11px] font-bold text-slate-600 bg-slate-100 border border-slate-200 rounded-full px-2 py-0.5 shrink-0">
                              {stock} {product.baseUnit}
                            </span>
                          </button>
                        );
                      })
                    ) : (
                      <div className="p-4 text-center">
                        <div className="text-xs font-black text-slate-800">No product matches</div>
                        <button
                          type="button"
                          onClick={() => {
                            onClose();
                          }}
                          className="mt-2 text-xs font-bold text-accent-600 hover:underline"
                        >
                          Create product from catalogue
                        </button>
                      </div>
                    )}
                  </div>
                )}
              </div>

            {/* Category Pills */}
              <div className="flex items-center justify-between gap-2 w-full">
                <div className="min-w-0 flex-1">
                <div className="flex items-center gap-1.5 overflow-x-auto w-full pb-1 sm:pb-0 scrollbar-none">
                {categories.map((cat) => (
                  <button
                    key={cat}
                    onClick={() => setSelectedCategory(cat)}
                    className={`px-3 py-1.5 rounded-lg text-xs font-bold whitespace-nowrap transition-colors cursor-pointer ${
                      selectedCategory === cat
                        ? 'bg-accent-500 text-white shadow-xs'
                        : 'bg-white text-slate-600 hover:bg-slate-50 border border-slate-300'
                    }`}
                  >
                    {cat}
                  </button>
                ))}
                </div>
                {categoriesUnavailable && <p className="mt-1 text-[10px] font-semibold text-amber-700">Category service unavailable; showing categories from the loaded products.</p>}
                </div>
                <div className="flex shrink-0 rounded-lg border border-slate-300 bg-white p-0.5" role="group" aria-label="Catalogue view">
                  <button type="button" aria-pressed={catalogueView === 'list'} onClick={() => setCatalogueView('list')} className={`rounded-md p-1.5 ${catalogueView === 'list' ? 'bg-slate-900 text-white' : 'text-slate-500 hover:bg-slate-100'}`} title="List view"><List className="h-4 w-4" /></button>
                  <button type="button" aria-pressed={catalogueView === 'grid'} onClick={() => setCatalogueView('grid')} className={`rounded-md p-1.5 ${catalogueView === 'grid' ? 'bg-slate-900 text-white' : 'text-slate-500 hover:bg-slate-100'}`} title="Grid view"><LayoutGrid className="h-4 w-4" /></button>
                  <button type="button" aria-pressed={catalogueView === 'table'} onClick={() => setCatalogueView('table')} className={`rounded-md p-1.5 ${catalogueView === 'table' ? 'bg-slate-900 text-white' : 'text-slate-500 hover:bg-slate-100'}`} title="Table view"><Rows3 className="h-4 w-4" /></button>
                </div>
              </div>
            </div>

            {/* Product catalogue: list is the default for fast, legible terminal scanning.
                The grid's rows keep their own height and the panel scrolls. Rows of
                1fr (minmax(0, 1fr)) shared out the panel's fixed height instead, so a
                branch with hundreds of products got cards squashed on top of each other. */}
            <div className={`flex-1 overflow-y-auto pr-1 ${catalogueView === 'list' ? 'space-y-2' : catalogueView === 'table' ? 'space-y-1' : 'grid content-start grid-cols-[repeat(auto-fill,minmax(176px,1fr))] gap-3'}`}>
              {filteredProducts.map((p) => {
                const stockOnHand = p.stock[outletId] || 0;
                const minAlert = p.minStockAlert[outletId] || 10;
                const isLow = stockOnHand <= minAlert;
                const isOutOfStock = stockOnHand <= 0;
                return (
                  <div
                    key={p.id}
                    onClick={() => handleAddToCart(p)}
                    className={`bg-white rounded-xl border border-slate-200 p-3 flex cursor-pointer transition-all hover:shadow-sm hover:border-slate-300 group ${catalogueView === 'list' || catalogueView === 'table' ? 'flex-row items-center gap-4 min-h-0' : 'flex-col justify-between'} ${
                      isOutOfStock ? 'opacity-60 cursor-not-allowed bg-slate-50' : ''
                    }`}
                  >
                    <div className={`space-y-3 ${catalogueView === 'list' || catalogueView === 'table' ? 'flex min-w-0 flex-1 items-center gap-4 space-y-0' : ''}`}>
                      <div className={`relative ${catalogueView === 'list' ? 'h-16 w-20 shrink-0' : catalogueView === 'table' ? 'hidden' : 'h-28'}`}>
                        <ProductCategoryVisual
                          category={p.category}
                          showLabel={catalogueView === 'grid'}
                          className="h-full w-full rounded"
                          iconClassName={catalogueView === 'grid' ? 'h-9 w-9' : 'h-6 w-6'}
                        />
                        <span
                          className={`absolute z-20 top-2 right-2 px-2 py-0.5 rounded-full text-[10px] font-bold border backdrop-blur-sm ${
                            isOutOfStock
                              ? 'bg-rose-50/95 text-rose-700 border-rose-200'
                              : isLow
                              ? 'bg-amber-50/95 text-amber-700 border-amber-200'
                              : 'bg-slate-100/95 text-slate-700 border-slate-200'
                          }`}
                        >
                          {stockOnHand} {p.baseUnit}
                        </span>
                      </div>

                      <h4 className={`${catalogueView === 'list' ? 'text-base font-black text-slate-900 min-h-0' : catalogueView === 'table' ? 'text-sm font-bold text-slate-900 min-h-0' : 'text-xs font-medium text-slate-700 min-h-[2rem]'} line-clamp-2 leading-snug`}>
                        {p.name}
                      </h4>
                      <div className="text-[10px] text-slate-400 font-mono">
                        {p.sku} • {p.brand}
                      </div>
                    </div>

                    <div className={`${catalogueView === 'list' || catalogueView === 'table' ? 'mt-0 pt-0 border-0' : 'mt-4 pt-3 border-t border-slate-100'} flex items-end justify-between gap-3`}>
                      <div>
                        <div className="whitespace-nowrap text-sm font-bold text-slate-900">
                          {formatMoney(p.retailPrice)}
                          <span className="text-[10px] text-slate-400 font-normal"> / {p.baseUnit}</span>
                        </div>
                        {selectedCustomer && (selectedCustomer.customerType === 'electrician' || selectedCustomer.customerType === 'contractor') && (
                          <div className="text-[10px] font-bold text-slate-500">
                            Trade: {formatMoney(p.tradePrice)}
                          </div>
                        )}
                      </div>

                      {/* Selling Units Quick Selector (BR-12) */}
                      {p.sellingUnits && p.sellingUnits.length > 1 && (
                        <div
                          onClick={(e) => e.stopPropagation()}
                          className="flex gap-1"
                        >
                          {p.sellingUnits.map((u, uIdx) => (
                            <button
                              key={u.name}
                              onClick={() => handleAddToCart(p, uIdx)}
                              className="text-[9px] font-bold bg-slate-100 hover:bg-accent-50 hover:text-accent-700 px-1.5 py-1 rounded border border-slate-200"
                              title={`Add as ${u.name}`}
                            >
                              {u.conversionFactor > 1 ? `${u.conversionFactor}x` : '1x'}
                            </button>
                          ))}
                        </div>
                      )}
                    </div>
                  </div>
                );
              })}
            </div>

            {/* Mobile Cart Floating Bar (visible when cart has items on smaller screens) */}
            {cart.length > 0 && !mobileCartDrawerOpen && (
              <div className="lg:hidden p-3 bg-white/95 backdrop-blur-md border-t border-slate-300 shadow-xl flex items-center justify-between z-10 shrink-0">
                <div>
                  <div className="text-[11px] font-bold text-slate-500">
                    {cart.reduce((a, b) => a + b.quantity, 0)} items in cart
                  </div>
                  <div className="text-base font-black text-slate-900 font-mono">
                    {formatMoney(total)}
                  </div>
                </div>
                <div className="flex items-center gap-2">
                  <button
                    onClick={() => setMobileCartDrawerOpen(true)}
                    className="px-3 py-2 bg-slate-100 hover:bg-slate-200 text-slate-800 text-xs font-bold rounded-xl cursor-pointer"
                  >
                    View Cart
                  </button>
                  <button
                    onClick={() => {
                      setMobileCartDrawerOpen(true);
                      setPaymentModalOpen(true);
                    }}
                    className="px-4 py-2 bg-accent-500 hover:bg-accent-600 text-white text-xs font-black rounded-xl shadow-xs cursor-pointer"
                  >
                    Pay (F2) →
                  </button>
                </div>
              </div>
            )}
          </div>

          {/* RIGHT: CART & CHECKOUT DRAWER */}
          <div
            className={`w-full lg:w-[36vw] lg:min-w-80 lg:max-w-[30rem] bg-white border-t lg:border-t-0 lg:border-l border-slate-200 flex flex-col justify-between shrink-0 shadow-xl ${
              mobileCartDrawerOpen
                ? 'fixed inset-0 z-50 lg:relative lg:inset-auto flex animate-sheet-up'
                : 'hidden lg:flex'
            }`}
          >
            {/* Mobile-only header to close drawer */}
            <div className="lg:hidden flex items-center justify-between p-3.5 border-b border-slate-300 bg-slate-900 text-white">
              <div className="font-black text-sm flex items-center gap-2">
                <ShoppingCart className="w-4 h-4 text-accent-400" />
                <span>Order Cart ({cart.length} items)</span>
              </div>
              <button
                onClick={() => setMobileCartDrawerOpen(false)}
                className="p-1 rounded-lg hover:bg-slate-800 text-slate-300 cursor-pointer"
              >
                <X className="w-5 h-5" />
              </button>
            </div>

            {/* Customer Lookup & Classification (FR-CUST-03) */}
            <div className="p-4 border-b border-slate-200 bg-slate-50/70 space-y-3">
              <div className="flex items-center justify-between">
                <span className="text-xs font-bold text-slate-700 flex items-center gap-1.5">
                  <User className="w-3.5 h-3.5 text-accent-500" />
                  <span>Customer (Trade Discount Auto-Applied)</span>
                </span>
                {selectedCustomer && (
                  <button
                    onClick={() => attachCustomer(null)}
                    className="text-[11px] text-red-500 font-bold hover:underline"
                  >
                    Clear
                  </button>
                )}
                {!selectedCustomer && (
                  <button
                    type="button"
                    onClick={() => setCustomerModalOpen(true)}
                    className="text-[11px] text-accent-600 font-bold hover:underline"
                  >
                    Attach / create
                  </button>
                )}
              </div>

              {selectedCustomer ? (
                <div className="bg-white border border-slate-200 p-3 rounded-xl flex items-center justify-between shadow-2xs gap-3">
                  <div>
                    <div className="font-bold text-xs text-slate-900">{selectedCustomer.name}</div>
                    <div className="text-[10px] text-slate-500 font-mono flex items-center gap-1">
                      <Phone className="w-3 h-3 text-slate-400" /> {selectedCustomer.phone}
                    </div>
                  </div>
                  <span className="bg-slate-100 text-slate-700 border border-slate-200 font-bold text-[10px] px-2 py-0.5 rounded-full capitalize shrink-0">
                    {selectedCustomer.customerType} ({priceLevelFor(selectedCustomer) === 'TRADE' ? 'Trade' : 'Retail'} pricing
                    {(selectedCustomer.discountRate ?? 0) > 0 ? ` · ${selectedCustomer.discountRate}% off` : ''})
                  </span>
                </div>
              ) : (
                <div className="flex gap-2">
                  <input
                    type="text"
                    value={customerSearchPhone}
                    onChange={(e) => handleCustomerPhoneLookup(e.target.value)}
                    placeholder="Type phone: e.g. 0244567890 (Yaw Mensah)"
                    className="w-full text-xs border border-slate-300 rounded-lg px-2.5 py-1.5 bg-white focus:outline-accent-500 font-mono"
                  />
                  <button
                    type="button"
                    onClick={() => setCustomerModalOpen(true)}
                    className="px-3 py-1.5 rounded-lg bg-white border border-slate-300 text-slate-700 text-xs font-bold hover:bg-slate-50"
                  >
                    Find
                  </button>
                </div>
              )}
            </div>

            {/* Cart Items List */}
            <div className="flex-1 overflow-y-auto p-4 space-y-3 divide-y divide-slate-100">
              {cart.length === 0 ? (
                <div className="h-full min-h-[360px] flex flex-col items-center justify-center text-center text-slate-400 py-16 px-8">
                  <div className="w-14 h-14 rounded-2xl bg-slate-50 border border-slate-200 flex items-center justify-center mb-4">
                    <ShoppingCart className="w-8 h-8 stroke-[1.5] text-slate-400" />
                  </div>
                  <p className="text-xs font-bold tracking-wide text-slate-600">Cart is currently empty</p>
                  <p className="text-[11px] text-slate-400 mt-1 leading-relaxed max-w-[220px]">
                    Click any product or scan a barcode to begin checkout.
                  </p>
                </div>
              ) : (
                cart.map((item, idx) => (
                  <div
                    key={`${item.product.id}-${item.selectedUnit}`}
                    className={`pt-3 first:pt-0 space-y-2.5 rounded-lg transition-colors duration-300 ${
                      flashLineKey === `${item.product.id}-${item.selectedUnit}`
                        ? 'bg-emerald-100/70'
                        : ''
                    }`}
                  >
                    <div className="flex justify-between items-start">
                      <div className="flex-1 pr-2">
                        <div className="font-bold text-xs text-slate-900 leading-tight">
                          {item.product.name}
                        </div>
                        <div className="text-[10px] text-slate-400 font-mono">
                          Unit: <strong>{item.selectedUnit}</strong>
                          {item.floorPriceApproved && (
                            <span className="text-amber-600 font-bold ml-2">✓ Floor PIN Approved</span>
                          )}
                        </div>
                      </div>
                      <button
                        onClick={() => handleRemoveItem(item.product.id, item.selectedUnit)}
                        className="text-slate-300 hover:text-red-500 transition-colors p-1"
                      >
                        <Trash2 className="w-3.5 h-3.5" />
                      </button>
                    </div>

                    {/* Quantity + Unit Price Line */}
                    <div className="flex items-center justify-between text-xs">
                      <div className="flex items-center gap-1 bg-slate-100 rounded-lg p-1">
                        <button
                          onClick={() => handleUpdateQuantity(item.product.id, item.selectedUnit, item.quantity - 1)}
                          className="w-6 h-6 rounded bg-white hover:bg-slate-200 flex items-center justify-center font-bold text-slate-700 shadow-2xs"
                        >
                          <Minus className="w-3 h-3" />
                        </button>

                        <input
                          type="number"
                          step="any"
                          min="0.001"
                          value={item.quantity}
                          onChange={(e) =>
                            handleUpdateQuantity(item.product.id, item.selectedUnit, parseFloat(e.target.value) || 0)
                          }
                          className="w-14 text-center font-black text-xs bg-transparent focus:outline-none"
                        />

                        <button
                          onClick={() => handleUpdateQuantity(item.product.id, item.selectedUnit, item.quantity + 1)}
                          className="w-6 h-6 rounded bg-white hover:bg-slate-200 flex items-center justify-center font-bold text-slate-700 shadow-2xs"
                        >
                          <Plus className="w-3 h-3" />
                        </button>
                      </div>

                      {/* Editable Price per unit with Floor Price Check (BR-10) */}
                      <div className="flex items-center gap-1">
                        <span className="text-[10px] text-slate-400">@ {currencySymbol}</span>
                        <input
                          type="number"
                          step="any"
                          value={item.unitPrice}
                          onChange={(e) =>
                            handleUpdatePrice(item.product.id, item.selectedUnit, parseFloat(e.target.value) || 0)
                          }
                          className={`w-16 text-right font-bold text-xs border rounded px-1.5 py-0.5 ${
                            item.unitPrice < floorOf(item.product, item.conversionFactor)
                              ? 'border-amber-400 bg-amber-50 text-amber-900 font-black'
                              : 'border-slate-300 bg-white'
                          }`}
                        />
                      </div>

                      <div className="font-black text-slate-900 text-sm">
                        {formatMoney(item.lineTotal)}
                      </div>
                    </div>

                    {/* C-05: unit switch and line discount */}
                    <div className="flex flex-wrap items-center gap-2 pl-0.5">
                      {item.product.sellingUnits && item.product.sellingUnits.length > 1 && (
                        <label className="flex items-center gap-1 text-[10px] font-bold text-slate-500">
                          Unit
                          <select
                            value={item.selectedUnit}
                            onChange={(event) =>
                              handleChangeLineUnit(item.product.id, item.selectedUnit, event.target.value)
                            }
                            className="rounded border border-slate-300 bg-white px-1.5 py-0.5 text-[11px] font-bold text-slate-700"
                          >
                            {item.product.sellingUnits.map((unit) => (
                              <option key={unit.name} value={unit.name}>
                                {unit.name}
                              </option>
                            ))}
                          </select>
                        </label>
                      )}
                      {canDiscount && (
                        <label className="flex items-center gap-1 text-[10px] font-bold text-slate-500">
                          Less {currencySymbol}
                          <input
                            type="number"
                            step="any"
                            min="0"
                            value={item.discount || ''}
                            placeholder="0.00"
                            onChange={(event) =>
                              handleLineDiscount(
                                item.product.id,
                                item.selectedUnit,
                                parseFloat(event.target.value) || 0,
                              )
                            }
                            className="w-14 rounded border border-slate-300 bg-white px-1.5 py-0.5 text-right text-[11px] font-bold text-slate-700"
                          />
                        </label>
                      )}
                    </div>
                  </div>
                ))
              )}
            </div>

            {/* Cart Footer: Subtotal, Total, Hold and Pay (F2) */}
            <div className="p-4 border-t border-slate-200 bg-slate-50/90 space-y-4">
              <div className="space-y-1.5 text-xs text-slate-600">
                <div className="flex justify-between">
                  <span>Subtotal:</span>
                  <span className="font-mono font-bold">{formatMoney(subtotal)}</span>
                </div>
                {customerRateTotal > 0 && (
                  <div className="flex justify-between text-emerald-700">
                    <span>
                      Customer discount ({selectedCustomer?.discountRate}%)
                      <span className="text-[10px] text-emerald-600"> · in prices</span>
                    </span>
                    <span className="font-mono font-bold">- {formatMoney(customerRateTotal)}</span>
                  </div>
                )}
                <div className="flex justify-between items-center">
                  <button
                    type="button"
                    onClick={() => {
                      setDiscountDraft(String(cartDiscountPercent));
                      setDiscountModalOpen(true);
                    }}
                    className="text-accent-600 font-bold hover:underline"
                  >
                    {customerRateTotal > 0 ? 'Extra discount' : 'Discount'}
                  </button>
                  <span className="font-mono font-bold">{cartDiscountPercent}%</span>
                </div>
                {cartDiscountPercent > 0 && (
                  <div className="flex justify-between text-accent-600 font-bold">
                    <span>{customerRateTotal > 0 ? 'Extra discount' : 'Discount'} ({cartDiscountPercent}%):</span>
                    <span className="font-mono">- {formatMoney(discountTotal)}</span>
                  </div>
                )}
                {cartDiscountApprover && (
                  // FR-POS-10: named on the screen because the cashier is
                  // accountable for who they fetched, and it is on the sale.
                  <div className="text-[11px] text-slate-500">
                    Approved by {cartDiscountApprover}
                  </div>
                )}
                {taxTotal > 0 && (
                  <div className="flex justify-between">
                    <span>Tax ({taxRatePercent}%):</span>
                    <span className="font-mono font-bold">{formatMoney(taxTotal)}</span>
                  </div>
                )}
                <div className="flex justify-between text-base font-black text-slate-900 pt-1 border-t border-slate-300">
                  <span>TOTAL DUE:</span>
                  <span className="text-accent-600 font-mono text-xl">{formatMoney(total)}</span>
                </div>
              </div>

              {/* Action Buttons */}
              <div className="grid grid-cols-2 gap-3">
                <button
                  type="button"
                  onClick={() => setHoldModalOpen(true)}
                  disabled={cart.length === 0}
                  className="py-3 rounded-xl border border-slate-300 hover:bg-slate-200 text-slate-700 font-bold text-xs transition-colors flex items-center justify-center gap-1.5 disabled:opacity-50"
                >
                  <PauseCircle className="w-4 h-4" />
                  <span>Hold (Park)</span>
                </button>

                <button
                  type="button"
                  onClick={() => setPaymentModalOpen(true)}
                  disabled={cart.length === 0}
                  className="py-3 rounded-xl bg-accent-500 hover:bg-accent-600 text-white font-black text-sm shadow-md transition-all flex items-center justify-center gap-2 disabled:opacity-50 cursor-pointer"
                >
                  <DollarSign className="w-4 h-4 stroke-[3]" />
                  <span>Pay (F2)</span>
                </button>
              </div>
              <button
                type="button"
                onClick={() => {
                  setCart([]);
                  setSelectedCustomer(null);
                  setCartDiscountPercent(0);
                  setCartDiscountApproverId(undefined);
                  setCartDiscountApprovalPin(undefined);
                  setCartDiscountApprover(undefined);
                }}
                disabled={cart.length === 0}
                className="w-full py-2 rounded-xl text-xs font-bold text-slate-500 hover:text-rose-600 hover:bg-rose-50 disabled:opacity-40"
              >
                Clear cart
              </button>
            </div>
          </div>
        </div>
      </div>

      {/* PAYMENT MODAL (FR-SALE-10 to FR-SALE-15) */}
      {paymentModalOpen && (
        <div 
          onClick={() => setPaymentModalOpen(false)}
          className="fixed inset-0 bg-slate-900/70 backdrop-blur-xs z-70 flex items-center justify-center p-4 sm:p-6 animate-modal-backdrop"
        >
          <div 
            onClick={(e) => e.stopPropagation()}
            className="bg-white rounded-xl w-full max-w-2xl shadow-2xl overflow-hidden border border-slate-300 flex flex-col max-h-[92vh] animate-modal-card"
          >
            <div className="bg-slate-900 text-white px-6 py-5 sm:px-8 flex items-center justify-between shrink-0">
              <div>
                <h3 className="font-black text-xl leading-tight">Collect Payment</h3>
                <p className="text-xs text-slate-400 mt-0.5">
                  Total Payable: <strong className="text-accent-400 text-sm font-black">{formatMoney(total)}</strong>
                </p>
              </div>
              <button 
                onClick={() => setPaymentModalOpen(false)} 
                className="text-slate-400 hover:text-white p-2 rounded-lg hover:bg-slate-800 transition-colors cursor-pointer"
              >
                <X className="w-5 h-5" />
              </button>
            </div>

            {/*
              The same notice the cart shows, repeated here: the cart's copy is
              under this panel's backdrop, so a refused payment looked like a
              button that did nothing.
            */}
            {inlineNotice && (
              <div
                role="alert"
                className={`px-6 sm:px-8 py-2.5 text-xs font-bold flex items-center justify-between gap-3 border-b shrink-0 ${
                  inlineNotice.type === 'error'
                    ? 'bg-rose-50 text-rose-800 border-rose-200'
                    : inlineNotice.type === 'success'
                    ? 'bg-emerald-50 text-emerald-800 border-emerald-200'
                    : 'bg-amber-50 text-amber-900 border-amber-200'
                }`}
              >
                <div className="flex items-center gap-2">
                  <AlertTriangle className="w-4 h-4 shrink-0" />
                  <span>{inlineNotice.title}: {inlineNotice.message}</span>
                </div>
                <button type="button" onClick={() => setInlineNotice(null)} className="p-1 rounded hover:bg-white/60 cursor-pointer">
                  <X className="w-4 h-4" />
                </button>
              </div>
            )}

            {/* Payment Method Tabs */}
            <div className="grid grid-cols-2 sm:grid-cols-5 border-b border-slate-300 bg-slate-50 text-xs font-bold shrink-0">
              <button
                onClick={() => setActivePaymentTab('cash')}
                className={`py-3.5 flex items-center justify-center gap-2 transition-colors cursor-pointer ${
                  activePaymentTab === 'cash' ? 'bg-white text-accent-600 border-b-2 border-accent-500 font-black' : 'text-slate-600 hover:bg-slate-100'
                }`}
              >
                <DollarSign className="w-4 h-4" /> Cash (Cedis)
              </button>
              <button
                onClick={() => setActivePaymentTab('momo')}
                className={`py-3.5 flex items-center justify-center gap-2 transition-colors cursor-pointer ${
                  activePaymentTab === 'momo' ? 'bg-white text-accent-600 border-b-2 border-accent-500 font-black' : 'text-slate-600 hover:bg-slate-100'
                }`}
              >
                <Smartphone className="w-4 h-4" /> Mobile Money
              </button>
              <button
                onClick={() => {
                  setActivePaymentTab('card');
                  setExternalPaymentVerified(false);
                }}
                className={`py-3.5 flex items-center justify-center gap-2 transition-colors cursor-pointer ${
                  activePaymentTab === 'card' ? 'bg-white text-accent-600 border-b-2 border-accent-500 font-black' : 'text-slate-600 hover:bg-slate-100'
                }`}
              >
                <CreditCard className="w-4 h-4" /> Card
              </button>
              <button
                onClick={() => {
                  setActivePaymentTab('transfer');
                  setExternalPaymentVerified(false);
                }}
                className={`py-3.5 flex items-center justify-center gap-2 transition-colors cursor-pointer ${
                  activePaymentTab === 'transfer' ? 'bg-white text-accent-600 border-b-2 border-accent-500 font-black' : 'text-slate-600 hover:bg-slate-100'
                }`}
              >
                <Building2 className="w-4 h-4" /> Transfer
              </button>
              <button
                onClick={() => {
                  setActivePaymentTab('split');
                  // Seed with the whole amount on cash; the cashier reallocates from there.
                  setSplitParts([
                    { id: 'split-1', method: 'cash', amount: total, reference: '' },
                    { id: 'split-2', method: 'momo', amount: 0, reference: '' },
                  ]);
                }}
                className={`py-3.5 flex items-center justify-center gap-2 transition-colors cursor-pointer ${
                  activePaymentTab === 'split' ? 'bg-white text-accent-600 border-b-2 border-accent-500 font-black' : 'text-slate-600 hover:bg-slate-100'
                }`}
              >
                <Calculator className="w-4 h-4" /> Split Payment
              </button>
            </div>

            <div className="p-6 sm:p-8 space-y-6 overflow-y-auto flex-1">
              {/* Tab 1: CASH */}
              {activePaymentTab === 'cash' && (
                <div className="space-y-6">
                  <div>
                    <label className="text-sm font-bold text-slate-800 block mb-2">Cash Tendered ({currencySymbol}) *</label>
                    <input
                      type="number"
                      step="any"
                      autoFocus
                      value={cashTendered}
                      onChange={(e) => setCashTendered(e.target.value)}
                      placeholder={`e.g. ${Math.ceil(total / 10) * 10}`}
                      className="w-full text-3xl font-black font-mono border border-slate-300 rounded-lg p-3.5 text-center text-slate-900 focus:outline-accent-500"
                    />
                  </div>

                  {/* Ghana Cedi Quick Denominations */}
                  <div>
                    <span className="text-xs text-slate-500 font-bold uppercase tracking-wider block mb-2">Quick Ghana Cedi Notes:</span>
                    <div className="grid grid-cols-5 gap-2.5">
                      {[10, 20, 50, 100, 200].map((denom) => (
                        <button
                          key={denom}
                          type="button"
                          onClick={() => setCashTendered(denom.toString())}
                          className="py-3 bg-slate-100 hover:bg-accent-50 hover:text-accent-600 hover:border-accent-300 font-black rounded-lg border border-slate-300 text-sm cursor-pointer transition-colors"
                        >
                          {currencySymbol} {denom}
                        </button>
                      ))}
                    </div>
                  </div>

                  {/* Change Due Display */}
                  <div className="bg-slate-50 border border-slate-300 rounded-xl p-5 flex justify-between items-center">
                    <span className="font-bold text-slate-700 text-base">Change Due to Customer:</span>
                    <span className="text-2xl font-black text-emerald-600 font-mono">
                      {formatMoney(changeDue)}
                    </span>
                  </div>
                </div>
              )}

              {/* Tab 2: MOBILE MONEY (FR-SALE-10 to FR-SALE-15) */}
              {activePaymentTab === 'momo' && (
                <div className="space-y-6">
                  <div>
                    <label className="text-sm font-bold text-slate-800 block mb-2">Select MoMo Network Provider *</label>
                    <div className="grid grid-cols-3 gap-3">
                      {(['MTN MoMo', 'Telecel Cash', 'AT Money'] as const).map((prov) => (
                        <button
                          key={prov}
                          type="button"
                          onClick={() => setMomoProvider(prov)}
                          className={`py-3 rounded-lg font-bold border text-sm cursor-pointer transition-all ${
                            momoProvider === prov
                              ? 'bg-amber-500 text-white border-amber-500 shadow-xs'
                              : 'bg-white text-slate-700 border-slate-300 hover:bg-slate-50'
                          }`}
                        >
                          {prov}
                        </button>
                      ))}
                    </div>
                  </div>

                  <div>
                    <label className="text-sm font-bold text-slate-800 block mb-1.5">Customer Phone Number</label>
                    <input
                      type="tel"
                      value={momoPhone}
                      onChange={(e) => setMomoPhone(e.target.value)}
                      placeholder="0244123456"
                      className="w-full border border-slate-300 rounded-lg px-3.5 py-2.5 text-sm font-mono focus:outline-accent-500"
                    />
                  </div>

                  <div>
                    <label className="text-sm font-bold text-slate-800 block mb-1.5">
                      MoMo Transaction Reference ID (Mandatory) *
                    </label>
                    <input
                      type="text"
                      required
                      value={momoReference}
                      onChange={(e) => setMomoReference(e.target.value)}
                      placeholder="e.g. MM-2026-984210"
                      className="w-full border border-slate-300 rounded-lg px-3.5 py-2.5 text-sm font-mono uppercase focus:outline-accent-500"
                    />
                    <span className="text-xs text-slate-400 mt-1.5 block">
                      Verify transaction ID from the shop phone / merchant SMS before proceeding.
                    </span>
                  </div>

                  <label className="flex items-center gap-3 bg-emerald-50 border border-emerald-200 p-4 rounded-xl cursor-pointer">
                    <input
                      type="checkbox"
                      checked={momoVerified}
                      onChange={(e) => setMomoVerified(e.target.checked)}
                      className="w-5 h-5 accent-emerald-600 rounded cursor-pointer"
                    />
                    <span className="font-bold text-emerald-900 text-sm">
                      I verify payment confirmation received on the shop phone / merchant terminal
                    </span>
                  </label>
                </div>
              )}

              {/* Tab 3: CARD */}
              {activePaymentTab === 'card' && (
                <div className="space-y-6">
                  <div className="rounded-xl bg-slate-50 border border-slate-300 p-5 flex items-center justify-between">
                    <span className="font-bold text-slate-700 text-base">Amount Due</span>
                    <span className="text-2xl font-black text-slate-900 font-mono">{formatMoney(total)}</span>
                  </div>
                  <div>
                    <label className="text-sm font-bold text-slate-800 block mb-1.5">Card Terminal Reference *</label>
                    <input
                      type="text"
                      value={cardReference}
                      onChange={(e) => setCardReference(e.target.value)}
                      placeholder="e.g. CARD-984210"
                      className="w-full border border-slate-300 rounded-lg px-3.5 py-2.5 text-sm font-mono uppercase focus:outline-accent-500"
                    />
                  </div>
                  <label className="flex items-center gap-3 bg-emerald-50 border border-emerald-200 p-4 rounded-xl cursor-pointer">
                    <input
                      type="checkbox"
                      checked={externalPaymentVerified}
                      onChange={(e) => setExternalPaymentVerified(e.target.checked)}
                      className="w-5 h-5 accent-emerald-600 rounded cursor-pointer"
                    />
                    <span className="font-bold text-emerald-900 text-sm">
                      I confirm the card terminal approved this payment
                    </span>
                  </label>
                </div>
              )}

              {/* Tab 4: BANK TRANSFER */}
              {activePaymentTab === 'transfer' && (
                <div className="space-y-6">
                  <div className="rounded-xl bg-slate-50 border border-slate-300 p-5 flex items-center justify-between">
                    <span className="font-bold text-slate-700 text-base">Amount Due</span>
                    <span className="text-2xl font-black text-slate-900 font-mono">{formatMoney(total)}</span>
                  </div>
                  <div>
                    <label className="text-sm font-bold text-slate-800 block mb-1.5">Bank Transfer Reference *</label>
                    <input
                      type="text"
                      value={transferReference}
                      onChange={(e) => setTransferReference(e.target.value)}
                      placeholder="e.g. TRF-2026-984210"
                      className="w-full border border-slate-300 rounded-lg px-3.5 py-2.5 text-sm font-mono uppercase focus:outline-accent-500"
                    />
                  </div>
                  <label className="flex items-center gap-3 bg-emerald-50 border border-emerald-200 p-4 rounded-xl cursor-pointer">
                    <input
                      type="checkbox"
                      checked={externalPaymentVerified}
                      onChange={(e) => setExternalPaymentVerified(e.target.checked)}
                      className="w-5 h-5 accent-emerald-600 rounded cursor-pointer"
                    />
                    <span className="font-bold text-emerald-900 text-sm">
                      I confirm the bank transfer has been received
                    </span>
                  </label>
                </div>
              )}

              {/* Tab 5: SPLIT PAYMENT */}
              {activePaymentTab === 'split' && (
                <div className="space-y-4">
                  <div className="space-y-3">
                    {splitParts.map((part, index) => (
                      <div key={part.id} className="rounded-xl border border-slate-300 bg-white p-3.5 space-y-3">
                        <div className="flex items-center justify-between">
                          <span className="text-xs font-black uppercase tracking-wider text-slate-400">
                            Part {index + 1}
                          </span>
                          {splitParts.length > 2 && (
                            <button
                              type="button"
                              onClick={() => setSplitParts((prev) => prev.filter((item) => item.id !== part.id))}
                              className="text-xs font-bold text-rose-600 hover:text-rose-700"
                            >
                              Remove
                            </button>
                          )}
                        </div>
                        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
                          <label className="text-xs font-bold text-slate-700">
                            Method
                            <select
                              value={part.method}
                              onChange={(event) =>
                                setSplitParts((prev) =>
                                  prev.map((item) =>
                                    item.id === part.id
                                      ? { ...item, method: event.target.value as PaymentMethod }
                                      : item,
                                  ),
                                )
                              }
                              className="mt-1 w-full rounded-lg border border-slate-300 px-3 py-2.5 text-sm font-bold text-slate-900"
                            >
                              {(Object.keys(PAYMENT_METHOD_LABELS) as PaymentMethod[]).map((method) => (
                                <option key={method} value={method}>
                                  {PAYMENT_METHOD_LABELS[method]}
                                </option>
                              ))}
                            </select>
                          </label>
                          <label className="text-xs font-bold text-slate-700">
                            Amount ({currencySymbol})
                            <div className="mt-1 flex gap-2">
                              <input
                                type="number"
                                step="any"
                                min="0"
                                value={part.amount || ''}
                                onChange={(event) =>
                                  setSplitParts((prev) =>
                                    prev.map((item) =>
                                      item.id === part.id
                                        ? { ...item, amount: roundMoney(parseFloat(event.target.value) || 0) }
                                        : item,
                                    ),
                                  )
                                }
                                className="w-full rounded-lg border border-slate-300 px-3 py-2.5 text-sm font-bold text-slate-900"
                              />
                              <button
                                type="button"
                                title="Allocate the remaining balance to this part"
                                onClick={() =>
                                  setSplitParts((prev) =>
                                    prev.map((item) =>
                                      item.id === part.id
                                        ? { ...item, amount: roundMoney(Math.max(0, item.amount + splitRemaining)) }
                                        : item,
                                    ),
                                  )
                                }
                                className="shrink-0 rounded-lg border border-slate-300 px-2.5 text-xs font-bold text-slate-600 hover:bg-slate-50"
                              >
                                Rest
                              </button>
                            </div>
                            {part.method === 'cash' && (
                              <div className="mt-2 flex flex-wrap gap-1.5">
                                {[10, 20, 50, 100, 200].map((denomination) => (
                                  <button
                                    key={denomination}
                                    type="button"
                                    onClick={() => setSplitParts((prev) => prev.map((item) => item.id === part.id ? { ...item, amount: denomination } : item))}
                                    className="rounded-md border border-slate-300 bg-slate-50 px-2.5 py-1 text-[11px] font-black text-slate-700 hover:border-accent-400 hover:bg-accent-50"
                                  >
                                    {currencySymbol} {denomination}
                                  </button>
                                ))}
                              </div>
                            )}
                          </label>
                        </div>
                        {part.method !== 'cash' && (
                          <label className="block text-xs font-bold text-slate-700">
                            {PAYMENT_METHOD_LABELS[part.method]} reference
                            <input
                              type="text"
                              value={part.reference}
                              onChange={(event) =>
                                setSplitParts((prev) =>
                                  prev.map((item) =>
                                    item.id === part.id ? { ...item, reference: event.target.value } : item,
                                  ),
                                )
                              }
                              placeholder="Transaction reference"
                              className="mt-1 w-full rounded-lg border border-slate-300 px-3 py-2.5 font-mono text-sm"
                            />
                          </label>
                        )}
                      </div>
                    ))}
                  </div>

                  <button
                    type="button"
                    onClick={() =>
                      setSplitParts((prev) => [
                        ...prev,
                        {
                          id: `split-${Date.now()}`,
                          method: 'card',
                          amount: roundMoney(Math.max(0, splitRemaining)),
                          reference: '',
                        },
                      ])
                    }
                    className="w-full rounded-lg border border-dashed border-slate-400 py-2.5 text-xs font-bold text-slate-600 hover:bg-slate-50"
                  >
                    + Add another method
                  </button>

                  {/* Live remaining balance — the sale cannot complete until this is zero (FR-PAY-05) */}
                  <div
                    className={`flex items-center justify-between rounded-xl border p-4 text-sm font-bold ${
                      moneyEquals(splitTotal, total)
                        ? 'border-emerald-300 bg-emerald-50 text-emerald-800'
                        : 'border-amber-300 bg-amber-50 text-amber-900'
                    }`}
                  >
                    <span>
                      Allocated <strong>{formatMoney(splitTotal)}</strong> of {formatMoney(total)}
                    </span>
                    <span>
                      {moneyEquals(splitTotal, total)
                        ? 'Balanced'
                        : splitRemaining > 0
                        ? `${formatMoney(splitRemaining)} remaining`
                        : `${formatMoney(-splitRemaining)} over`}
                    </span>
                  </div>
                </div>
              )}
            </div>

            {/* Payment Modal Footer */}
            {/*
              Two ways to finish, always in the same places so a cashier's hand
              learns them. Only the highlight moves: onto "no print" for a bill
              under the minimum, onto "print" otherwise. Enter takes the
              highlighted one.
            */}
            <div className="p-5 sm:px-8 border-t border-slate-300 bg-slate-50 flex flex-col sm:flex-row gap-3 shrink-0">
              <button
                type="button"
                onClick={() => setPaymentModalOpen(false)}
                className="sm:w-1/4 py-3 rounded-lg border border-slate-300 font-bold text-slate-600 hover:bg-slate-100 text-sm cursor-pointer transition-colors"
              >
                Back to Cart
              </button>
              {[false, true].map((print) => {
                const suggested = print === printByDefault;
                return (
                  <button
                    key={print ? 'print' : 'no-print'}
                    type="button"
                    onClick={() => handleFinalizeSale(print)}
                    disabled={committing}
                    className={`sm:w-3/8 sm:flex-1 py-3 rounded-lg font-black text-sm cursor-pointer disabled:cursor-wait disabled:opacity-60 transition-colors flex items-center justify-center gap-2 ${
                      suggested
                        ? 'bg-accent-500 hover:bg-accent-600 text-white shadow-md'
                        : 'bg-white hover:bg-slate-100 text-slate-700 border border-slate-300'
                    }`}
                  >
                    {print && <Printer className="w-4 h-4" />}
                    {committing ? 'Saving…' : print ? 'Complete & Print' : 'Complete, No Print'}
                    {suggested && (
                      <span className="text-[10px] font-mono bg-white/20 px-1.5 py-0.5 rounded">Enter</span>
                    )}
                  </button>
                );
              })}
            </div>
          </div>
        </div>
      )}

      {/* UNIT PICKER (C-04) */}
      {unitPickerProduct && (
        <div className="fixed inset-0 bg-slate-900/70 backdrop-blur-xs z-70 flex items-center justify-center p-4 animate-modal-backdrop">
          <div className="bg-white rounded-2xl w-full max-w-lg border border-slate-300 shadow-2xl p-6 space-y-5 animate-modal-card">
            <div className="flex items-start justify-between gap-4">
              <div>
                <h3 className="text-lg font-black text-slate-900">Choose selling unit</h3>
                <p className="text-xs text-slate-500 mt-1">{unitPickerProduct.name}</p>
              </div>
              <button type="button" onClick={() => setUnitPickerProduct(null)} className="p-2 rounded-lg text-slate-400 hover:text-slate-700 hover:bg-slate-100">
                <X className="w-5 h-5" />
              </button>
            </div>
            <div className="grid gap-3">
              {(unitPickerProduct.sellingUnits || []).map((unit, idx) => (
                <button
                  key={unit.name}
                  type="button"
                  onClick={() => handleAddToCart(unitPickerProduct, idx)}
                  className="p-4 rounded-xl border border-slate-300 hover:border-accent-300 hover:bg-accent-50/30 text-left flex items-center justify-between gap-4"
                >
                  <div>
                    <div className="text-sm font-black text-slate-900">{unit.name}</div>
                    <div className="text-xs text-slate-500 mt-0.5">
                      Converts to {unit.conversionFactor} {unitPickerProduct.baseUnit}
                    </div>
                  </div>
                  <div className="text-right">
                    <div className="text-sm font-black text-slate-900">{formatMoney(unit.price)}</div>
                    <div className="text-[11px] text-slate-400">each</div>
                  </div>
                </button>
              ))}
            </div>
          </div>
        </div>
      )}

      {/* DISCOUNT ENTRY (C-06) */}
      {discountModalOpen && (
        <div className="fixed inset-0 bg-slate-900/70 backdrop-blur-xs z-70 flex items-center justify-center p-4 animate-modal-backdrop">
          <div className="bg-white rounded-2xl w-full max-w-md border border-slate-300 shadow-2xl p-6 space-y-5 animate-modal-card">
            <div>
              <h3 className="text-lg font-black text-slate-900">Apply cart discount</h3>
              <p className="text-xs text-slate-500 mt-1">
                {discountCeilingPercent > 0
                  ? `You may give up to ${discountCeilingPercent}% without approval.`
                  : 'Your role may not give a discount without approval.'}
              </p>
            </div>
            <div>
              <label className="text-xs font-bold text-slate-700 block mb-2">Discount percent</label>
              <div className="relative">
                <Percent className="w-4 h-4 text-slate-400 absolute left-3.5 top-3" />
                <input
                  type="number"
                  value={discountDraft}
                  onChange={(e) => setDiscountDraft(e.target.value)}
                  className="w-full pl-10 pr-4 py-2.5 border border-slate-300 rounded-xl text-lg font-black text-slate-900 focus:outline-accent-500"
                  min="0"
                  max="25"
                />
              </div>
            </div>
            <div className="rounded-xl bg-slate-50 border border-slate-200 p-4 text-xs space-y-2">
              <div className="flex justify-between">
                <span className="text-slate-500">Current subtotal</span>
                <span className="font-bold text-slate-900">{formatMoney(subtotal)}</span>
              </div>
              <div className="flex justify-between">
                <span className="text-slate-500">Resulting total</span>
                <span className="font-black text-slate-900">
                  {formatMoney(Math.max(0, subtotal - (subtotal * (Number(discountDraft) || 0)) / 100))}
                </span>
              </div>
            </div>
            <div className="grid grid-cols-2 gap-3">
              <button type="button" onClick={() => setDiscountModalOpen(false)} className="py-3 rounded-xl border border-slate-300 text-slate-700 font-bold text-sm hover:bg-slate-50">
                Cancel
              </button>
              <button type="button" onClick={handleApplyDiscount} className="py-3 rounded-xl bg-accent-500 text-white font-black text-sm hover:bg-accent-600">
                Apply discount
              </button>
            </div>
          </div>
        </div>
      )}

      {/* ATTACH / QUICK CREATE CUSTOMER (C-09, C-10) */}
      {customerModalOpen && (
        <div className="fixed inset-0 bg-slate-900/70 backdrop-blur-xs z-70 flex items-center justify-center p-4 animate-modal-backdrop">
          <div className="bg-white rounded-2xl w-full max-w-2xl border border-slate-300 shadow-2xl overflow-hidden animate-modal-card flex flex-col">
            <div className="p-5 border-b border-slate-200 flex items-center justify-between">
              <div>
                <h3 className="text-lg font-black text-slate-900">Attach customer</h3>
                <p className="text-xs text-slate-500 mt-1">Search by phone or create a counter customer with two fields.</p>
              </div>
              <button type="button" onClick={() => setCustomerModalOpen(false)} className="p-2 rounded-lg text-slate-400 hover:text-slate-700 hover:bg-slate-100">
                <X className="w-5 h-5" />
              </button>
            </div>
            <div className="p-5 grid grid-cols-1 lg:grid-cols-2 gap-5 overflow-y-auto min-h-0">
              <div className="space-y-3">
                <label className="text-xs font-bold text-slate-700">Phone search</label>
                <input
                  type="text"
                  value={customerSearchPhone}
                  onChange={(e) => handleCustomerPhoneLookup(e.target.value)}
                  className="w-full border border-slate-300 rounded-xl px-3.5 py-2.5 text-sm font-mono focus:outline-accent-500"
                  placeholder="0244567890"
                />
                <div className="space-y-2">
                  {customers
                    .filter((customer) => !customerSearchPhone || customer.phone.includes(customerSearchPhone))
                    .slice(0, 5)
                    .map((customer) => (
                      <button
                        key={customer.id}
                        type="button"
                        onClick={() => {
                          attachCustomer(customer);
                          setCustomerSearchPhone(customer.phone);
                          setCustomerModalOpen(false);
                        }}
                        className="w-full p-3 rounded-xl border border-slate-200 hover:bg-slate-50 text-left flex items-center justify-between"
                      >
                        <div>
                          <div className="text-sm font-bold text-slate-900">{customer.name}</div>
                          <div className="text-xs text-slate-500">{customer.phone}</div>
                        </div>
                        <span className="text-[10px] font-bold text-slate-600 bg-slate-100 rounded-full px-2 py-0.5 capitalize">
                          {customer.customerType}
                        </span>
                      </button>
                    ))}
                </div>
                <button
                  type="button"
                  onClick={() => {
                    attachCustomer(null);
                    setCustomerModalOpen(false);
                  }}
                  className="w-full py-2.5 rounded-xl border border-slate-300 text-slate-700 text-xs font-bold hover:bg-slate-50"
                >
                  Continue as walk-in
                </button>
              </div>
              <form onSubmit={handleQuickCreateCustomer} className="space-y-3">
                <div className="text-xs font-black uppercase tracking-wide text-slate-400">Quick create</div>
                {customerError && (
                  <div className="rounded-xl border border-rose-200 bg-rose-50 px-3.5 py-2.5 text-xs font-bold text-rose-700">
                    {customerError}
                  </div>
                )}
                <input
                  type="text"
                  value={newCustomerName}
                  onChange={(e) => setNewCustomerName(e.target.value)}
                  className="w-full border border-slate-300 rounded-xl px-3.5 py-2.5 text-sm focus:outline-accent-500"
                  placeholder="Customer name"
                  required
                />
                <input
                  type="text"
                  value={newCustomerPhone}
                  onChange={(e) => setNewCustomerPhone(e.target.value)}
                  className="w-full border border-slate-300 rounded-xl px-3.5 py-2.5 text-sm font-mono focus:outline-accent-500"
                  placeholder="Phone number"
                  required
                />
                <select
                  value={newCustomerType}
                  onChange={(e) => setNewCustomerType(e.target.value as Customer['customerType'])}
                  className="w-full border border-slate-300 rounded-xl px-3.5 py-2.5 text-sm bg-white focus:outline-accent-500"
                >
                  <option value="retail">Retail</option>
                  <option value="electrician">Electrician</option>
                  <option value="contractor">Contractor</option>
                  <option value="company">Company</option>
                </select>
                <button
                  type="submit"
                  disabled={customerSaving}
                  className="w-full py-3 rounded-xl bg-accent-500 disabled:opacity-50 text-white font-black text-sm hover:bg-accent-600"
                >
                  {customerSaving ? 'Saving…' : 'Create and attach'}
                </button>
              </form>
            </div>
          </div>
        </div>
      )}

      {/* HOLD SALE (C-23) */}
      {holdModalOpen && (
        <div className="fixed inset-0 bg-slate-900/70 backdrop-blur-xs z-70 flex items-center justify-center p-4 animate-modal-backdrop">
          <div className="bg-white rounded-2xl w-full max-w-md border border-slate-300 shadow-2xl p-6 space-y-5 animate-modal-card">
            <div>
              <h3 className="text-lg font-black text-slate-900">Hold sale</h3>
              <p className="text-xs text-slate-500 mt-1">Park this cart without reserving stock.</p>
            </div>
            <input
              type="text"
              value={holdLabel}
              onChange={(e) => setHoldLabel(e.target.value)}
              className="w-full border border-slate-300 rounded-xl px-3.5 py-2.5 text-sm focus:outline-accent-500"
              placeholder={`Held #${heldCarts.length + 1} (${selectedCustomer?.name || 'Walk-in'})`}
            />
            <div className="rounded-xl bg-slate-50 border border-slate-200 p-4 text-xs flex justify-between">
              <span className="text-slate-500">{cart.length} lines</span>
              <span className="font-black text-slate-900">{formatMoney(total)}</span>
            </div>
            <div className="grid grid-cols-2 gap-3">
              <button type="button" onClick={() => setHoldModalOpen(false)} className="py-3 rounded-xl border border-slate-300 text-slate-700 font-bold text-sm hover:bg-slate-50">
                Cancel
              </button>
              <button type="button" onClick={handleHoldCart} className="py-3 rounded-xl bg-accent-500 text-white font-black text-sm hover:bg-accent-600">
                Hold sale
              </button>
            </div>
          </div>
        </div>
      )}

      {/* HELD SALES DRAWER (C-22) */}
      {heldDrawerOpen && (
        <div className="fixed inset-0 z-70 flex justify-end bg-slate-900/50 backdrop-blur-xs animate-modal-backdrop">
          <div className="w-full max-w-md bg-white h-full shadow-2xl border-l border-slate-300 animate-drawer-right flex flex-col">
            <div className="p-5 border-b border-slate-200 flex items-center justify-between">
              <div>
                <h3 className="text-lg font-black text-slate-900">Held sales</h3>
                <p className="text-xs text-slate-500 mt-1">Resume or delete parked carts.</p>
              </div>
              <button type="button" onClick={() => setHeldDrawerOpen(false)} className="p-2 rounded-lg text-slate-400 hover:text-slate-700 hover:bg-slate-100">
                <X className="w-5 h-5" />
              </button>
            </div>
            <div className="flex-1 overflow-y-auto p-5 space-y-3">
              {heldCarts.map((held, idx) => (
                <div key={`${held.label}-${idx}`} className="rounded-2xl border border-slate-200 p-4 space-y-3">
                  <div className="flex items-start justify-between gap-3">
                    <div>
                      <div className="text-sm font-black text-slate-900">{held.label}</div>
                      <div className="text-xs text-slate-500 mt-0.5">
                        {held.items.length} lines • {formatMoney(held.total)} • {held.heldAt}
                      </div>
                    </div>
                    <span className="text-[10px] font-bold bg-slate-100 text-slate-600 rounded-full px-2 py-0.5">
                      Parked
                    </span>
                  </div>
                  <div className="grid grid-cols-2 gap-2">
                    <button type="button" onClick={() => handleResumeCart(idx)} className="py-2.5 rounded-xl bg-accent-500 text-white text-xs font-black hover:bg-accent-600">
                      Resume
                    </button>
                    <button
                      type="button"
                      onClick={() => void heldSalesApi.remove(held.id).then(() => setHeldCarts((prev) => prev.filter((item) => item.id !== held.id))).catch((failure) => setInlineNotice({ type: 'error', title: 'Could not delete held sale', message: failure instanceof Error ? failure.message : 'The server refused the delete.' }))}
                      className="py-2.5 rounded-xl border border-slate-300 text-slate-700 text-xs font-bold hover:bg-slate-50"
                    >
                      Delete
                    </button>
                  </div>
                </div>
              ))}
              {heldCarts.length === 0 && <div className="text-sm text-slate-500 text-center py-12">No held sales.</div>}
            </div>
          </div>
        </div>
      )}

      {/* COMPLETED SALE DIGITAL RECEIPT MODAL (PRD §9) */}
      {completedSale && (
        <div 
          onClick={() => setCompletedSale(null)}
          className="fixed inset-0 bg-slate-900/70 backdrop-blur-xs z-80 flex items-center justify-center p-4 sm:p-6 animate-modal-backdrop"
        >
          <div 
            onClick={(e) => e.stopPropagation()}
            className="bg-white rounded-xl w-full max-w-lg shadow-2xl p-6 sm:p-8 border border-slate-300 space-y-5 animate-modal-card flex flex-col max-h-[92vh] overflow-y-auto"
          >
            <div className="flex items-center justify-between shrink-0">
              <div>
                <h3 className="text-sm font-black text-slate-900">Sale complete</h3>
                <p className="text-xs text-slate-500 mt-0.5">Receipt {completedSale.receiptNumber} is ready to hand over</p>
              </div>
              <button onClick={() => setCompletedSale(null)} className="text-slate-400 hover:text-slate-600 p-1 cursor-pointer rounded-lg hover:bg-slate-100">
                <X className="w-5 h-5" />
              </button>
            </div>

            {printFailed && (
              <div className="shrink-0 rounded-xl border border-amber-200 bg-amber-50 p-3.5">
                <p className="text-xs font-black text-amber-900">Sale saved. Receipt did not print.</p>
                <p className="mt-1 text-[11px] text-amber-800">
                  Receipt {completedSale.receiptNumber} is committed and stock is decremented. Printing can be
                  retried at any time.
                </p>
                <div className="mt-3 flex gap-2">
                  <button
                    type="button"
                    onClick={() => void sendCompletedReceipt(completedSale, false)}
                    className="rounded-lg bg-slate-900 hover:bg-black px-3 py-1.5 text-xs font-bold text-white cursor-pointer"
                  >
                    Retry print
                  </button>
                  <button
                    type="button"
                    onClick={() => setPrintFailed(false)}
                    className="rounded-lg border border-amber-300 bg-white px-3 py-1.5 text-xs font-bold text-amber-800"
                  >
                    Continue without printing
                  </button>
                </div>
              </div>
            )}

            <div className="rounded-2xl border border-slate-200 bg-slate-50 p-5 text-center">
              <div className="text-xs font-black uppercase tracking-wide text-slate-500">Change due</div>
              <div className="mt-1 text-4xl font-black tracking-tight text-slate-900">
                {formatMoney(completedSale.changeDue)}
              </div>
              <div
                className={`mt-3 inline-flex items-center gap-2 rounded-full px-3 py-1 text-[11px] font-black ${
                  receiptPrintStatus === 'failed'
                    ? 'bg-rose-50 text-rose-700 border border-rose-200'
                    : receiptPrintStatus === 'sent'
                    ? 'bg-emerald-50 text-emerald-700 border border-emerald-200'
                    : 'bg-slate-100 text-slate-600 border border-slate-200'
                }`}
              >
                <Printer className="w-3.5 h-3.5" />
                {receiptPrintStatus === 'failed'
                  ? 'Print failed. Reprint when printer is ready.'
                  : receiptPrintStatus === 'sent'
                  ? 'Receipt sent to printer'
                  : 'Receipt saved, not printed'}
              </div>
            </div>

            {/*
              The receipt, rendered by the same component the sales history uses.

              This was a second full receipt written out by hand here, which is
              why the slip handed over after a sale looked nothing like the one
              reprinted later — two designs for one document. It also did its own
              change arithmetic and got it wrong: it added the change back onto
              the payments before subtracting the total, so a GH₵20 change showed
              as GH₵40.

              One component, one design, and the figures are the server's.
            */}
            <div className="flex justify-center">
              <ThermalReceiptSlip
                sale={completedSale}
                branding={receiptBranding}
                isReprint={receiptReprint}
                paperWidth={receiptPrinterWidth}
              />
            </div>

            <div className="flex flex-col sm:flex-row gap-3 pt-1 shrink-0">
              <button
                onClick={() => setCompletedSale(null)}
                className="sm:w-1/3 bg-slate-100 hover:bg-slate-200 text-slate-700 py-3 rounded-lg text-sm font-bold cursor-pointer transition-colors"
              >
                New Sale
              </button>
              <button
                onClick={() => setCompletedSale(null)}
                className="sm:w-1/3 bg-white hover:bg-slate-50 text-slate-600 border border-slate-300 py-3 rounded-lg text-sm font-bold cursor-pointer transition-colors"
              >
                Email / Skip
              </button>
              <button
                onClick={() => void sendCompletedReceipt(
                  completedSale,
                  receiptPrintStatus === 'sent',
                )}
                className="sm:w-1/3 bg-slate-900 hover:bg-black text-white py-3 rounded-lg text-sm font-bold flex items-center justify-center gap-2 cursor-pointer transition-colors shadow-xs"
              >
                <Printer className="w-5 h-5" />
                <span>{receiptPrintStatus === 'ready' ? 'Print' : 'Reprint'}</span>
              </button>
            </div>
          </div>
        </div>
      )}

      {/* Reusable Manager PIN Modal for Floor Price Override (BR-10) */}
      <ManagerPinModal
        isOpen={Boolean(floorOverrideTarget)}
        onClose={() => setFloorOverrideTarget(null)}
        title="Manager Approval: Floor Price Override"
        description="Cashier entered a price below the minimum floor price threshold. Manager authorization PIN required to proceed."
        permission="sale.approve_below_floor"
        onSuccess={handleFloorPinSuccess}
      />

      {/* FR-POS-10: a bill discount past the cashier's ceiling. */}
      <ManagerPinModal
        isOpen={pendingCartDiscount !== null}
        onClose={() => setPendingCartDiscount(null)}
        title="Manager Approval: Bill Discount"
        description={pendingCartDiscount === null
          ? ''
          : `A ${pendingCartDiscount}% discount on the whole bill is past the ${discountCeilingPercent}% this account may give. A manager's PIN authorises it.`}
        permission="sale.discount"
        onSuccess={handleCartDiscountPinSuccess}
      />
    </div>
  );
};
