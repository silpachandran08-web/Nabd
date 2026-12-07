package com.nabd.hms.organization.hospitalmodule;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.organization.api.HospitalModules;
import com.nabd.hms.organization.api.RequiresHospitalModule;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.Map;

/** HOS-002: enforces {@link RequiresHospitalModule}: 403 MODULE_OFF for every method while the facility has the module off. */
@Component
class HospitalModuleGuard implements WebMvcConfigurer, HandlerInterceptor {

    private final HospitalModuleService modes;

    HospitalModuleGuard(HospitalModuleService modes) {
        this.modes = modes;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/v1/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod hm)) return true;
        RequiresHospitalModule req = AnnotatedElementUtils.findMergedAnnotation(hm.getMethod(), RequiresHospitalModule.class);
        if (req == null) req = AnnotatedElementUtils.findMergedAnnotation(hm.getBeanType(), RequiresHospitalModule.class);
        if (req == null) return true;
        if (SecurityContextHolder.getContext().getAuthentication() instanceof JwtAuthenticationToken t
                && t.getToken().getClaimAsString("tenantId") != null
                && HospitalModules.OFF.equals(modes.mode(req.value()))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "module-off", "MODULE_OFF",
                    "This hospital module is switched off for your facility.", Map.of("code", "MODULE_OFF"));
        }
        return true;
    }
}
