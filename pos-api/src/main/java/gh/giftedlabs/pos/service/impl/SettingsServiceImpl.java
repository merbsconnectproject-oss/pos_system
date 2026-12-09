package gh.giftedlabs.pos.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import gh.giftedlabs.pos.dto.OutletConfig;
import gh.giftedlabs.pos.dto.OutletSettingsRequest;
import gh.giftedlabs.pos.dto.OutletSettingsView;
import gh.giftedlabs.pos.dto.SettingsRequest;
import gh.giftedlabs.pos.dto.SettingsView;
import gh.giftedlabs.pos.dto.AppearanceSettingsRequest;
import gh.giftedlabs.pos.entity.BusinessSettings;
import gh.giftedlabs.pos.entity.OutletSettings;
import gh.giftedlabs.pos.exception.OutletNotFoundException;
import gh.giftedlabs.pos.entity.RoleDiscountCeiling;
import gh.giftedlabs.pos.repository.BusinessSettingsRepository;
import gh.giftedlabs.pos.repository.OutletRepository;
import gh.giftedlabs.pos.repository.OutletSettingsRepository;
import gh.giftedlabs.pos.repository.RoleDiscountCeilingRepository;
import gh.giftedlabs.pos.rules.Role;
import gh.giftedlabs.pos.security.PosPrincipal;
import gh.giftedlabs.pos.service.AuditService;
import gh.giftedlabs.pos.service.DeploymentRoleService;
import gh.giftedlabs.pos.service.SettingsService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.util.*;

/**
 * FR-SET · FR-SET-06.
 *
 * <p>The named accessors are read on hot paths — the idle check runs on every
 * request — so they are served from a snapshot refreshed at most twice a
 * minute rather than from a query each time. The staleness that buys is
 * bounded and harmless: a threshold raised at 10:00 takes effect by 10:00:30,
 * and nothing here is a security boundary that a few seconds could breach.
 */
@Service
public class SettingsServiceImpl implements SettingsService {

    /**
     * FR-SET-01: what a logo may be.
     *
     * <p>An allowlist, not a denylist. These bytes are served back with the
     * content type they arrived with, so anything not on this list is a file
     * the browser might execute.
     */
    private static final List<String> ALLOWED_LOGO_TYPES = List.of(
            "image/png", "image/jpeg", "image/webp", "image/gif", "image/svg+xml");

    /** A receipt header, not a photograph. 512 KB is generous for a shop logo. */
    private static final int MAX_LOGO_BYTES = 512 * 1024;

    private static final Duration SNAPSHOT_TTL = Duration.ofSeconds(30);

    private final BusinessSettingsRepository settings;
    private final RoleDiscountCeilingRepository ceilings;
    private final AuditService audit;
    private final Clock clock;

    private volatile Snapshot snapshot;

    private final DeploymentRoleService roles;
    private final OutletSettingsRepository outletSettings;
    private final OutletRepository outlets;
    private final ObjectMapper json;

    public SettingsServiceImpl(BusinessSettingsRepository settings, RoleDiscountCeilingRepository ceilings,
                               AuditService audit, Clock clock, DeploymentRoleService roles,
                               OutletSettingsRepository outletSettings, OutletRepository outlets,
                               ObjectMapper json) {
        this.settings = settings;
        this.ceilings = ceilings;
        this.audit = audit;
        this.clock = clock;
        this.roles = roles;
        this.outletSettings = outletSettings;
        this.outlets = outlets;
        this.json = json;
    }

    @Override
    @Transactional(readOnly = true)
    public SettingsView current() {
        return SettingsView.of(row(), ceilingMap());
    }

    @Override
    @Transactional(readOnly = true)
    public SettingsView current(UUID outletId) {
        if (outletId == null) return current();
        return SettingsView.of(row(), ceilingMap(), outletSettings.findById(outletId).orElse(null));
    }

    @Override
    @Transactional(readOnly = true)
    public OutletSettingsView outletSettings(UUID outletId) {
        if (!outlets.existsById(outletId)) throw new OutletNotFoundException(outletId);
        return outletView(outletId, outletSettings.findById(outletId).orElse(null));
    }

    /**
     * Head office: which sections this outlet keeps for itself.
     *
     * <p>A section sent null goes back to the default; its last values stay on
     * the row so making it custom again starts from them. The change reaches
     * the outlet with its next publication, which {@code PublishOnAdminChange}
     * makes within seconds — and only that outlet's, since nothing in any
     * other outlet's configuration moved.
     */
    @Override
    @Transactional
    public OutletSettingsView updateOutletSettings(UUID outletId, OutletSettingsRequest request,
                                                   PosPrincipal actor, String clientIp) {
        if (!outlets.existsById(outletId)) throw new OutletNotFoundException(outletId);
        OutletSettings row = outletSettings.findById(outletId).orElseGet(() -> new OutletSettings(outletId));
        Map<String, Object> before = outletFields(row);

        OutletSettingsRequest.Receipts receipts = request.receipts();
        if (receipts == null) row.setReceipts(false, null, null, null, null, null, null);
        else row.setReceipts(true, receipts.receiptPrinterWidth(), receipts.autoPrintReceipt(),
                receipts.receiptPrintMinimumPesewas(), receipts.showCashierOnReceipt(),
                blankToNull(receipts.receiptHeaderMessage()), blankToNull(receipts.receiptFooterPolicy()));

        OutletSettingsRequest.Approvals approvals = request.approvals();
        if (approvals == null) row.setApprovals(false, null, null, null, null, null, null);
        else row.setApprovals(true, approvals.idleLockMinutes(), approvals.adjustmentApprovalPesewas(),
                approvals.cashVariancePesewas(), approvals.enforceFloorPriceApproval(),
                approvals.enforceVoidApproval(), approvals.enforceBlindShiftCount());

        OutletSettingsRequest.Tax tax = request.tax();
        if (tax == null) row.setTax(false, null, null);
        else row.setTax(true, tax.taxEnabled(), tax.taxRatePercent());

        OutletSettingsRequest.Sync sync = request.sync();
        if (sync == null) row.setSync(false, null);
        else row.setSync(true, sync.cloudSyncIntervalMinutes());

        row.touch(actor.userId(), clock.instant());
        outletSettings.saveAndFlush(row);
        snapshot = null;

        audit.record(actor.userId(), "OUTLET_SETTINGS_CHANGED", "outlet", outletId,
                before, outletFields(row), outletId, null, clientIp);
        return outletView(outletId, row);
    }

    private OutletSettingsView outletView(UUID outletId, OutletSettings row) {
        return new OutletSettingsView(outletId,
                row != null && row.isReceiptsCustom(),
                row != null && row.isApprovalsCustom(),
                row != null && row.isTaxCustom(),
                row != null && row.isSyncCustom(),
                SettingsView.of(row(), ceilingMap(), row));
    }

    /** FR-SET-01 · FR-USER-08: changed by one person, at one time, on the record. */
    @Override
    @Transactional
    public SettingsView update(SettingsRequest request, PosPrincipal actor, String clientIp) {
        BusinessSettings row = row();
        // Branch: the receipt settings are head office's unless this shop keeps
        // its own. Before any head office has sent them they are the shop's.
        boolean receiptsFromHeadOffice = roles.isBranch() && row.getPublishedReceipts() != null;
        boolean wasOverriding = row.isReceiptsLocalOverride();
        boolean overriding = request.receiptsLocalOverride() == null
                ? wasOverriding : request.receiptsLocalOverride();
        boolean restoreHeadOffice = receiptsFromHeadOffice && wasOverriding && !overriding;
        boolean receiptsHeld = receiptsFromHeadOffice && !overriding && !wasOverriding;
        if (roles.isBranch()) refuseHeadOfficeFields(row, request, receiptsFromHeadOffice, receiptsHeld);
        Map<String, Object> before = fields(row, ceilingMap());

        row.setCompanyName(request.companyName().trim());
        row.setTradingName(blankToNull(request.tradingName()));
        row.setTaxRegistrationNumber(blankToNull(request.taxRegistrationNumber()));
        row.setPhone(blankToNull(request.phone()));
        row.setEmail(blankToNull(request.email()));
        row.setAddress(blankToNull(request.address()));
        row.setLogoUrl(blankToNull(request.logoUrl()));

        row.setTaxEnabled(request.taxEnabled());
        row.setTaxRatePercent(request.taxRatePercent());
        row.setCurrencyCode(request.currencyCode().trim().toUpperCase(Locale.ROOT));
        row.setCurrencySymbol(request.currencySymbol().trim());
        row.setCashRounding(BusinessSettings.CashRounding.valueOf(request.cashRounding()));

        if (restoreHeadOffice) {
            // Back on head office's: what it last sent, whatever the form held.
            applyReceipts(row, readReceipts(row.getPublishedReceipts()));
        } else if (!receiptsHeld) {
            row.setReceiptHeaderMessage(blankToNull(request.receiptHeaderMessage()));
            row.setReceiptFooterPolicy(blankToNull(request.receiptFooterPolicy()));
            row.setReceiptPrinterWidth(request.receiptPrinterWidth());
            row.setAutoPrintReceipt(request.autoPrintReceipt());
            row.setReceiptPrintMinimumPesewas(
                    request.receiptPrintMinimumPesewas() == null ? 0 : request.receiptPrintMinimumPesewas());
            row.setShowCashierOnReceipt(request.showCashierOnReceipt());
        }
        row.setReceiptsLocalOverride(receiptsFromHeadOffice && overriding);

        // FR-SET-03: stored upper-case so two spellings of one colour do not
        // read as a change in the audit log.
        row.setAccentColor(request.accentColor().toUpperCase(Locale.ROOT));
        row.setFontFamily(BusinessSettings.FontFamily.valueOf(request.fontFamily()));
        row.setFontScalePercent(request.fontScalePercent());
        row.setCloudSyncIntervalMinutes(request.cloudSyncIntervalMinutes());

        SettingsRequest.Thresholds wanted = request.thresholds();
        row.setIdleLockMinutes(wanted.idleLockMinutes());
        row.setAdjustmentApprovalPesewas(wanted.adjustmentApprovalPesewas());
        row.setCashVariancePesewas(wanted.cashVariancePesewas());

        row.setEnforceFloorPriceApproval(request.enforceFloorPriceApproval());
        row.setEnforceVoidApproval(request.enforceVoidApproval());
        row.setEnforceBlindShiftCount(request.enforceBlindShiftCount());

        applyCeilings(wanted.discountCeilingByRole());

        row.touch(actor.userId(), clock.instant());
        settings.saveAndFlush(row);
        snapshot = null;

        Map<String, BigDecimal> after = ceilingMap();
        audit.record(actor.userId(), "SETTINGS_CHANGED", "settings", null,
                before, fields(row, after), actor.outletId(), null, clientIp);

        return SettingsView.of(row, after);
    }

    /** FR-SET-03: appearance has its own permission and cannot mutate general settings. */
    @Override
    @Transactional
    public SettingsView updateAppearance(AppearanceSettingsRequest request, PosPrincipal actor, String clientIp) {
        BusinessSettings row = row();
        Map<String, BigDecimal> ceilingsByRole = ceilingMap();
        Map<String, Object> before = fields(row, ceilingsByRole);

        row.setAccentColor(request.accentColor().toUpperCase(Locale.ROOT));
        row.setFontFamily(BusinessSettings.FontFamily.valueOf(request.fontFamily()));
        row.setFontScalePercent(request.fontScalePercent());
        row.touch(actor.userId(), clock.instant());
        settings.saveAndFlush(row);

        audit.record(actor.userId(), "SETTINGS_CHANGED", "settings", null,
                before, fields(row, ceilingsByRole), actor.outletId(), null, clientIp);
        return SettingsView.of(row, ceilingsByRole);
    }

    /**
     * FR-SET-01: store the logo bytes.
     *
     * <p>The content type is checked against an allowlist rather than trusted:
     * these bytes are served back to a browser later, and a file that arrives
     * claiming to be {@code text/html} and is served as such is stored XSS on
     * the shop's own domain.
     *
     * <p>`logo_url` is set to the endpoint that serves it, so every reader —
     * the receipt renderer included — keeps using the one field it already
     * reads and none of them needs to know the bytes moved.
     */
    @Override
    @Transactional
    public SettingsView storeLogo(byte[] bytes, String contentType, PosPrincipal actor, String clientIp) {
        BusinessSettings row = row();
        Map<String, BigDecimal> ceilingsByRole = ceilingMap();
        Map<String, Object> before = fields(row, ceilingsByRole);

        if (bytes == null || bytes.length == 0) {
            row.setLogo(null, null, null);
            row.setLogoUrl(null);
        } else {
            String clean = checkedLogoType(bytes, contentType);
            row.setLogo(bytes, clean, clock.instant());
            row.setLogoUrl("/api/settings/logo");
        }

        row.touch(actor.userId(), clock.instant());
        settings.saveAndFlush(row);

        audit.record(actor.userId(), "SETTINGS_LOGO_CHANGED", "settings", null,
                before, fields(row, ceilingsByRole), actor.outletId(), null, clientIp);
        return SettingsView.of(row, ceilingsByRole);
    }

    /** The allowlisted content type for these bytes, or the refusal. */
    private static String checkedLogoType(byte[] bytes, String contentType) {
        String clean = ALLOWED_LOGO_TYPES.stream()
                .filter(allowed -> allowed.equalsIgnoreCase(
                        contentType == null ? "" : contentType.trim()))
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                        "A logo must be a PNG, JPEG, WebP, GIF or SVG image"));
        if (bytes.length > MAX_LOGO_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "A logo must be smaller than %d KB".formatted(MAX_LOGO_BYTES / 1024));
        }
        return clean;
    }

    @Override
    @Transactional
    public void storeOutletLogo(UUID outletId, byte[] bytes, String contentType,
                                PosPrincipal actor, String clientIp) {
        gh.giftedlabs.pos.entity.Outlet outlet = outlets.findById(outletId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such outlet"));
        boolean had = outlet.getLogoBytes() != null;
        if (bytes == null || bytes.length == 0) {
            outlet.setLogo(null, null);
            outlet.setLogoUrl(null);
        } else {
            outlet.setLogo(bytes, checkedLogoType(bytes, contentType));
            outlet.setLogoUrl("/api/settings/outlets/" + outletId + "/logo");
        }
        outlets.saveAndFlush(outlet);

        audit.record(actor.userId(), "OUTLET_LOGO_CHANGED", "outlet", outletId,
                Map.of("ownLogo", had), Map.of("ownLogo", outlet.getLogoBytes() != null),
                outletId, null, clientIp);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<StoredLogo> outletLogo(UUID outletId) {
        return outlets.findById(outletId)
                .filter(outlet -> outlet.getLogoBytes() != null && outlet.getLogoContentType() != null)
                .map(outlet -> new StoredLogo(outlet.getLogoBytes(), outlet.getLogoContentType(), null));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<StoredLogo> logo() {
        BusinessSettings row = row();
        if (row.getLogoBytes() == null || row.getLogoContentType() == null) return Optional.empty();
        return Optional.of(new StoredLogo(
                row.getLogoBytes(), row.getLogoContentType(), row.getLogoUpdatedAt()));
    }

    @Override
    public BigDecimal salesTaxRate() { return snapshot().salesTaxRate(); }

    @Override
    public BigDecimal salesTaxRate(UUID outletId) {
        Snapshot held = snapshot();
        OutletSettings outlet = held.outlet(outletId);
        if (outlet == null || !outlet.isTaxCustom()) return held.salesTaxRate();
        return Boolean.TRUE.equals(outlet.getTaxEnabled()) && outlet.getTaxRatePercent() != null
                ? outlet.getTaxRatePercent() : BigDecimal.ZERO;
    }

    @Override
    public long cashVarianceThreshold() { return snapshot().cashVariance(); }

    @Override
    public long cashVarianceThreshold(UUID outletId) {
        Snapshot held = snapshot();
        OutletSettings outlet = held.outlet(outletId);
        return outlet != null && outlet.isApprovalsCustom() ? outlet.getCashVariancePesewas() : held.cashVariance();
    }

    @Override
    public long adjustmentApprovalThreshold() { return snapshot().adjustmentApproval(); }

    @Override
    public long adjustmentApprovalThreshold(UUID outletId) {
        Snapshot held = snapshot();
        OutletSettings outlet = held.outlet(outletId);
        return outlet != null && outlet.isApprovalsCustom()
                ? outlet.getAdjustmentApprovalPesewas() : held.adjustmentApproval();
    }

    @Override
    @Transactional(readOnly = true)
    public String receiptFooterPolicy(UUID outletId) {
        return current(outletId).receiptFooterPolicy();
    }

    @Override
    public Duration idleTimeout() { return Duration.ofMinutes(snapshot().idleLockMinutes()); }

    @Override
    public Duration idleTimeout(UUID outletId) {
        Snapshot held = snapshot();
        OutletSettings outlet = held.outlet(outletId);
        return Duration.ofMinutes(outlet != null && outlet.isApprovalsCustom()
                ? outlet.getIdleLockMinutes() : held.idleLockMinutes());
    }

    @Override
    public Duration cloudSyncInterval() { return Duration.ofMinutes(snapshot().cloudSyncIntervalMinutes()); }

    @Override
    public BigDecimal discountCeiling(Set<Role> roles) {
        Map<String, BigDecimal> byRole = snapshot().ceilings();
        return roles.stream()
                .map(role -> byRole.getOrDefault(role.key(), BigDecimal.ZERO))
                .max(Comparator.naturalOrder())
                // No role is no ceiling to spend: someone with no role has not
                // been trusted with a discount, they have simply not been set up.
                .orElse(BigDecimal.ZERO);
    }

    // --- internals ---------------------------------------------------------

    private BusinessSettings row() {
        return settings.findById(BusinessSettings.SINGLETON_ID)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                        "Business settings are missing"));
    }

    /**
     * On a branch, the fields the configuration pull writes belong to head
     * office: a change here would hold until the next Cloud Sync and then
     * silently revert. The rest — paper width, auto-print, the cashier's name
     * on the receipt, contact details, font — are this till's own.
     *
     * <p>Compared after the same normalising {@code update} applies, so a form
     * that sends back exactly what it was given is never refused.
     */
    private void refuseHeadOfficeFields(BusinessSettings row, SettingsRequest request,
                                        boolean receiptsFromHeadOffice, boolean receiptsHeld) {
        SettingsRequest.Thresholds wanted = request.thresholds();
        List<String> changed = new ArrayList<>();
        if (!Objects.equals(row.getCompanyName(), request.companyName().trim())) changed.add("business name");
        if (!Objects.equals(row.getTaxRegistrationNumber(), blankToNull(request.taxRegistrationNumber()))) {
            changed.add("tax registration number");
        }
        if (row.isTaxEnabled() != request.taxEnabled()
                || row.getTaxRatePercent().compareTo(request.taxRatePercent()) != 0) changed.add("tax");
        if (!row.getCurrencyCode().equals(request.currencyCode().trim().toUpperCase(Locale.ROOT))
                || !row.getCurrencySymbol().equals(request.currencySymbol().trim())) changed.add("currency");
        if (row.getCashRounding() != BusinessSettings.CashRounding.valueOf(request.cashRounding())) {
            changed.add("cash rounding");
        }
        // Before head office sends receipt settings, only its messages are its;
        // after, the whole section is, unless this shop has taken it over.
        boolean messagesHeld = receiptsFromHeadOffice ? receiptsHeld : true;
        if (messagesHeld && (!Objects.equals(row.getReceiptHeaderMessage(), blankToNull(request.receiptHeaderMessage()))
                || !Objects.equals(row.getReceiptFooterPolicy(), blankToNull(request.receiptFooterPolicy())))) {
            changed.add("receipt messages");
        }
        long minimum = request.receiptPrintMinimumPesewas() == null ? 0 : request.receiptPrintMinimumPesewas();
        if (receiptsHeld && (!row.getReceiptPrinterWidth().equals(request.receiptPrinterWidth())
                || row.isAutoPrintReceipt() != request.autoPrintReceipt()
                || row.getReceiptPrintMinimumPesewas() != minimum
                || row.isShowCashierOnReceipt() != request.showCashierOnReceipt())) {
            changed.add("receipt and printer settings");
        }
        if (!row.getAccentColor().equalsIgnoreCase(request.accentColor())) changed.add("accent colour");
        if (row.getCloudSyncIntervalMinutes() != request.cloudSyncIntervalMinutes()) {
            changed.add("Cloud Sync frequency");
        }
        if (row.getIdleLockMinutes() != wanted.idleLockMinutes()
                || row.getAdjustmentApprovalPesewas() != wanted.adjustmentApprovalPesewas()
                || row.getCashVariancePesewas() != wanted.cashVariancePesewas()
                || !sameCeilings(ceilingMap(), wanted.discountCeilingByRole())
                || row.isEnforceFloorPriceApproval() != request.enforceFloorPriceApproval()
                || row.isEnforceVoidApproval() != request.enforceVoidApproval()
                || row.isEnforceBlindShiftCount() != request.enforceBlindShiftCount()) {
            changed.add("approval rules and limits");
        }
        if (changed.isEmpty()) return;
        throw new ResponseStatusException(HttpStatus.CONFLICT,
                "The %s %s set by head office and reach this branch with Cloud Sync. Change %s at head "
                        .formatted(String.join(", ", changed), changed.size() == 1 ? "is" : "are",
                                changed.size() == 1 ? "it" : "them")
                        + "office"
                        + (receiptsHeld
                            ? ", or switch on \"Override on this shop\" under Hardware & Receipts to keep this "
                                + "shop's own receipt settings."
                            : "; this branch's own settings — receipt paper, printing, font — can still be saved here."));
    }

    private static boolean sameCeilings(Map<String, BigDecimal> current, Map<String, BigDecimal> wanted) {
        if (wanted == null) return true;
        for (Map.Entry<String, BigDecimal> entry : wanted.entrySet()) {
            // Keyed as applyCeilings keys them, so a form's casing is not a change.
            String role = entry.getKey() == null ? "" : entry.getKey().trim().toLowerCase(Locale.ROOT);
            BigDecimal mine = current.get(role);
            if (mine == null || entry.getValue() == null || mine.compareTo(entry.getValue()) != 0) return false;
        }
        return true;
    }

    private Map<String, BigDecimal> ceilingMap() {
        Map<String, BigDecimal> byRole = new LinkedHashMap<>();
        for (Role role : Role.values()) byRole.put(role.key(), BigDecimal.ZERO);
        for (RoleDiscountCeiling ceiling : ceilings.findAll()) {
            byRole.put(ceiling.getRole(), ceiling.getMaxPercent());
        }
        return byRole;
    }

    /**
     * Only roles that exist are stored. A ceiling for a role nobody holds is a
     * row that will be read one day as though somebody configured it.
     */
    private void applyCeilings(Map<String, BigDecimal> wanted) {
        if (wanted == null || wanted.isEmpty()) return;

        Map<String, RoleDiscountCeiling> existing = new LinkedHashMap<>();
        ceilings.findAll().forEach(row -> existing.put(row.getRole(), row));

        for (Map.Entry<String, BigDecimal> entry : wanted.entrySet()) {
            String key = entry.getKey() == null ? "" : entry.getKey().trim().toLowerCase(Locale.ROOT);
            BigDecimal percent = entry.getValue();
            if (Arrays.stream(Role.values()).noneMatch(role -> role.key().equals(key))) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown role: " + entry.getKey());
            }
            if (percent == null || percent.signum() < 0 || percent.compareTo(new BigDecimal("100")) > 0) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "A discount ceiling is a percentage between 0 and 100");
            }
            RoleDiscountCeiling row = existing.get(key);
            if (row == null) ceilings.save(new RoleDiscountCeiling(key, percent));
            else row.setMaxPercent(percent);
        }
        ceilings.flush();
    }

    private Snapshot snapshot() {
        Snapshot held = snapshot;
        if (held != null && held.takenAt().plus(SNAPSHOT_TTL).isAfter(clock.instant())) return held;

        Snapshot fresh = load();
        snapshot = fresh;
        return fresh;
    }

    protected Snapshot load() {
        BusinessSettings row = row();
        Map<UUID, OutletSettings> byOutlet = new HashMap<>();
        outletSettings.findAll().forEach(outlet -> byOutlet.put(outlet.getOutletId(), outlet));
        return new Snapshot(row.getCashVariancePesewas(), row.getAdjustmentApprovalPesewas(),
                row.getIdleLockMinutes(), row.getCloudSyncIntervalMinutes(), ceilingMap(),
                row.isTaxEnabled() && row.getTaxRatePercent() != null ? row.getTaxRatePercent() : BigDecimal.ZERO,
                Map.copyOf(byOutlet), clock.instant());
    }

    private Map<String, Object> fields(BusinessSettings row, Map<String, BigDecimal> byRole) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("companyName", row.getCompanyName());
        state.put("tradingName", row.getTradingName());
        state.put("taxRegistrationNumber", row.getTaxRegistrationNumber());
        state.put("taxEnabled", row.isTaxEnabled());
        state.put("taxRatePercent", row.getTaxRatePercent());
        state.put("currency", row.getCurrencyCode() + " " + row.getCurrencySymbol());
        state.put("cashRounding", row.getCashRounding().name());
        state.put("receiptPrinterWidth", row.getReceiptPrinterWidth());
        state.put("autoPrintReceipt", row.isAutoPrintReceipt());
        state.put("receiptPrintMinimumPesewas", row.getReceiptPrintMinimumPesewas());
        state.put("receiptsLocalOverride", row.isReceiptsLocalOverride());
        state.put("showCashierOnReceipt", row.isShowCashierOnReceipt());
        state.put("accentColor", row.getAccentColor());
        state.put("fontFamily", row.getFontFamily().name());
        state.put("fontScalePercent", row.getFontScalePercent());
        state.put("idleLockMinutes", row.getIdleLockMinutes());
        state.put("cloudSyncIntervalMinutes", row.getCloudSyncIntervalMinutes());
        state.put("adjustmentApprovalPesewas", row.getAdjustmentApprovalPesewas());
        state.put("cashVariancePesewas", row.getCashVariancePesewas());
        state.put("enforceFloorPriceApproval", row.isEnforceFloorPriceApproval());
        state.put("enforceVoidApproval", row.isEnforceVoidApproval());
        state.put("enforceBlindShiftCount", row.isEnforceBlindShiftCount());
        // Each ceiling under its own key, so the audit says which role changed
        // rather than that "the ceilings" did.
        byRole.forEach((role, percent) -> state.put("discountCeiling." + role, percent));
        return state;
    }

    private static Map<String, Object> outletFields(OutletSettings row) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("receiptsCustom", row.isReceiptsCustom());
        if (row.isReceiptsCustom()) {
            state.put("receiptPrinterWidth", row.getReceiptPrinterWidth());
            state.put("autoPrintReceipt", row.getAutoPrintReceipt());
            state.put("receiptPrintMinimumPesewas", row.getReceiptPrintMinimumPesewas());
            state.put("showCashierOnReceipt", row.getShowCashierOnReceipt());
            state.put("receiptHeaderMessage", row.getReceiptHeaderMessage());
            state.put("receiptFooterPolicy", row.getReceiptFooterPolicy());
        }
        state.put("approvalsCustom", row.isApprovalsCustom());
        if (row.isApprovalsCustom()) {
            state.put("idleLockMinutes", row.getIdleLockMinutes());
            state.put("adjustmentApprovalPesewas", row.getAdjustmentApprovalPesewas());
            state.put("cashVariancePesewas", row.getCashVariancePesewas());
            state.put("enforceFloorPriceApproval", row.getEnforceFloorPriceApproval());
            state.put("enforceVoidApproval", row.getEnforceVoidApproval());
            state.put("enforceBlindShiftCount", row.getEnforceBlindShiftCount());
        }
        state.put("taxCustom", row.isTaxCustom());
        if (row.isTaxCustom()) {
            state.put("taxEnabled", row.getTaxEnabled());
            state.put("taxRatePercent", row.getTaxRatePercent());
        }
        state.put("syncCustom", row.isSyncCustom());
        if (row.isSyncCustom()) state.put("cloudSyncIntervalMinutes", row.getCloudSyncIntervalMinutes());
        return state;
    }

    private OutletConfig.Receipts readReceipts(String stored) {
        try {
            return json.readValue(stored, OutletConfig.Receipts.class);
        } catch (JsonProcessingException unreadable) {
            throw new IllegalStateException("Head office's stored receipt settings could not be read", unreadable);
        }
    }

    /** The same fields a configuration pull writes, so the two cannot drift. */
    public static void applyReceipts(BusinessSettings row, OutletConfig.Receipts receipts) {
        row.setReceiptPrinterWidth(receipts.receiptPrinterWidth());
        row.setAutoPrintReceipt(receipts.autoPrintReceipt());
        row.setReceiptPrintMinimumPesewas(receipts.receiptPrintMinimumPesewas());
        row.setShowCashierOnReceipt(receipts.showCashierOnReceipt());
        row.setReceiptHeaderMessage(receipts.receiptHeaderMessage());
        row.setReceiptFooterPolicy(receipts.receiptFooterPolicy());
    }

    private String blankToNull(String value) {
        if (value == null) return null;
        String clean = value.trim();
        return clean.isEmpty() ? null : clean;
    }

    /** What the rules read, held for {@link #SNAPSHOT_TTL}. */
    protected record Snapshot(long cashVariance, long adjustmentApproval, int idleLockMinutes,
                              int cloudSyncIntervalMinutes,
                              Map<String, BigDecimal> ceilings, BigDecimal salesTaxRate,
                              Map<UUID, OutletSettings> outlets,
                              java.time.Instant takenAt) {

        OutletSettings outlet(UUID outletId) {
            return outletId == null ? null : outlets.get(outletId);
        }
    }
}
