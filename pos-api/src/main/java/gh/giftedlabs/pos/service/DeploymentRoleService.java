package gh.giftedlabs.pos.service;

/**
 * Which computer this is in the business: the one that owns the catalogue,
 * staff and settings, or a branch that receives them.
 *
 * <p>A property of the computer, not of whoever is signed in. The owner may sign
 * in at a branch and still be standing at a partial copy of the business —
 * that branch's products, staff and prices and nobody else's — so what they
 * may change there is decided here, not by their role.
 */
public interface DeploymentRoleService {

    enum Role { HEAD_OFFICE, BRANCH }

    /**
     * A branch is a computer that has taken a published configuration and has
     * never published one. Everything else — the owner's computer, the cloud
     * console, a fresh install not yet set up — is head office.
     */
    Role role();

    default boolean isBranch() { return role() == Role.BRANCH; }

    /**
     * Refuses, with a 409 that says where to go instead, anything a branch may
     * not change because the next configuration pull would undo it, or because
     * head office would never hear of it.
     *
     * @param what what was attempted, as the operator would say it
     */
    void requireHeadOffice(String what);
}
