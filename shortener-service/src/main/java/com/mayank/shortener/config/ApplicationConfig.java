package com.mayank.shortener.config;

import com.mayank.shortener.domain.Base62ShortCodeGenerator;
import com.mayank.shortener.domain.ShortCodeGenerator;
import com.mayank.shortener.domain.SsrfGuard;
import com.mayank.shortener.domain.UrlValidator;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * Wires the pure domain collaborators (which carry no Spring annotations) into
 * the application context, plus a UTC {@link Clock} so time is injectable and
 * tests never depend on wall-clock.
 */
@Configuration
@EnableConfigurationProperties(ShortenerProperties.class)
public class ApplicationConfig {

    @Bean
    public ShortCodeGenerator shortCodeGenerator() {
        return new Base62ShortCodeGenerator();
    }

    @Bean
    public SsrfGuard ssrfGuard() {
        return new SsrfGuard();
    }

    @Bean
    public UrlValidator urlValidator(SsrfGuard ssrfGuard) {
        return new UrlValidator(ssrfGuard);
    }

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
