package com.mayank.shortener.config;

import com.mayank.shortener.cache.NoOpRedirectCache;
import com.mayank.shortener.cache.RedirectCache;
import com.mayank.shortener.cache.RedisRedirectCache;
import com.mayank.shortener.domain.Base62ShortCodeGenerator;
import com.mayank.shortener.domain.ShortCodeGenerator;
import com.mayank.shortener.domain.SsrfGuard;
import com.mayank.shortener.domain.UrlValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;

/**
 * Wires the pure domain collaborators (which carry no Spring annotations) into
 * the application context, plus a UTC {@link Clock} so time is injectable and
 * tests never depend on wall-clock.
 */
@Configuration
@EnableConfigurationProperties(ShortenerProperties.class)
public class ApplicationConfig {

    private static final Logger log = LoggerFactory.getLogger(ApplicationConfig.class);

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

    /**
     * Selects the redirect cache implementation at wiring time. Uses Redis when
     * caching is enabled and a {@link StringRedisTemplate} is available; otherwise
     * falls back to a no-op (serve from DB). {@link ObjectProvider} is resolved at
     * bean-creation time, so it correctly sees the auto-configured Redis template
     * without depending on configuration ordering.
     */
    @Bean
    public RedirectCache redirectCache(ShortenerProperties properties,
                                       ObjectProvider<StringRedisTemplate> redisTemplate) {
        StringRedisTemplate template = properties.cache().enabled() ? redisTemplate.getIfAvailable() : null;
        if (template == null) {
            log.info("Redirect cache: no-op (enabled={}, redis present={})",
                    properties.cache().enabled(), redisTemplate.getIfAvailable() != null);
            return new NoOpRedirectCache();
        }
        log.info("Redirect cache: Redis (ttl={})", properties.cache().ttl());
        return new RedisRedirectCache(template);
    }
}
