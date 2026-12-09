import { csrfHeader, errorMessage, request } from './apiClient';
import type { GeneralSettings, UserRole } from './types';

/**
 * Business settings — FR-SET.
 *
 * The thresholds here are not decoration. FR-INV-06, FR-POS-10 and FR-CASH-06
 * are enforced by the server against these values, so what this screen saves
 * changes what the till actually does.
 *
 * There is no manager PIN on the wire. A single shared code makes every
 * approval it authorises anonymous — approvals are checked against each
 * approver's own PIN by `POST /api/auth/approve`, and a person sets their own
 * with {@link setOwnPin}.
 */
const toMajor = (pesewas: number | null | undefined) => (pesewas ?? 0) / 100;
const toPesewas = (major: number) => Math.round((major || 0) * 100);

export interface SettingsWire {
  companyName: string | null;
  tradingName: string | null;
  taxRegistrationNumber: string | null;
  phone: string | null;
  email: string | null;
  address: string | null;
  logoUrl: string | null;
  taxEnabled: boolean;
  taxRatePercent: number;
  currencyCode: string;
  currencySymbol: string;
  cashRounding: 'EXACT' | 'TEN_PESEWAS' | 'FIFTY_PESEWAS';
  receiptHeaderMessage: string | null;
  receiptFooterPolicy: string | null;
  receiptPrinterWidth: '80mm' | '58mm';
  autoPrintReceipt: boolean;
  receiptPrintMinimumPesewas: number;
  receiptsLocalOverride?: boolean;
  receiptsFromHeadOffice?: boolean;
  showCashierOnReceipt: boolean;
  accentColor: string;
  fontFamily: GeneralSettings['fontFamily'];
  fontScalePercent: number;
  cloudSyncIntervalMinutes: number;
  thresholds: {
    idleLockMinutes: number;
    adjustmentApprovalPesewas: number;
    cashVariancePesewas: number;
    discountCeilingByRole: Record<string, number>;
  };
  enforceFloorPriceApproval: boolean;
  enforceVoidApproval: boolean;
  enforceBlindShiftCount: boolean;
  updatedAt: string;
}

/** The app calls it '0.10'; the server names the coin. */
const ROUNDING_IN: Record<SettingsWire['cashRounding'], GeneralSettings['cashRounding']> = {
  EXACT: 'exact',
  TEN_PESEWAS: '0.10',
  FIFTY_PESEWAS: '0.50',
};
const ROUNDING_OUT: Record<GeneralSettings['cashRounding'], SettingsWire['cashRounding']> = {
  exact: 'EXACT',
  '0.10': 'TEN_PESEWAS',
  '0.50': 'FIFTY_PESEWAS',
};

const ceilings = (byRole: Record<string, number>): Record<UserRole, number> => ({
  owner: byRole.owner ?? 0,
  manager: byRole.manager ?? 0,
  cashier: byRole.cashier ?? 0,
  storekeeper: byRole.storekeeper ?? 0,
});

export const toGeneralSettings = (wire: SettingsWire): GeneralSettings => ({
  companyName: wire.companyName ?? '',
  logoUrl: wire.logoUrl ?? null,
  taxRegistrationNumber: wire.taxRegistrationNumber ?? '',
  taxEnabled: wire.taxEnabled,
  taxRatePercent: Number(wire.taxRatePercent ?? 0),
  currencySymbol: wire.currencySymbol,
  currencyCode: wire.currencyCode,
  cashRounding: ROUNDING_IN[wire.cashRounding],
  // FR-USER-01: nothing on the record is a credential, and the field stays
  // empty rather than carrying a placeholder somebody might trust.
  managerPin: '',
  enforceFloorPricePin: wire.enforceFloorPriceApproval,
  enforceVoidPin: wire.enforceVoidApproval,
  enforceBlindShiftCount: wire.enforceBlindShiftCount,
  receiptPrinterWidth: wire.receiptPrinterWidth,
  receiptHeaderMessage: wire.receiptHeaderMessage ?? '',
  receiptFooterPolicy: wire.receiptFooterPolicy ?? '',
  autoPrintReceipt: wire.autoPrintReceipt,
  receiptPrintMinimum: toMajor(wire.receiptPrintMinimumPesewas),
  receiptsLocalOverride: wire.receiptsLocalOverride ?? false,
  receiptsFromHeadOffice: wire.receiptsFromHeadOffice ?? false,
  showCashierOnReceipt: wire.showCashierOnReceipt,
  accentColor: wire.accentColor,
  fontFamily: wire.fontFamily,
  fontScalePercent: wire.fontScalePercent,
  cloudSyncIntervalMinutes: wire.cloudSyncIntervalMinutes ?? 15,
  thresholds: {
    idleLockMinutes: wire.thresholds.idleLockMinutes,
    adjustmentApprovalValue: toMajor(wire.thresholds.adjustmentApprovalPesewas),
    cashVarianceExplain: toMajor(wire.thresholds.cashVariancePesewas),
    discountCeilingByRole: ceilings(wire.thresholds.discountCeilingByRole),
  },
});

const toWire = (settings: GeneralSettings) => ({
  companyName: settings.companyName,
  taxRegistrationNumber: settings.taxRegistrationNumber || null,
  taxEnabled: settings.taxEnabled,
  taxRatePercent: settings.taxRatePercent,
  currencyCode: settings.currencyCode,
  currencySymbol: settings.currencySymbol,
  cashRounding: ROUNDING_OUT[settings.cashRounding],
  receiptHeaderMessage: settings.receiptHeaderMessage || null,
  receiptFooterPolicy: settings.receiptFooterPolicy || null,
  receiptPrinterWidth: settings.receiptPrinterWidth,
  autoPrintReceipt: settings.autoPrintReceipt,
  receiptPrintMinimumPesewas: toPesewas(settings.receiptPrintMinimum),
  receiptsLocalOverride: settings.receiptsLocalOverride,
  showCashierOnReceipt: settings.showCashierOnReceipt,
  accentColor: settings.accentColor,
  fontFamily: settings.fontFamily,
  fontScalePercent: settings.fontScalePercent,
  cloudSyncIntervalMinutes: settings.cloudSyncIntervalMinutes,
  thresholds: {
    idleLockMinutes: settings.thresholds.idleLockMinutes,
    adjustmentApprovalPesewas: toPesewas(settings.thresholds.adjustmentApprovalValue),
    cashVariancePesewas: toPesewas(settings.thresholds.cashVarianceExplain),
    discountCeilingByRole: settings.thresholds.discountCeilingByRole,
  },
  enforceFloorPriceApproval: settings.enforceFloorPricePin,
  enforceVoidApproval: settings.enforceVoidPin,
  enforceBlindShiftCount: settings.enforceBlindShiftCount,
});

/** Which of the four sections one outlet keeps for itself (head office). */
export interface OutletSections {
  receipts: boolean;
  approvals: boolean;
  tax: boolean;
  sync: boolean;
}

interface OutletSettingsWire {
  outletId: string;
  receiptsCustom: boolean;
  approvalsCustom: boolean;
  taxCustom: boolean;
  syncCustom: boolean;
  effective: SettingsWire;
}

export interface OutletSettings {
  outletId: string;
  sections: OutletSections;
  /** What the outlet runs on; a section that is not its own shows the default. */
  effective: GeneralSettings;
}

const toOutletSettings = (wire: OutletSettingsWire): OutletSettings => ({
  outletId: wire.outletId,
  sections: {
    receipts: wire.receiptsCustom,
    approvals: wire.approvalsCustom,
    tax: wire.taxCustom,
    sync: wire.syncCustom,
  },
  effective: toGeneralSettings(wire.effective),
});

/** A section that is not the outlet's own is sent as null: back to the default. */
const toOutletWire = (sections: OutletSections, values: GeneralSettings) => ({
  receipts: sections.receipts ? {
    receiptPrinterWidth: values.receiptPrinterWidth,
    autoPrintReceipt: values.autoPrintReceipt,
    receiptPrintMinimumPesewas: toPesewas(values.receiptPrintMinimum),
    showCashierOnReceipt: values.showCashierOnReceipt,
    receiptHeaderMessage: values.receiptHeaderMessage || null,
    receiptFooterPolicy: values.receiptFooterPolicy || null,
  } : null,
  approvals: sections.approvals ? {
    idleLockMinutes: values.thresholds.idleLockMinutes,
    adjustmentApprovalPesewas: toPesewas(values.thresholds.adjustmentApprovalValue),
    cashVariancePesewas: toPesewas(values.thresholds.cashVarianceExplain),
    enforceFloorPriceApproval: values.enforceFloorPricePin,
    enforceVoidApproval: values.enforceVoidPin,
    enforceBlindShiftCount: values.enforceBlindShiftCount,
  } : null,
  tax: sections.tax ? { taxEnabled: values.taxEnabled, taxRatePercent: values.taxRatePercent } : null,
  sync: sections.sync ? { cloudSyncIntervalMinutes: values.cloudSyncIntervalMinutes } : null,
});

export const settingsApi = {
  /**
   * The business default, or with an outlet what that outlet runs on: the
   * default with its own sections laid over it.
   */
  load: (outletId?: string) =>
    request<SettingsWire>(outletId ? `/api/settings?outletId=${encodeURIComponent(outletId)}` : '/api/settings')
      .then(toGeneralSettings),

  /** Head office: one outlet's own sections, for editing. */
  loadOutlet: (outletId: string) =>
    request<OutletSettingsWire>(`/api/settings/outlets/${encodeURIComponent(outletId)}`).then(toOutletSettings),

  /**
   * Head office: save which sections an outlet keeps for itself, with their
   * values. Published to that outlet alone within seconds.
   */
  saveOutlet: (outletId: string, sections: OutletSections, values: GeneralSettings) =>
    request<OutletSettingsWire>(`/api/settings/outlets/${encodeURIComponent(outletId)}`, {
      method: 'PUT',
      body: JSON.stringify(toOutletWire(sections, values)),
    }).then(toOutletSettings),

  save: (settings: GeneralSettings) =>
    request<SettingsWire>('/api/settings', {
      method: 'PUT',
      body: JSON.stringify(toWire(settings)),
    }).then(toGeneralSettings),

  /**
   * FR-SET-01: upload the business logo.
   *
   * <p>The bytes, not a link to them. `logoUrl` used to be the only field, so
   * the shop's logo had to already live somewhere on the internet — on a
   * counter whose connection cannot be relied on to make a sale.
   *
   * <p>Multipart, and no `Content-Type` is set by hand: the browser has to add
   * the multipart boundary, and setting the header manually omits it.
   */
  uploadLogo: async (file: File) => {
    const body = new FormData();
    body.append('file', file);
    const response = await fetch('/api/settings/logo', {
      method: 'POST',
      credentials: 'same-origin',
      headers: await csrfHeader(),
      body,
    });
    if (!response.ok) throw new Error(await errorMessage(response, 'The logo could not be saved.'));
    return toGeneralSettings(await response.json());
  },

  /** FR-OUT-02: one outlet's own receipt logo, in place of the business's. */
  uploadOutletLogo: async (outletId: string, file: File) => {
    const body = new FormData();
    body.append('file', file);
    const response = await fetch(`/api/settings/outlets/${encodeURIComponent(outletId)}/logo`, {
      method: 'POST',
      credentials: 'same-origin',
      headers: await csrfHeader(),
      body,
    });
    if (!response.ok) throw new Error(await errorMessage(response, 'The logo could not be saved.'));
  },

  /** FR-OUT-02: the outlet goes back to printing the business logo. */
  removeOutletLogo: async (outletId: string) => {
    const response = await fetch(`/api/settings/outlets/${encodeURIComponent(outletId)}/logo`, {
      method: 'DELETE',
      credentials: 'same-origin',
      headers: await csrfHeader(),
    });
    if (!response.ok) throw new Error(await errorMessage(response, 'The logo could not be removed.'));
  },

  /** FR-SET-01: back to no logo on the receipt. */
  removeLogo: async () => {
    const response = await fetch('/api/settings/logo', {
      method: 'DELETE',
      credentials: 'same-origin',
      headers: await csrfHeader(),
    });
    if (!response.ok) throw new Error(await errorMessage(response, 'The logo could not be removed.'));
    return toGeneralSettings(await response.json());
  },

  saveAppearance: (settings: Pick<GeneralSettings, 'accentColor' | 'fontFamily' | 'fontScalePercent'>) =>
    request<SettingsWire>('/api/settings/appearance', {
      method: 'PUT',
      body: JSON.stringify(settings),
    }).then(toGeneralSettings),

  /**
   * FR-AUTH-02: set your own approval PIN.
   *
   * The password is required because an unattended session would otherwise be
   * enough for a passer-by to mint an approval credential that outlives it.
   */
  setOwnPin: (currentPassword: string, pin: string) =>
    request<void>('/api/auth/pin', {
      method: 'POST',
      body: JSON.stringify({ currentPassword, pin }),
    }),
};
