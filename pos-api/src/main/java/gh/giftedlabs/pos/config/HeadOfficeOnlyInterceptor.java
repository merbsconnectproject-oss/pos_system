package gh.giftedlabs.pos.config;

import gh.giftedlabs.pos.service.DeploymentRoleService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Enforces {@link HeadOfficeOnly}.
 *
 * <p>Runs after the security filter chain has authenticated the caller but
 * before {@code @PreAuthorize}, which wraps the controller itself. On a branch,
 * then, somebody without the permission is told the action belongs to head
 * office rather than that they may not — the same refusal either way, and it
 * discloses nothing a signed-in user cannot already see.
 */
@Configuration
public class HeadOfficeOnlyInterceptor implements HandlerInterceptor, WebMvcConfigurer {

    private final DeploymentRoleService roles;

    public HeadOfficeOnlyInterceptor(DeploymentRoleService roles) {
        this.roles = roles;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (handler instanceof HandlerMethod method) {
            HeadOfficeOnly marked = method.getMethodAnnotation(HeadOfficeOnly.class);
            if (marked != null) roles.requireHeadOffice(marked.value());
        }
        return true;
    }
}
