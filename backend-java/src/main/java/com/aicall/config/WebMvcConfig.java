package com.aicall.config;

import com.aicall.security.AuthInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.client.RestClient;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.Arrays;

@Configuration
public class WebMvcConfig implements WebMvcConfigurer {
    private final AuthInterceptor authInterceptor;
    private final String[] allowedOrigins;

    public WebMvcConfig(
            AuthInterceptor authInterceptor,
            @Value("${aicall.cors.allowed-origins:http://127.0.0.1:5173,http://localhost:5173}") String origins
    ) {
        this.authInterceptor = authInterceptor;
        this.allowedOrigins = Arrays.stream(origins.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toArray(String[]::new);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(authInterceptor)
                .addPathPatterns("/api/**", "/internal/**");
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                .allowedOriginPatterns(allowedOrigins)
                .allowedMethods("GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS")
                .allowedHeaders("*")
                .allowCredentials(true)
                .maxAge(3600);
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public RestClient voiceRuntimeRestClient(
            @Value("${aicall.voice-runtime.base-url}") String baseUrl,
            @Value("${aicall.voice-runtime.timeout-ms:5000}") int timeoutMs,
            @Value("${aicall.security.internal-token}") String internalToken
    ) {
        SimpleClientHttpRequestFactory rf = new SimpleClientHttpRequestFactory();
        rf.setConnectTimeout(Math.min(timeoutMs, 5000));
        rf.setReadTimeout(timeoutMs >= 1000 ? Math.max(timeoutMs, 15000) : timeoutMs);
        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(rf)
                .defaultHeader("X-Internal-Token", internalToken)
                .build();
    }

    @Bean
    public RestClient voiceRuntimeMediaRestClient(
            @Value("${aicall.voice-runtime.base-url}") String baseUrl,
            @Value("${aicall.voice-runtime.timeout-ms:5000}") int timeoutMs,
            @Value("${aicall.security.internal-token}") String internalToken
    ) {
        SimpleClientHttpRequestFactory rf = new SimpleClientHttpRequestFactory();
        rf.setConnectTimeout(Math.min(timeoutMs, 5000));
        rf.setReadTimeout(timeoutMs >= 1000 ? Math.max(timeoutMs, 65000) : timeoutMs);
        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(rf)
                .defaultHeader("X-Internal-Token", internalToken)
                .build();
    }
}
