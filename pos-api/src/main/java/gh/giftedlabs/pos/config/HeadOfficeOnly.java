package gh.giftedlabs.pos.config;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * An endpoint a branch computer refuses — see {@code DeploymentRoleService}.
 *
 * <p>Declared beside {@code @PreAuthorize} for the same reason: what may be
 * called where is visible on the endpoint, and no controller branches on it.
 *
 * <p>{@link #value} names the action in the refusal, as the operator would say it.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface HeadOfficeOnly {
    String value();
}
