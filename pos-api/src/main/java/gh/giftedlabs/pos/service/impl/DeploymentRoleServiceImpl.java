package gh.giftedlabs.pos.service.impl;

import gh.giftedlabs.pos.config.PosProperties;
import gh.giftedlabs.pos.service.DeploymentRoleService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Read from the audit trail rather than stored, so every installation that
 * already exists is classified correctly without a setup step: a branch's log
 * holds CONFIG_PULLED and never CONFIG_PUBLISHED.
 */
@Service
public class DeploymentRoleServiceImpl implements DeploymentRoleService {

    private final JdbcTemplate jdbc;
    private final PosProperties properties;

    public DeploymentRoleServiceImpl(JdbcTemplate jdbc, PosProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    @Override
    public Role role() {
        if (properties.deployment().isConsolidator()) return Role.HEAD_OFFICE;
        // Both answered by the (action, created_at) index; exists() stops at the first row.
        Boolean published = jdbc.queryForObject(
                "select exists (select 1 from audit_log where action = 'CONFIG_PUBLISHED')", Boolean.class);
        if (Boolean.TRUE.equals(published)) return Role.HEAD_OFFICE;
        Boolean pulled = jdbc.queryForObject(
                "select exists (select 1 from audit_log where action = 'CONFIG_PULLED')", Boolean.class);
        return Boolean.TRUE.equals(pulled) ? Role.BRANCH : Role.HEAD_OFFICE;
    }

    @Override
    public void requireHeadOffice(String what) {
        if (!isBranch()) return;
        throw new ResponseStatusException(HttpStatus.CONFLICT,
                "%s is done at head office. This computer is a branch: it receives products, staff and "
                        .formatted(what)
                        + "business settings from head office, and a change made here would be replaced "
                        + "at the next Cloud Sync.");
    }
}
