package gh.giftedlabs.pos.service.impl;

import gh.giftedlabs.pos.dto.SupplierPaymentRequest;
import gh.giftedlabs.pos.dto.SupplierPaymentView;
import gh.giftedlabs.pos.dto.SupplierRequest;
import gh.giftedlabs.pos.dto.SupplierView;
import gh.giftedlabs.pos.entity.Supplier;
import gh.giftedlabs.pos.entity.SupplierPayment;
import gh.giftedlabs.pos.entity.User;
import gh.giftedlabs.pos.exception.CatalogueListException;
import gh.giftedlabs.pos.repository.GoodsReceiptRepository;
import gh.giftedlabs.pos.repository.SupplierPaymentRepository;
import gh.giftedlabs.pos.repository.SupplierRepository;
import gh.giftedlabs.pos.repository.UserRepository;
import gh.giftedlabs.pos.security.PosPrincipal;
import gh.giftedlabs.pos.service.AuditService;
import gh.giftedlabs.pos.service.SupplierService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** FR-SUP-01. */
@Service
public class SupplierServiceImpl implements SupplierService {

    private final SupplierRepository suppliers;
    private final GoodsReceiptRepository receipts;
    private final AuditService audit;
    private final SupplierPaymentRepository payments;
    private final UserRepository users;
    private final Clock clock;

    public SupplierServiceImpl(SupplierRepository suppliers, GoodsReceiptRepository receipts, AuditService audit,
                               SupplierPaymentRepository payments, UserRepository users, Clock clock) {
        this.suppliers = suppliers;
        this.receipts = receipts;
        this.audit = audit;
        this.payments = payments;
        this.users = users;
        this.clock = clock;
    }

    @Override
    @Transactional(readOnly = true)
    public List<SupplierView> list(boolean includeInactive) {
        List<Supplier> found = includeInactive
                ? suppliers.findAllByOrderByNameAsc()
                : suppliers.findAllByActiveTrueOrderByNameAsc();
        return found.stream().map(this::view).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public SupplierView get(UUID id) {
        return view(suppliers.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such supplier")));
    }

    @Override
    @Transactional
    public SupplierView create(SupplierRequest request, PosPrincipal actor, String clientIp) {
        String name = request.name().trim();
        if (suppliers.nameTaken(name, null)) throw CatalogueListException.duplicate("supplier", name);

        Supplier supplier = new Supplier(name);
        apply(request, supplier);
        Supplier saved = suppliers.save(supplier);

        audit.record(actor.userId(), "SUPPLIER_CREATED", "supplier", saved.getId(),
                null, snapshot(saved), actor.outletId(), null, clientIp);
        return view(saved);
    }

    @Override
    @Transactional
    public SupplierView update(UUID id, SupplierRequest request, PosPrincipal actor, String clientIp) {
        Supplier supplier = suppliers.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such supplier"));
        Map<String, Object> before = snapshot(supplier);

        String name = request.name().trim();
        if (suppliers.nameTaken(name, id)) throw CatalogueListException.duplicate("supplier", name);

        supplier.setName(name);
        apply(request, supplier);

        audit.record(actor.userId(), "SUPPLIER_UPDATED", "supplier", id,
                before, snapshot(supplier), actor.outletId(), null, clientIp);
        return view(supplier);
    }

    @Override
    @Transactional
    public SupplierView setActive(UUID id, boolean active, PosPrincipal actor, String clientIp) {
        Supplier supplier = suppliers.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such supplier"));

        if (active) supplier.activate(); else supplier.deactivate();

        audit.record(actor.userId(), active ? "SUPPLIER_RESTORED" : "SUPPLIER_RETIRED", "supplier", id,
                null, Map.of("name", supplier.getName()), actor.outletId(), null, clientIp);
        return view(supplier);
    }

    @Override
    @Transactional(readOnly = true)
    public List<SupplierPaymentView> payments(UUID supplierId) {
        existing(supplierId);
        return payments.findAllBySupplierIdOrderByPaidOnDescCreatedAtDesc(supplierId).stream()
                .map(this::paymentView).toList();
    }

    @Override
    @Transactional
    public SupplierPaymentView recordPayment(UUID supplierId, SupplierPaymentRequest request,
                                             PosPrincipal actor, String clientIp) {
        Supplier supplier = existing(supplierId);
        SupplierPayment payment = payments.save(new SupplierPayment(
                supplierId, request.outletId(), request.paidOn(), request.amount(),
                SupplierPayment.Method.valueOf(request.method()),
                trimmed(request.reference()), trimmed(request.note()), actor.userId(), clock.instant()));

        Map<String, Object> state = new LinkedHashMap<>();
        state.put("supplier", supplier.getName());
        state.put("amount", payment.getAmountPesewas());
        state.put("method", payment.getMethod().name());
        state.put("paidOn", payment.getPaidOn().toString());
        if (payment.getReference() != null) state.put("reference", payment.getReference());
        audit.record(actor.userId(), "SUPPLIER_PAYMENT_RECORDED", "supplier_payment", payment.getId(),
                null, state, request.outletId() != null ? request.outletId() : actor.outletId(), null, clientIp);
        return paymentView(payment);
    }

    @Override
    @Transactional
    public SupplierPaymentView voidPayment(UUID supplierId, UUID paymentId, String reason,
                                           PosPrincipal actor, String clientIp) {
        SupplierPayment payment = payments.findById(paymentId)
                .filter(found -> found.getSupplierId().equals(supplierId))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such payment"));
        if (payment.isVoided()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "That payment is already voided");
        }
        payment.voidBy(actor.userId(), clock.instant(), reason.trim());

        audit.record(actor.userId(), "SUPPLIER_PAYMENT_VOIDED", "supplier_payment", paymentId,
                Map.of("amount", payment.getAmountPesewas(), "voided", false),
                Map.of("amount", payment.getAmountPesewas(), "voided", true, "reason", reason.trim()),
                payment.getOutletId() != null ? payment.getOutletId() : actor.outletId(), null, clientIp);
        return paymentView(payment);
    }

    private Supplier existing(UUID id) {
        return suppliers.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such supplier"));
    }

    private SupplierPaymentView paymentView(SupplierPayment payment) {
        return new SupplierPaymentView(payment.getId(), payment.getSupplierId(), payment.getOutletId(),
                payment.getPaidOn(), payment.getAmountPesewas(), payment.getMethod().name(),
                payment.getReference(), payment.getNote(), userName(payment.getRecordedBy()),
                payment.getCreatedAt(), payment.isVoided(),
                payment.getVoidedBy() == null ? null : userName(payment.getVoidedBy()),
                payment.getVoidedAt(), payment.getVoidReason());
    }

    private String userName(UUID id) {
        return users.findById(id).map(User::getFullName).orElse("(removed)");
    }

    private void apply(SupplierRequest request, Supplier supplier) {
        supplier.setContactPerson(trimmed(request.contactPerson()));
        supplier.setPhone(trimmed(request.phone()));
        supplier.setEmail(trimmed(request.email()));
        supplier.setAddress(trimmed(request.address()));
        supplier.setPaymentTerms(trimmed(request.paymentTerms()));
        supplier.setNotes(trimmed(request.notes()));
        supplier.setCategorySupplied(trimmed(request.categorySupplied()));
        supplier.setOutletId(request.outletId());
    }

    private SupplierView view(Supplier supplier) {
        return SupplierView.of(supplier, receipts.totalSuppliedBy(supplier.getId()),
                payments.totalPaidTo(supplier.getId()));
    }

    private Map<String, Object> snapshot(Supplier supplier) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("name", supplier.getName());
        state.put("contactPerson", supplier.getContactPerson());
        state.put("phone", supplier.getPhone());
        state.put("email", supplier.getEmail());
        state.put("paymentTerms", supplier.getPaymentTerms());
        state.put("active", supplier.isActive());
        return state;
    }

    private String trimmed(String value) {
        if (value == null) return null;
        String clean = value.trim();
        return clean.isEmpty() ? null : clean;
    }
}
