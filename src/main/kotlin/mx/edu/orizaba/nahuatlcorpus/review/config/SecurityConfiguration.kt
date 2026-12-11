package mx.edu.orizaba.nahuatlcorpus.review.config

import jakarta.servlet.DispatcherType
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.util.UUID
import mx.edu.orizaba.nahuatlcorpus.review.api.ApiErrors
import mx.edu.orizaba.nahuatlcorpus.review.domain.Problem
import mx.edu.orizaba.nahuatlcorpus.shared.domain.UserId
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorSource
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JSON_API_MEDIA_TYPE
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.getOrNull
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpMethod
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtValidators
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter
import org.springframework.security.web.AuthenticationEntryPoint
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.access.AccessDeniedHandler
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {
    @Bean
    fun decoder(@Value("\${spring.security.oauth2.resourceserver.jwt.jwk-set-uri}") uri: String): NimbusJwtDecoder {
        val decoder = NimbusJwtDecoder.withJwkSetUri(uri).jwsAlgorithms {
            it.clear()
            it.add(SignatureAlgorithm.ES384)
        }.build()
        decoder.setJwtValidator(DelegatingOAuth2TokenValidator(
            JwtValidators.createDefaultWithIssuer("nahuatl-corpus"),
            OAuth2TokenValidator<Jwt> { jwt ->
                if (jwt.expiresAt != null && jwt.audience.orEmpty().contains("nahuatl-corpus") &&
                    jwt.subject?.let { UserId.parse(it).getOrNull() } != null
                ) OAuth2TokenValidatorResult.success()
                else OAuth2TokenValidatorResult.failure(OAuth2Error("invalid_token"))
            },
        ))
        return decoder
    }

    @Bean
    fun reviewChain(http: HttpSecurity): SecurityFilterChain {
        val converter = JwtAuthenticationConverter()
        converter.setJwtGrantedAuthoritiesConverter { jwt ->
            if ((jwt.claims["roles"] as? List<*>)?.contains("SPECIALIST") == true) {
                listOf(SimpleGrantedAuthority("ROLE_SPECIALIST"))
            } else emptyList()
        }
        return http
            .authorizeHttpRequests { rules ->
                rules.dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll()
                    .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**").permitAll()
                    .requestMatchers("/api/v1/**").hasRole("SPECIALIST")
                    .anyRequest().denyAll()
            }
            .csrf { it.disable() }
            .requestCache { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .exceptionHandling { it.authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden) }
            .oauth2ResourceServer {
                it.authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden)
                    .jwt { jwt -> jwt.jwtAuthenticationConverter(converter) }
            }
            .build()
    }

    private val unauthorized = AuthenticationEntryPoint { _, response, _ -> response.unauthorized() }
    private val forbidden = AccessDeniedHandler { _, response, _ -> response.problem(ErrorCode.INSUFFICIENT_ROLE) }

    private fun HttpServletResponse.unauthorized() {
        setHeader("WWW-Authenticate", "Bearer")
        problem(ErrorCode.AUTHENTICATION_REQUIRED, ErrorSource(header = "Authorization"))
    }

    private fun HttpServletResponse.problem(code: ErrorCode, source: ErrorSource? = null) {
        status = code.httpStatus
        contentType = JSON_API_MEDIA_TYPE
        setHeader("Cache-Control", "no-store")
        setHeader("Vary", "Accept")
        outputStream.write(ApiErrors.body(listOf(Problem(code, source)), getHeader("X-Request-Id")).toByteArray())
    }
}

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class RequestIdFilter : OncePerRequestFilter() {
    private val idPattern = Regex("[0-9a-fA-F]{32}|[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val correlation = request.getHeader("X-Request-Id")?.takeIf(idPattern::matches) ?: UUID.randomUUID().toString()
        response.setHeader("X-Request-Id", correlation)
        chain.doFilter(request, response)
    }
}
