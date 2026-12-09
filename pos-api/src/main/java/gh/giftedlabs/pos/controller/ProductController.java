package gh.giftedlabs.pos.controller;

import gh.giftedlabs.pos.dto.*;
import gh.giftedlabs.pos.rules.Permission;
import gh.giftedlabs.pos.security.OutletAccessGuard;
import gh.giftedlabs.pos.security.PosPrincipal;
import gh.giftedlabs.pos.service.PricingService;
import gh.giftedlabs.pos.service.ProductService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The catalogue — FR-PROD, FR-UOM.
 *
 * <p>Anyone signed in may read it: a cashier cannot sell what they cannot find.
 * Editing needs {@code product.edit}, creating needs {@code product.create},
 * and the server is what enforces both.
 */
@RestController
@RequestMapping("/api/products")
public class ProductController {

    private static final int MAX_PAGE = 200;

    private final ProductService products;
    private final PricingService pricing;
    private final OutletAccessGuard outletAccess;

    public ProductController(ProductService products, PricingService pricing, OutletAccessGuard outletAccess) {
        this.pricing = pricing;
        this.products = products;
        this.outletAccess = outletAccess;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('" + Permission.Codes.STOCK_VIEW + "')")
    public gh.giftedlabs.pos.dto.SliceView<ProductView> search(@RequestParam(required = false) String q,
                                    @RequestParam(defaultValue = "true") boolean activeOnly,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "50") int size) {
        return gh.giftedlabs.pos.dto.SliceView.of(
                products.search(q, activeOnly, PageRequest.of(Math.max(0, page), Math.clamp(size, 1, MAX_PAGE))));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('" + Permission.Codes.STOCK_VIEW + "')")
    public ProductView get(@PathVariable UUID id) {
        return products.get(id);
    }

    /** FR-PROD-03/04: the counter's scan lookup. */
    @GetMapping("/barcode/{code}")
    @PreAuthorize("hasAuthority('" + Permission.Codes.STOCK_VIEW + "')")
    public ResponseEntity<ProductView> byBarcode(@PathVariable String code) {
        return products.findByBarcode(code)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** FR-PROD-05: the lists behind the category and brand pickers. */
    @GetMapping("/lists")
    @PreAuthorize("hasAuthority('" + Permission.Codes.STOCK_VIEW + "')")
    public Map<String, List<String>> lists() {
        return Map.of("categories", products.categoryNames(), "brands", products.brandNames());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('" + Permission.Codes.PRODUCT_CREATE + "')")
    public ProductView create(@Valid @RequestBody ProductRequest body,
                              @AuthenticationPrincipal PosPrincipal actor, HttpServletRequest request) {
        assertStoresVisible(body.outletIds());
        return products.create(body, actor, clientIp(request));
    }

    /** D-16: commit only the rows the operator already mapped, validated and previewed. */
    @PostMapping("/import")
    @PreAuthorize("hasAuthority('" + Permission.Codes.PRODUCT_IMPORT + "')")
    public ProductImportView importProducts(@Valid @RequestBody ProductImportRequest body,
                                            @AuthenticationPrincipal PosPrincipal actor,
                                            Authentication authentication,
                                            HttpServletRequest request) {
        body.products().forEach(row -> assertStoresVisible(row.outletIds()));
        if (!body.stockOrEmpty().isEmpty()) {
            // Opening stock sets a cost, which is a receipt's right, not a catalogue editor's.
            boolean mayReceive = authentication.getAuthorities().stream()
                    .anyMatch(authority -> Permission.Codes.STOCK_RECEIVE.equals(authority.getAuthority()));
            if (!mayReceive) throw new AccessDeniedException("Missing " + Permission.Codes.STOCK_RECEIVE);
            body.stockOrEmpty().forEach(line -> outletAccess.assertVisible(line.outletId()));
        }
        return products.importProducts(body, actor, clientIp(request));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('" + Permission.Codes.PRODUCT_EDIT + "')")
    public ProductView update(@PathVariable UUID id, @Valid @RequestBody ProductRequest body,
                              @AuthenticationPrincipal PosPrincipal actor, HttpServletRequest request) {
        // Assignment is replaced as a whole, so only someone who can see every
        // store may change it — otherwise one branch could drop another's line.
        ProductRequest scoped = outletAccess.mayViewAll() ? body : body.withOutletIds(null);
        return products.update(id, scoped, actor, clientIp(request));
    }

    @PostMapping("/{id}/active")
    @PreAuthorize("hasAuthority('" + Permission.Codes.PRODUCT_EDIT + "')")
    public ProductView setActive(@PathVariable UUID id, @RequestParam boolean value,
                                 @AuthenticationPrincipal PosPrincipal actor, HttpServletRequest request) {
        return products.setActive(id, value, actor, clientIp(request));
    }

    private void assertStoresVisible(List<UUID> outletIds) {
        if (outletIds != null) outletIds.forEach(outletAccess::assertVisible);
    }

    private String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        return forwarded == null || forwarded.isBlank() ? request.getRemoteAddr() : forwarded.split(",")[0].trim();
    }

    // --- FR-PRICE-03 · FR-PRICE-06 -----------------------------------------

    /**
     * FR-PRICE-03: what this branch charges where it differs, so the till
     * prices a sale the way the server will check it.
     */
    @GetMapping("/branch-prices")
    @PreAuthorize("isAuthenticated()")
    public List<gh.giftedlabs.pos.dto.BranchPriceView> branchPrices(@RequestParam UUID outletId) {
        outletAccess.assertVisible(outletId);
        return pricing.overridesAt(outletId);
    }

    /** FR-PRICE-03: every branch that charges something different. */
    @GetMapping("/{id}/prices")
    @PreAuthorize("isAuthenticated()")
    public List<OutletPriceView> outletPrices(@PathVariable UUID id) {
        return pricing.overridesFor(id);
    }

    /**
     * FR-PRICE-03: set what this branch charges.
     *
     * <p>Needs {@code price.edit}, the same right as changing the shared price,
     * because a branch override changes what a customer pays just as surely.
     */
    @PutMapping("/{id}/prices/{outletId}")
    @PreAuthorize("hasAuthority('" + Permission.Codes.PRICE_EDIT + "')")
    public OutletPriceView setOutletPrice(@PathVariable UUID id, @PathVariable UUID outletId,
                                          @Valid @RequestBody OutletPriceRequest body,
                                          @AuthenticationPrincipal PosPrincipal actor,
                                          HttpServletRequest request) {
        return pricing.setOverride(id, outletId, body, actor, clientIp(request));
    }

    /** Back to the shared price. */
    @DeleteMapping("/{id}/prices/{outletId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('" + Permission.Codes.PRICE_EDIT + "')")
    public void clearOutletPrice(@PathVariable UUID id, @PathVariable UUID outletId,
                                 @AuthenticationPrincipal PosPrincipal actor,
                                 HttpServletRequest request) {
        pricing.clearOverride(id, outletId, actor, clientIp(request));
    }

    /**
     * FR-PRICE-06: what this product has been priced at, and by whom.
     *
     * <p>Open to anyone who may change a price or read a report. Knowing what
     * the shop used to charge is not a cost figure — FR-PRICE-07 guards cost,
     * and this is the selling price, which every customer has already seen.
     */
    @GetMapping("/{id}/price-history")
    @PreAuthorize("hasAnyAuthority('" + Permission.Codes.PRICE_EDIT + "','"
            + Permission.Codes.REPORT_VIEW + "')")
    public List<PriceHistoryView> priceHistory(@PathVariable UUID id) {
        return pricing.history(id);
    }

    /** FR-PROD-09/FR-PRICE-07: cost history is real ledger data and remains cost-protected. */
    @GetMapping("/{id}/cost-history")
    @PreAuthorize("hasAuthority('" + Permission.Codes.PRICE_VIEW_COST + "')")
    public List<CostHistoryView> costHistory(@PathVariable UUID id) {
        return products.costHistory(id);
    }
}
