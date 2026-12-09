package gh.giftedlabs.pos.repository;

import gh.giftedlabs.pos.entity.SupplierPayment;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface SupplierPaymentRepository extends JpaRepository<SupplierPayment, UUID> {

    List<SupplierPayment> findAllBySupplierIdOrderByPaidOnDescCreatedAtDesc(UUID supplierId);

    /** What has been paid and not voided, in pesewas. */
    @Query("""
           select coalesce(sum(p.amountPesewas), 0)
             from SupplierPayment p
            where p.supplierId = :supplierId and p.voided = false
           """)
    long totalPaidTo(@Param("supplierId") UUID supplierId);
}
