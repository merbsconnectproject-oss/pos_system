package gh.giftedlabs.pos.repository;

import gh.giftedlabs.pos.entity.OutletSettings;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface OutletSettingsRepository extends JpaRepository<OutletSettings, UUID> {
}
